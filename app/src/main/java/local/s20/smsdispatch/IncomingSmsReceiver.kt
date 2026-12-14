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
import kotlinx.coroutines.sync.withLock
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

internal data class ForwardStatus(val queued: Int = 0, val lastForward: Long = 0, val error: Int? = null,
                                  val entries: List<QueueEntry> = emptyList(), val retryAt: Long = 0)

// A full batch is progress. Only failures should incur WorkManager retry backoff.
internal inline fun forwardBatch(
    noinline next: () -> Inbox.Item?,
    scheduleMore: () -> Unit,
    more: () -> Boolean = { next() != null },
    deliver: (Inbox.Item) -> Unit,
) {
    repeat(20) { deliver(next() ?: return) }
    if (more()) scheduleMore()
}

internal class Forwarding(private val app: GatewayApp) : java.io.Closeable {
    private val database = lazy { Inbox(app).also { it.recoverInterrupted() } }
    private val inbox by database
    private val metadata = app.getSharedPreferences("inbox_runtime", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(ForwardStatus())
    val status = state.asStateFlow()
    private val worker = kotlinx.coroutines.sync.Mutex()

    @Synchronized
    override fun close() {
        if (database.isInitialized()) inbox.close()
    }

    @Synchronized
    fun accept(plan: ReceivePlan, sms: IncomingSms) {
        val current = app.profiles.current.receive
        if (!current.enabled || plan.session != current.session) return
        if (!sms.matches(current.sim)) {
            if (!usableSim(sms.subscription)) app.history.add(R.string.rx_ambiguous)
            return
        }
        // Enforce the current policy before expanding a template or writing any SMS data.
        val sensitive = SensitiveSms.matches(sms.sender, sms.body)
        if (!current.rules.allows(sms.sender) || (sensitive && !current.sensitive)) {
            app.history.add(R.string.rx_filtered, false)
            return
        }
        val label = when {
            sms.slot >= 0 -> "SIM ${sms.slot + 1}"
            usableSim(sms.subscription) -> "SIM · #${sms.subscription}"
            else -> app.getString(R.string.unknown_sim)
        }
        refresh()
        val result = inbox.store(current.session, sms, sms.render(current.template, label),
            System.currentTimeMillis(), current.rules, sensitive)
        when (result) {
            Admission.FULL -> app.history.add(R.string.rx_full)
            Admission.LIMIT -> app.history.add(R.string.rx_quota)
            Admission.ACCEPTED -> {
                app.history.add(R.string.rx_queued, false)
                refresh()
                if (!app.profiles.current.receive.paused) schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
            }
            else -> Unit
        }
    }

    fun usage(sim: Int) = inbox.usage(System.currentTimeMillis(), sim)

    @Synchronized
    fun refresh(recover: Boolean = false) {
        val plan = app.profiles.current.receive
        if (inbox.prune(plan.session) > 0) app.history.add(R.string.rx_expired)
        val rows = inbox.entries(plan.session)
        val same = metadata.getString("session", "") == plan.session
        val last = if (same) metadata.getLong("last", 0L) else 0L
        val retry = if (same) metadata.getLong("retry", 0L) else 0L
        val problem = rows.firstOrNull { it.issue != QueueIssue.READY && it.issue != QueueIssue.SENDING }
        state.value = ForwardStatus(rows.size, last, problem?.issue?.label, rows, retry)
        if (recover && plan.enabled && !plan.paused && rows.any { !it.issue.manual }) {
            schedule(ExistingWorkPolicy.KEEP)
        }
    }

    @Synchronized
    fun act(session: String, item: QueueEntry, discard: Boolean): Boolean {
        val plan = app.profiles.current.receive
        if (plan.session != session || !plan.enabled || (!discard && plan.paused)) return false
        val changed = inbox.act(session, item, discard)
        if (changed) wake() else refresh()
        return changed
    }

    @Synchronized
    fun wake() {
        refresh()
        val plan = app.profiles.current.receive
        val rows = state.value.entries
        if (!plan.enabled || plan.paused || rows.none { !it.issue.manual }) return
        // An explicit retry should not sit behind hours of backoff. Respect Telegram's rate limit
        // and never cancel a request which may already have reached Telegram.
        val busy = rows.any { it.issue == QueueIssue.SENDING }
        schedule(if (busy) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE)
    }

    private fun schedule(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<ForwardWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        val enqueued = WorkManager.getInstance(app).enqueueUniqueWork(WORK, policy, request)
        if (policy == ExistingWorkPolicy.APPEND_OR_REPLACE) enqueued.result.get(4, TimeUnit.SECONDS)
    }

    @Synchronized
    fun stop() {
        WorkManager.getInstance(app).cancelUniqueWork(WORK)
        metadata.edit { clear() }
        refresh()
    }

    @Synchronized
    private fun claim(session: String): Inbox.Item? {
        val plan = app.profiles.current.receive
        if (plan.session != session) return null
        return inbox.claim(plan, System.currentTimeMillis()).also { refresh() }
    }

    @Synchronized
    private fun failed(session: String, item: Inbox.Item, issue: QueueIssue, seconds: Long = 0) {
        if (app.profiles.current.receive.session != session || !inbox.fail(item, issue)) return
        if (seconds > 0) metadata.edit {
            putString("session", session)
            putLong("retry", System.currentTimeMillis() + seconds.coerceAtMost(86400) * 1000)
        }
        app.history.add(issue.label)
        refresh()
    }

    @Synchronized
    private fun accepted(session: String, item: Inbox.Item) {
        if (app.profiles.current.receive.session != session || !inbox.acknowledge(item)) return
        if (item.index == item.parts.lastIndex) {
            metadata.edit {
                putString("session", session)
                putLong("last", System.currentTimeMillis())
                remove("retry")
            }
            app.history.add(R.string.rx_sent, false)
        }
        refresh()
    }

    suspend fun drain(): Boolean = worker.withLock {
        try {
            refresh()
            val plan = app.profiles.current.receive
            val session = plan.session
            if (!plan.enabled || plan.paused || state.value.queued == 0) return true
            if (state.value.retryAt > System.currentTimeMillis()) return false
            val profile = app.profiles.loadIncoming(session) ?: return true
            val bot = BotApi(profile.token)
            forwardBatch(
                next = { claim(session) },
                more = { state.value.entries.any { !it.issue.manual } },
                scheduleMore = {
                    val active = app.profiles.current.receive
                    if (active.session == session && !active.paused) schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
                },
            ) { item ->
                try {
                    if (!app.granted(Manifest.permission.RECEIVE_SMS)) {
                        failed(session, item, QueueIssue.PERMISSION)
                        return false
                    }
                    val current = app.profiles.current.receive
                    if (current.session != session || current.paused || !item.permitted(current)) {
                        inbox.fail(item, QueueIssue.READY)
                        refresh()
                        return true
                    }
                    bot.forward(profile.owner, item.parts[item.index])
                    accepted(session, item)
                } catch (cancelled: CancellationException) {
                    failed(session, item, QueueIssue.UNKNOWN)
                    throw cancelled
                } catch (error: Exception) {
                    val issue = forwardingIssue(error)
                    failed(session, item, issue, (error as? BotError)?.retryAfterSeconds ?: 0)
                    if (!issue.manual) return false
                    if (issue == QueueIssue.TOKEN || (error is BotError && error.status == 403)) return true
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state.value = state.value.copy(error = R.string.rx_store_error)
            app.history.add(R.string.rx_store_error)
            false
        }
    }

    private companion object { const val WORK = "incoming_telegram" }
}

internal fun forwardingIssue(error: Exception): QueueIssue = when (error) {
    is BotError -> when (error.status) {
        401, 404 -> QueueIssue.TOKEN
        400, 403 -> QueueIssue.CHAT
        429 -> QueueIssue.RATE
        else -> QueueIssue.NETWORK
    }
    is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException,
    is javax.net.ssl.SSLHandshakeException -> QueueIssue.NETWORK
    // A timeout or invalid acknowledgement may happen after Telegram has accepted the message.
    else -> QueueIssue.UNKNOWN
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
