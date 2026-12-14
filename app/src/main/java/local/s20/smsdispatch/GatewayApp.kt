package local.s20.smsdispatch

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

internal enum class GatewayMessage(@get:StringRes val text: Int) {
    IDLE(R.string.status_idle),
    CONNECTING(R.string.status_connecting),
    ONLINE(R.string.status_online),
    WAITING_NETWORK(R.string.status_no_network),
    CONNECTION_ERROR(R.string.status_reconnecting),
    DNS_ERROR(R.string.status_dns),
    TLS_ERROR(R.string.status_tls),
    REQUEST_TIMEOUT(R.string.status_timeout),
    POLL_CONFLICT(R.string.status_conflict),
    RATE_LIMITED(R.string.status_rate_limited),
    BACKGROUND_BLOCKED(R.string.status_background_blocked),
    OPEN_FAILED(R.string.status_open_failed),
    MISSING_PERMISSION(R.string.status_missing_sms),
    INVALID_PROFILE(R.string.status_invalid_profile),
    INVALID_SIM(R.string.status_invalid_sim),
    TOKEN_REJECTED(R.string.status_token_rejected),
    SYSTEM_STOP(R.string.status_system_stop),
    LOCAL_ERROR(R.string.status_local_error),
}

internal data class ListenerStatus(
    val message: GatewayMessage,
    val lastSuccess: Long,
    val running: Boolean = false,
    val receiptProblem: Boolean = false,
) {
    fun stale(now: Long) = running && message == GatewayMessage.ONLINE && now - lastSuccess !in 0L until 90_000L
}

internal enum class StartTrigger { ACTIVITY, BOOT, UPGRADE, WATCHDOG, SYSTEM }

