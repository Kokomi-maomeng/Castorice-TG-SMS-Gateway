package local.s20.smsdispatch

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
)

internal enum class StartTrigger { ACTIVITY, BOOT, UPGRADE, WATCHDOG, SYSTEM }

class GatewayApp : Application() {
    internal val profiles by lazy { ProfileStore(this) }
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val metadata by lazy { getSharedPreferences("gateway_runtime", MODE_PRIVATE) }
    private val bootCount by lazy { Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) }
    @Suppress("DEPRECATION")
    private val installedAt by lazy { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }
    private val currentStatus by lazy {
        MutableStateFlow(ListenerStatus(GatewayMessage.IDLE, metadata.getLong("last_success", 0)))
    }
    internal val status get() = currentStatus.asStateFlow()
    private val recoveryRequests = MutableStateFlow(0L)
    internal val recoverySignals = recoveryRequests.asStateFlow()

    internal fun requestStart(trigger: StartTrigger): Boolean {
        honorUserStop()
        val plan = profiles.current
        if (!canListen(plan) || currentStatus.value.running) return false
        return try {
            startForegroundService(Intent(this, SenderService::class.java).putExtra("trigger", trigger.name))
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            updateStatus(GatewayMessage.BACKGROUND_BLOCKED)
            false
        } catch (_: SecurityException) {
            updateStatus(GatewayMessage.OPEN_FAILED)
            false
        }
    }

    internal fun recoverListener(): Boolean {
        val state = currentStatus.value
        val recentPoll = System.currentTimeMillis() - state.lastSuccess in 0L until 90_000L
        if (state.running && state.message == GatewayMessage.ONLINE && recentPoll) return false

        val network = getSystemService(ConnectivityManager::class.java)
        val connected = network.getNetworkCapabilities(network.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!state.running) return requestStart(StartTrigger.WATCHDOG) && connected
        if (!connected || !canListen(profiles.current)) return false

        recoveryRequests.value += 1
        Log.i(LOG_TAG, "watchdog_reconnect")
        return true
    }

    internal fun canListen(plan: ProfileState): Boolean =
        plan.hasBinding && when (plan.mode) {
            ListenMode.SEND -> canSendSms()
            ListenMode.CHECK -> true
            ListenMode.PAUSED -> false
        }

    internal fun canSendSms(): Boolean =
        checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    internal fun scheduleRecovery() {
        if (profiles.current.mode == ListenMode.PAUSED) return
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
            WorkManager.getInstance(this).cancelUniqueWork(RECOVERY_WORK)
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
        Log.i(LOG_TAG, "listener_started trigger=" + trigger.name + " mode=" + profiles.current.mode.name)
    }

    internal fun updateStatus(
        message: GatewayMessage,
        running: Boolean = currentStatus.value.running,
        success: Boolean = false,
    ) {
        val previous = currentStatus.value
        val time = if (success) System.currentTimeMillis() else previous.lastSuccess
        if (success) metadata.edit { putLong("last_success", time) }
        currentStatus.value = previous.copy(message = message, lastSuccess = time, running = running)
        if (previous.message != message) Log.i(LOG_TAG, "listener_state=" + message.name)
    }

    internal fun clearLastPoll() {
        metadata.edit { remove("last_success") }
        currentStatus.value = currentStatus.value.copy(lastSuccess = 0, receiptProblem = false)
    }

    internal fun updateReceiptProblem(reason: String?) {
        val previous = currentStatus.value
        if (previous.receiptProblem == (reason != null)) return
        currentStatus.value = previous.copy(receiptProblem = reason != null)
        if (reason != null) Log.w(LOG_TAG, "telegram_receipt_pending reason=" + reason)
    }

    internal fun honorUserStop() {
        val plan = profiles.current
        // Older Android versions also report a package replacement as REASON_USER_REQUESTED.
        if (plan.mode == ListenMode.PAUSED || bootCount < 0 ||
            metadata.getInt("last_boot", -1) != bootCount ||
            metadata.getLong("last_install", -1) != installedAt) return
        val previousPid = metadata.getInt("last_pid", 0)
        if (previousPid <= 0 || previousPid == Process.myPid()) return
        val started = metadata.getLong("last_start", 0)
        val exit = runCatching {
            getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, previousPid, 1).firstOrNull()
        }.getOrNull()
        if (exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED && exit.timestamp >= started) {
            if (profiles.holdAfterSystemStop(plan)) {
                metadata.edit { remove("last_pid") }
                stopListener()
                updateStatus(GatewayMessage.SYSTEM_STOP)
            }
        }
    }

    private companion object {
        const val LOG_TAG = "CastoriceGateway"
        const val RECOVERY_WORK = "gateway_listener_recovery"
    }
}

internal val Context.gateway: GatewayApp get() = applicationContext as GatewayApp

class RecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext.gateway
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
            requestStart(trigger)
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
