package local.s20.smsdispatch

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.gateway
        app.honorUserStop()
        val plan = app.profiles.current.receive
        if (!plan.enabled || !app.granted(Manifest.permission.RECEIVE_SMS)) return
        val pending = goAsync()
        app.scope.launch(Dispatchers.IO) {
            try {
                val sms = readSms(app, intent)
                if (sms == null) app.history.add(R.string.rx_invalid)
                else app.forwarding.accept(plan, sms)
            } catch (_: Exception) {
                app.history.add(R.string.rx_store_error)
            } finally {
                pending.finish()
            }
        }
    }
}

// These extras are compile-time string keys. Older vendors may use them before the public API.
@Suppress("InlinedApi")
internal fun readSms(context: Context, intent: Intent): IncomingSms? {
    val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)?.map { it ?: return null } ?: return null
    val first = parts.firstOrNull() ?: return null
    if (parts.any { it.originatingAddress != first.originatingAddress || it.messageBody == null }) return null
    val body = parts.joinToString("") { it.messageBody }.replace("\u0000", "")
    if (body.isBlank()) return null
    fun extra(vararg keys: String) = keys.firstNotNullOfOrNull {
        intent.getIntExtra(it, ANY_SIM).takeIf(::usableSim)
    } ?: ANY_SIM
    val sub = extra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, "subscription", "subId")
    val slot = extra(SubscriptionManager.EXTRA_SLOT_INDEX, "slot", "phone").takeIf(::usableSim) ?: slotFor(sub)
    val sims = context.activeSims()
    val sim = if (usableSim(sub)) sims?.find { it.id == sub } else sims?.singleOrNull { it.slot == slot }
    val sender = first.originatingAddress?.replace("\u0000", "") ?: context.getString(R.string.unknown_sender)
    return IncomingSms(sender, body,
        sim?.id ?: sub, sim?.slot ?: slot, first.timestampMillis.takeIf { it > 0 } ?: System.currentTimeMillis())
}

internal data class ForwardStatus(val queued: Int = 0, val lastForward: Long = 0, val error: Int? = null)

// A full batch is progress. Only failures should incur WorkManager retry backoff.
internal inline fun forwardBatch(
    next: () -> Inbox.Item?,
    scheduleMore: () -> Unit,
    deliver: (Inbox.Item) -> Unit,
) {
    repeat(20) { deliver(next() ?: return) }
    if (next() != null) scheduleMore()
}

internal class Forwarding(private val app: GatewayApp) {
    private val inbox by lazy { Inbox(app) }
    private val metadata = app.getSharedPreferences("inbox_runtime", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(ForwardStatus())
    val status = state.asStateFlow()

    @Synchronized
    fun accept(plan: ReceivePlan, sms: IncomingSms) {
        if (!plan.enabled || plan.session != app.profiles.current.receive.session) return
        if (!sms.matches(plan.sim)) {
            if (!usableSim(sms.subscription)) app.history.add(R.string.rx_ambiguous)
            return
        }
        val label = when {
            sms.slot >= 0 -> "SIM ${sms.slot + 1}"
            usableSim(sms.subscription) -> "SIM · #${sms.subscription}"
            else -> app.getString(R.string.unknown_sim)
        }
        val parts = sms.render(plan.template, label)
        refresh()
        if (!inbox.enqueue(plan.session, sms, parts, System.currentTimeMillis())) return
        app.history.add(R.string.rx_queued, false)
        refresh()
        // Work input never contains the message, token, phone number or Telegram identity.
        schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    @Synchronized
    fun refresh(recover: Boolean = false) {
        val plan = app.profiles.current.receive
        if (inbox.prune(plan.session) > 0) app.history.add(R.string.rx_expired)
        val queued = inbox.count(plan.session)
        val last = if (metadata.getString("session", "") == plan.session) metadata.getLong("last", 0L) else 0L
        state.value = ForwardStatus(queued, last, state.value.error.takeIf { queued > 0 })
        if (recover && plan.enabled && queued > 0) schedule(ExistingWorkPolicy.KEEP)
    }

    private fun schedule(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<ForwardWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        val enqueued = WorkManager.getInstance(app).enqueueUniqueWork(WORK, policy, request)
        // Keep the broadcast alive until the scheduler has durably recorded the job.
        if (policy == ExistingWorkPolicy.APPEND_OR_REPLACE) enqueued.result.get(4, TimeUnit.SECONDS)
    }

    fun stop() {
        WorkManager.getInstance(app).cancelUniqueWork(WORK)
        metadata.edit { clear() }
        refresh()
    }

    private fun problem(reason: Int): Boolean {
        state.value = state.value.copy(error = reason)
        app.history.add(reason)
        return false
    }

    suspend fun drain(): Boolean {
        try {
            refresh()
            val session = app.profiles.current.receive.session
            if (session.isEmpty() || state.value.queued == 0) return true
            if (metadata.getLong("retry", 0) > System.currentTimeMillis()) return false
            val profile = app.profiles.loadIncoming(session) ?: return true
            val bot = BotApi(profile.token)
            forwardBatch(
                next = { inbox.next(session) },
                scheduleMore = {
                    if (app.profiles.current.receive.session == session) schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
                },
            ) { item ->
                if (app.profiles.current.receive.session != session) return true
                if (!app.granted(Manifest.permission.RECEIVE_SMS)) return problem(R.string.rx_permission)
                bot.forward(profile.owner, item.parts[item.index])
                if (!inbox.acknowledge(item)) return true
                if (item.index == item.parts.lastIndex) {
                    metadata.edit {
                        putString("session", session)
                        putLong("last", System.currentTimeMillis())
                        remove("retry")
                    }
                    app.history.add(R.string.rx_sent, false)
                    state.value = state.value.copy(error = null)
                    refresh()
                }
            }
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: BotError) {
            if (error.retryAfterSeconds > 0) metadata.edit {
                putLong("retry", System.currentTimeMillis() + error.retryAfterSeconds.coerceAtMost(86400) * 1000)
            }
            return problem(when (error.status) {
                401, 404 -> R.string.status_token_rejected
                400, 403 -> R.string.rx_chat_error
                429 -> R.string.status_rate_limited
                else -> R.string.rx_network
            })
        } catch (_: java.io.IOException) {
            return problem(R.string.rx_network)
        } catch (_: Exception) {
            return problem(R.string.rx_store_error)
        }
    }

    private companion object { const val WORK = "incoming_telegram" }
}

class ForwardWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = applicationContext.gateway
        withContext(Dispatchers.Main.immediate) { app.honorUserStop() }
        return withContext(Dispatchers.IO) {
            if (app.forwarding.drain()) Result.success() else Result.retry()
        }
    }
}