class GatewayApp : Application() {
    internal val profiles by lazy { ProfileStore(this) }
    internal val history by lazy { GatewayHistory(this) }
    private val forwarder = lazy { Forwarding(this) }
    internal val forwarding by forwarder
    internal val heartbeat by lazy { Heartbeat(this) }
    internal val receiptSignals = Channel<Unit>(Channel.CONFLATED)
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val metadata by lazy { getSharedPreferences("gateway_runtime", MODE_PRIVATE) }
    private val bootCount by lazy {
        if (Build.VERSION.SDK_INT >= 30) Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) else -1
    }
    @Suppress("DEPRECATION")
    private val installedAt by lazy { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }
    private val currentStatus by lazy {
        MutableStateFlow(ListenerStatus(GatewayMessage.IDLE, metadata.getLong("last_success", 0)))
    }
    private var lastProgressLog = 0L
    private var lastProgress = 0L
    private var lastDeadline = 0L
    internal val status get() = currentStatus.asStateFlow()
    private val recoveryRequests = MutableStateFlow(0L)
    internal val recoverySignals = recoveryRequests.asStateFlow()

    // Emulated processes can be torn down in the same VM between runs.
    override fun onTerminate() {
        scope.cancel()
        if (forwarder.isInitialized()) forwarding.close()
        super.onTerminate()
    }

    internal fun smsChanged(state: AttemptState) {
        if (state != AttemptState.PENDING) history.sms(state)
        receiptSignals.trySend(Unit)
    }

    internal fun refreshInbox() {
        scope.launch(Dispatchers.IO) {
            runCatching { forwarding.refresh(recover = true) }.onFailure { history.add(R.string.rx_store_error) }
            // Include journals for previously bound bots. Do not change their IDs or pending receipts.
            val now = System.currentTimeMillis()
            if (now - metadata.getLong("journal_maintenance", 0) !in 0L until 86_400_000) {
                runCatching {
                    Journal.pruneAll(this@GatewayApp, now)
                    metadata.edit { putLong("journal_maintenance", now) }
                }.onFailure { history.add(R.string.status_local_error) }
            }
        }
    }

    internal fun requestStart(trigger: StartTrigger): Boolean {
        honorUserStop()
        val plan = profiles.current
        if (!canListen(plan) || currentStatus.value.running) return false
        return try {
            ContextCompat.startForegroundService(this, Intent(this, SenderService::class.java).putExtra("trigger", trigger.name))
            true
        } catch (_: IllegalStateException) {
            updateStatus(GatewayMessage.BACKGROUND_BLOCKED)
            false
        } catch (_: SecurityException) {
            updateStatus(GatewayMessage.OPEN_FAILED)
            false
        }
    }

    internal fun recoverListener(force: Boolean = false): Boolean {
        val state = currentStatus.value
        val recentPoll = System.currentTimeMillis() - state.lastSuccess in 0L until 90_000L
        if (!force && state.running && state.message == GatewayMessage.ONLINE && recentPoll) return false

        val network = getSystemService(ConnectivityManager::class.java)
        val connected = network?.getNetworkCapabilities(network.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!state.running) return requestStart(StartTrigger.WATCHDOG) && connected
        if (!connected || !canListen(profiles.current)) return false

        if (state.message == GatewayMessage.RATE_LIMITED) return false
        recoveryRequests.value += 1
        history.add(R.string.log_recovery, false)
        Log.i(LOG_TAG, "watchdog_reconnect")
        return true
    }

    internal fun canListen(plan: ProfileState): Boolean =
        plan.hasBinding && plan.mode != ListenMode.PAUSED

    internal fun canSendSms(): Boolean =
        granted(Manifest.permission.SEND_SMS)

    internal fun poweredListening(): Boolean {
        val plan = profiles.current
        return plan.poweredPolling && plan.mode == ListenMode.SEND &&
            runCatching { getSystemService(BatteryManager::class.java)?.isCharging == true }.getOrDefault(false)
    }

    // Some devices suspend even a foreground listener. A healthy poll moves this deadline forward.
    // Android controls when the job runs. It is never requested on battery or during a manual pause.
    internal fun watchScreenOff(force: Boolean = false) {
        if (!profiles.current.recovery || !poweredListening() ||
            getSystemService(PowerManager::class.java)?.isInteractive != false) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastDeadline > 0 && now - lastDeadline < 60_000L) return
        lastDeadline = now
        val request = OneTimeWorkRequestBuilder<RecoveryWorker>()
            .addTag(DEADLINE)
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .setInitialDelay(2, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(DEADLINE, ExistingWorkPolicy.REPLACE, request)
    }

    internal fun scheduleRecovery() {
        val plan = profiles.current
        if (!plan.recovery || !plan.poweredPolling || plan.mode != ListenMode.SEND) {
            lastDeadline = 0
            WorkManager.getInstance(this).cancelUniqueWork(DEADLINE)
        }
        if (!plan.recovery || (!canListen(plan) && !plan.receive.enabled)) {
            WorkManager.getInstance(this).cancelUniqueWork(RECOVERY_WORK)
            return
        }
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            RECOVERY_WORK, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RecoveryWorker>(15, TimeUnit.MINUTES).build(),
        )
    }

    internal fun stopListener() {
        val state = profiles.current
        if (state.mode != ListenMode.PAUSED) return
        profiles.ifCurrent(state) {
            stopService(Intent(this, SenderService::class.java))
            scheduleRecovery()
        }
    }

    internal fun recordServiceStarted(trigger: StartTrigger) {
        metadata.edit(commit = true) {
            putInt("last_pid", Process.myPid())
            putInt("last_boot", bootCount)
            putLong("last_install", installedAt)
            putLong("last_start", System.currentTimeMillis())
        }
        updateStatus(GatewayMessage.CONNECTING, running = true)
        history.add(when (trigger) {
            StartTrigger.BOOT -> R.string.log_boot
            StartTrigger.UPGRADE -> R.string.log_update
            StartTrigger.WATCHDOG, StartTrigger.SYSTEM -> R.string.log_recovery
            StartTrigger.ACTIVITY -> R.string.log_start
        }, false)
        Log.i(LOG_TAG, "listener_started trigger=" + trigger.name + " mode=" + profiles.current.mode.name)
    }

    internal fun updateStatus(
        message: GatewayMessage,
        running: Boolean = currentStatus.value.running,
        success: Boolean = false,
    ) {
        val previous = currentStatus.value
        val now = SystemClock.elapsedRealtime()
        if (previous.running && running && lastProgress > 0 && now - lastProgress >= 90_000 &&
            previous.message !in listOf(GatewayMessage.WAITING_NETWORK, GatewayMessage.RATE_LIMITED)) {
            history.add(R.string.long_gap)
            Log.w(LOG_TAG, "listener_gap_seconds=" + (now - lastProgress) / 1000)
        }
        lastProgress = now
        val time = if (success) System.currentTimeMillis() else previous.lastSuccess
        if (success) {
            metadata.edit { putLong("last_success", time) }
            if (now - lastProgressLog >= 60_000) {
                lastProgressLog = now
                Log.i(LOG_TAG, "telegram_poll_ok")
            }
        }
        currentStatus.value = previous.copy(message = message, lastSuccess = time, running = running)
        if (running && (success || !previous.running)) watchScreenOff()
        if (previous.message != message) {
            Log.i(LOG_TAG, "listener_state=" + message.name)
            if (message != GatewayMessage.CONNECTING && message != GatewayMessage.IDLE) {
                history.add(message.text, message != GatewayMessage.ONLINE)
            }
        }
    }

    internal fun clearLastPoll() {
        metadata.edit { remove("last_success") }
        currentStatus.value = currentStatus.value.copy(lastSuccess = 0, receiptProblem = false)
    }

    internal fun updateReceiptProblem(reason: String?) {
        val previous = currentStatus.value
        if (previous.receiptProblem == (reason != null)) return
        currentStatus.value = previous.copy(receiptProblem = reason != null)
        if (reason != null) {
            history.add(R.string.receipt_pending)
            Log.w(LOG_TAG, "telegram_receipt_pending reason=" + reason)
        }
    }

    internal fun honorUserStop() {
        val plan = profiles.current
        // Older Android versions also report a package replacement as REASON_USER_REQUESTED.
        if (Build.VERSION.SDK_INT < 30 || plan.mode == ListenMode.PAUSED || bootCount < 0 ||
            metadata.getInt("last_boot", -1) != bootCount ||
            metadata.getLong("last_install", -1) != installedAt) return
        val previousPid = metadata.getInt("last_pid", 0)
        if (previousPid <= 0 || previousPid == Process.myPid()) return
        val started = metadata.getLong("last_start", 0)
        val exit = runCatching {
            getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(packageName, previousPid, 1)?.firstOrNull()
        }.getOrNull()
        if (exit != null && exit.timestamp >= started && exit.reason != ApplicationExitInfo.REASON_USER_REQUESTED) {
            history.add(when (exit.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> R.string.exit_memory
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_ANR -> R.string.exit_crash
                else -> R.string.exit_other
            })
            metadata.edit { remove("last_pid") }
        }
        if (exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED && exit.timestamp >= started) {
            if (profiles.holdAfterSystemStop(plan)) {
                metadata.edit { remove("last_pid") }
                stopListener()
                refreshInbox()
                updateStatus(GatewayMessage.SYSTEM_STOP)
            }
        }
    }

    internal companion object {
        private const val LOG_TAG = "CastoriceGateway"
        private const val RECOVERY_WORK = "gateway_listener_recovery"
        const val DEADLINE = "gateway_screen_off_deadline"
    }
}

