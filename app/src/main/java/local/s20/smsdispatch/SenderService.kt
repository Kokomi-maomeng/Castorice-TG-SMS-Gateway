package local.s20.smsdispatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

@OptIn(ExperimentalCoroutinesApi::class)
class SenderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = gateway
    private val notifications by lazy { checkNotNull(getSystemService(NotificationManager::class.java)) }
    private val network by lazy { checkNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) app.watchScreenOff(force = true)
        }
    }
    private var started = false

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_STICKY
        val trigger = StartTrigger.entries.firstOrNull { it.name == intent?.getStringExtra("trigger") }
            ?: StartTrigger.SYSTEM
        // Satisfy a startForegroundService request even if a concurrent pause changed the plan.
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        val startFailure = try {
            if (Build.VERSION.SDK_INT >= 26) notifications.createNotificationChannel(NotificationChannel(
                CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW,
            ))
            ServiceCompat.startForeground(this, NOTIFICATION, notification(GatewayMessage.CONNECTING), type)
            null
        } catch (_: IllegalStateException) {
            GatewayMessage.BACKGROUND_BLOCKED
        } catch (_: SecurityException) {
            GatewayMessage.OPEN_FAILED
        }
        if (startFailure != null) {
            app.updateStatus(startFailure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        app.honorUserStop()
        if (!app.canListen(app.profiles.current)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        started = true
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        app.recordServiceStarted(trigger)
        scope.launch {
            app.profiles.changes.collectLatest { plan ->
                if (!app.canListen(plan)) {
                    stopSelf()
                } else {
                    try {
                        listen(plan)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        app.updateStatus(GatewayMessage.LOCAL_ERROR)
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (started) {
            unregisterReceiver(screenOff)
            if (app.canListen(app.profiles.current)) app.history.add(R.string.log_interrupted)
            app.updateStatus(GatewayMessage.IDLE, running = false)
        }
        super.onDestroy()
    }

    private suspend fun listen(plan: ProfileState) {
        publish(plan, GatewayMessage.CONNECTING)
        val profile = try {
            withContext(Dispatchers.IO) { app.profiles.load(plan) } ?: return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            pause(plan, GatewayMessage.INVALID_PROFILE)
            return
        }
        if (plan.mode == ListenMode.SEND && !usableSim(plan.subscriptionId)) {
            pause(plan, GatewayMessage.INVALID_SIM)
            return
        }

        val initialNetwork = network.activeNetwork
        val available = MutableStateFlow(initialNetwork)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var observed = initialNetwork

            override fun onAvailable(n: Network) {
                observed = n
                available.value = n
            }

            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                if (n == observed) available.value = n.takeIf {
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            }

            override fun onLost(n: Network) {
                if (n == observed) {
                    observed = null
                    available.value = null
                }
            }
        }
        val registered = Build.VERSION.SDK_INT >= 24 &&
            runCatching { network.registerDefaultNetworkCallback(callback) }.isSuccess
        try {
            val bot = BotApi(profile.token)
            coroutineScope {
                if (plan.mode == ListenMode.SEND) launch(Dispatchers.IO) { receipts(plan, profile, bot) }
                available.combine(app.recoverySignals) { connected, signal -> connected to signal }
                    .collectLatest { (connected, _) ->
                        if (!registered || connected != null) {
                            app.receiptSignals.trySend(Unit)
                            publish(plan, GatewayMessage.CONNECTING)
                            poll(plan, profile, bot)
                        } else {
                            publish(plan, GatewayMessage.WAITING_NETWORK)
                        }
                    }
            }
        } finally {
            if (registered) runCatching { network.unregisterNetworkCallback(callback) }
        }
    }

    private suspend fun poll(plan: ProfileState, profile: BotProfile, bot: BotApi) = withContext(Dispatchers.IO) {
        val transport by lazy { SimTransport(this@SenderService, plan.subscriptionId, profile.journalScope) }
        var firstRequest = true
        suspend fun <T> request(action: suspend () -> T): T {
            if (!firstRequest && !app.poweredListening()) return action()
            firstRequest = false
            return pollWhileAwake(action)
        }
        var backoff = 2_000L
        var offset = 0L
        var journal: Journal? = null
        try {
            while (isActive && app.profiles.current === plan && app.canListen(plan)) {
                try {
                    if (plan.mode == ListenMode.CHECK) {
                        val queued = request { bot.checkPoll() }
                        publish(plan, GatewayMessage.ONLINE, success = true)
                        if (queued) delay(10_000)
                    } else {
                        val attempts = journal ?: Journal.forSending(applicationContext, profile.journalScope)
                            .also { journal = it }
                        val updates = request { bot.updates(offset) }
                        val successAt = System.currentTimeMillis()
                        val gap = pollGapStart(plan.armedAt, app.status.value.lastSuccess, successAt)
                        if (gap != null && app.profiles.current === plan) {
                            app.history.add(R.string.monitor_restored, false)
                            if (plan.recoveryNotice) {
                                // Telegram message IDs are positive. A negative key identifies this one interruption.
                                attempts.record(profile.owner, -gap, successAt, AttemptState.RECOVERED)
                                app.receiptSignals.trySend(Unit)
                            }
                        }
                        publish(plan, GatewayMessage.ONLINE, success = true)
                        app.heartbeat.onPoll(plan, successAt)
                        if (updates.length() == 0) offset = 0
                        for (i in 0 until updates.length()) {
                            ensureActive()
                            val update = updates.getJSONObject(i)
                            val updateId = update.integer("update_id")
                            if (updateId <= 0 || updateId == Long.MAX_VALUE) throw JSONException("Invalid update ID")
                            val now = System.currentTimeMillis()
                            val command = parseCommand(update, profile.owner, plan.armedAt / 1000, now / 1000,
                                quick = plan.quickCommand, reportExpired = true, status = plan.remoteStatus)
                            if (command != null) {
                                app.profiles.ifCurrent(plan) {
                                    dispatch(attempts, transport, profile.owner, command, now, plan.outgoing,
                                        plan.sendRules, plan.subscriptionId)
                                        ?.let(app::smsChanged)
                                }
                            }
                            offset = maxOf(offset, updateId + 1)
                        }
                    }
                    backoff = 2_000L
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: BotError) {
                    val message = when (error.status) {
                        401, 404 -> {
                            pause(plan, GatewayMessage.TOKEN_REJECTED)
                            return@withContext
                        }
                        409 -> GatewayMessage.POLL_CONFLICT
                        429 -> GatewayMessage.RATE_LIMITED
                        else -> GatewayMessage.CONNECTION_ERROR
                    }
                    publish(plan, message)
                    delay(maxOf(backoff, error.retryAfterMillis()))
                    backoff = (backoff * 2).coerceAtMost(30_000)
                } catch (error: IOException) {
                    val message = when (error) {
                        is UnknownHostException -> GatewayMessage.DNS_ERROR
                        is SSLException -> GatewayMessage.TLS_ERROR
                        is InterruptedIOException -> GatewayMessage.REQUEST_TIMEOUT
                        else -> GatewayMessage.CONNECTION_ERROR
                    }
                    publish(plan, message)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000)
                } catch (_: JSONException) {
                    publish(plan, GatewayMessage.CONNECTION_ERROR)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000)
                } catch (_: RuntimeException) {
                    publish(plan, GatewayMessage.LOCAL_ERROR)
                    delay(30_000)
                }
            }
        } finally {
            journal?.close()
        }
    }

    private suspend fun <T> pollWhileAwake(action: suspend () -> T): T {
        // Always release before retry/backoff. On battery only the first request gets this lease.
        val lock = checkNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CastoriceGateway:TelegramPoll")
        lock.setReferenceCounted(false)
        lock.acquire(45_000L)
        try {
            return action()
        } finally {
            if (lock.isHeld) runCatching { lock.release() }
        }
    }

    private suspend fun receipts(plan: ProfileState, profile: BotProfile, bot: BotApi) {
        Journal(applicationContext, Journal.database(profile.journalScope)).use { journal ->
            var lastPrune = 0L
            while (currentCoroutineContext().isActive && app.profiles.current === plan) {
                val now = System.currentTimeMillis()
                if (now - lastPrune >= 86_400_000L) {
                    journal.prune(now)
                    lastPrune = now
                }
                if (journal.expirePending(System.currentTimeMillis() - 90_000) > 0) {
                    app.history.sms(AttemptState.UNKNOWN)
                }
                val retry = try {
                    sendReceipts(bot, profile, journal, plan)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                    // A failed local read for one receipt must not stop the command listener.
                    reportReceiptProblem(plan, "LOCAL")
                    30_000L
                }
                if (retry > 0) delay(retry)
                else withTimeoutOrNull(journal.nextCheckDelay(profile.owner)) { app.receiptSignals.receive() }
            }
        }
    }

    private suspend fun sendReceipts(bot: BotApi, profile: BotProfile, journal: Journal, plan: ProfileState): Long {
        try {
            repeat(4) {
                currentCoroutineContext().ensureActive()
                if (app.profiles.current !== plan) return 0
                val receipt = journal.nextReceipt(profile.owner, System.currentTimeMillis() - 15_000) ?: run {
                    reportReceiptProblem(plan, null)
                    return 0
                }
                val text = app.replyText(plan, receipt, System.currentTimeMillis())
                if (app.profiles.current !== plan) return 0
                if (text != null) {
                    if (receipt.state == AttemptState.RECOVERED) bot.forward(profile.owner, text)
                    else bot.receipt(profile.owner, receipt.messageId, text)
                }
                journal.markReported(receipt)
                if (text != null) Log.i("CastoriceGateway", "telegram_receipt=" + receipt.state.name)
                reportReceiptProblem(plan, null)
            }
            return 1_000
        } catch (error: BotError) {
            reportReceiptProblem(plan, "API_" + error.status)
            return maxOf(30_000, error.retryAfterMillis())
        } catch (_: IOException) {
            reportReceiptProblem(plan, "CONNECTION")
            return 30_000
        } catch (_: JSONException) {
            reportReceiptProblem(plan, "INVALID_RESPONSE")
            return 30_000
        }
    }

    private suspend fun reportReceiptProblem(plan: ProfileState, reason: String?) {
        withContext(Dispatchers.Main.immediate) {
            if (app.profiles.current === plan) app.updateReceiptProblem(reason)
        }
    }

    private suspend fun pause(plan: ProfileState, reason: GatewayMessage) {
        withContext(Dispatchers.Main.immediate) {
            if (app.profiles.pause(plan, reason)) app.stopListener()
            app.history.add(reason.text)
        }
    }

    private suspend fun publish(plan: ProfileState, message: GatewayMessage, success: Boolean = false) {
        withContext(Dispatchers.Main.immediate) {
            if (app.profiles.current === plan) {
                val changed = app.status.value.message != message
                app.updateStatus(message, success = success)
                if (changed || message == GatewayMessage.CONNECTING) {
                    runCatching { notifications.notify(NOTIFICATION, notification(message)) }
                }
            }
        }
    }

    private fun notification(message: GatewayMessage): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getBroadcast(this, 0, Intent(this, NotificationPauseReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val title = if (app.profiles.current.mode == ListenMode.CHECK) R.string.mode_check else R.string.app_name
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(title))
            .setContentText(getString(message.text))
            .setSmallIcon(R.drawable.ic_gateway)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(R.drawable.ic_gateway, getString(R.string.pause), pause)
            .build()
    }

    private fun BotError.retryAfterMillis() = retryAfterSeconds.coerceIn(0, 86_400) * 1000

    private companion object {
        const val CHANNEL = "s20-sms-sender"
        const val NOTIFICATION = 701
    }
}