internal val Context.gateway: GatewayApp get() = applicationContext as GatewayApp

class RecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext.gateway
        if (!app.profiles.current.recovery) return Result.success()
        withContext(Dispatchers.Main.immediate) { app.honorUserStop() }
        if (GatewayApp.DEADLINE in tags) {
            if (!app.poweredListening()) return Result.success()
            Log.i("CastoriceGateway", "screen_off_check")
        }
        if (app.profiles.current.receive.enabled) withContext(Dispatchers.IO) {
            runCatching { app.forwarding.refresh(recover = true) }.onFailure { app.history.add(R.string.rx_store_error) }
        }
        val startedAt = System.currentTimeMillis()
        if (withContext(Dispatchers.Main.immediate) { app.recoverListener() }) {
            // JobScheduler keeps the CPU awake for this bounded recovery attempt.
            withTimeoutOrNull(45_000L) { app.status.first { it.lastSuccess >= startedAt } }
        }
        return Result.success()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val trigger = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> StartTrigger.BOOT
            Intent.ACTION_MY_PACKAGE_REPLACED -> StartTrigger.UPGRADE
            else -> return
        }
        context.gateway.apply {
            if (!profiles.current.recovery) return
            requestStart(trigger)
            if (profiles.current.receive.enabled) refreshInbox()
            scheduleRecovery()
        }
    }
}

class NotificationPauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.gateway
        val pending = goAsync()
        app.scope.launch {
            try {
                withContext(Dispatchers.IO) { app.profiles.pause() }
                app.stopListener()
            } catch (_: IllegalStateException) {
                app.updateStatus(GatewayMessage.LOCAL_ERROR)
            } finally {
                pending.finish()
            }
        }
    }
}
