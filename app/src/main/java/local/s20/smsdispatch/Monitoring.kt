package local.s20.smsdispatch

import android.content.Context
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

internal enum class ReplyLanguage(val label: Int) {
    SYSTEM(R.string.system), CHINESE(R.string.reply_zh), ENGLISH(R.string.reply_en);

    fun context(base: Context): Context {
        if (this == SYSTEM) return base
        return base.createConfigurationContext(Configuration(base.resources.configuration).apply {
            setLocale(if (this@ReplyLanguage == CHINESE) Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH)
        })
    }
}

internal const val GAP_MILLIS = 5 * 60_000L

internal fun pollGapStart(armedAt: Long, previous: Long, now: Long): Long? =
    maxOf(armedAt, previous).takeIf { armedAt > 0 && now - it >= GAP_MILLIS }

internal fun Context.connected(): Boolean {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return false
    return manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(
        NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

internal fun Context.powerLabel() = if (getSystemService(BatteryManager::class.java)?.isCharging == true)
    R.string.on_power else R.string.on_battery

internal fun Context.commandHelp(quick: Boolean, status: Boolean): String = buildList {
    add(getString(R.string.reply_format_error))
    add(getString(R.string.command_sample))
    if (quick) add(getString(R.string.reply_quick))
    if (status) add(getString(R.string.reply_status_hint))
}.joinToString("\n")

internal fun ListenerStatus.connectionLabel(armedAt: Long, now: Long): Int = when {
    message != GatewayMessage.ONLINE -> message.text
    !running || lastSuccess < armedAt -> R.string.status_connecting
    stale(now) -> R.string.poll_stale
    else -> R.string.gateway_online
}

private fun DeviceState.receiveLabel(rx: ReceivePlan): Int = when {
    !rx.enabled -> R.string.disabled
    !receive -> R.string.permission_denied
    rx.paused -> R.string.rx_held
    !canUse(rx.sim, true) -> R.string.status_invalid_sim
    else -> R.string.enabled
}

private fun DeviceState.sendLabel(sim: Int): Int = when {
    !send -> R.string.permission_denied
    !canUse(sim, false) -> R.string.status_invalid_sim
    else -> R.string.enabled
}

// Basic health is always shown below the template. It never needs a queue read or a second API call.
internal fun Context.helpWithStatus(
    plan: ProfileState, listener: ListenerStatus, device: DeviceState, now: Long,
): String = buildString {
    append(commandHelp(plan.quickCommand, plan.remoteStatus))
    append("\n\n")
    append(getString(listener.connectionLabel(plan.armedAt, now)))
    append('\n')
    append(getString(R.string.compact_channels,
        getString(device.receiveLabel(plan.receive)), getString(device.sendLabel(plan.subscriptionId))))
}

internal fun GatewayApp.replyText(plan: ProfileState, receipt: Journal.Receipt, now: Long): String? {
    val strings = plan.replyLanguage.context(this)
    val label = strings.getString(receipt.state.label)
    val recovery = receipt.state == AttemptState.RECOVERED
    val hint = receipt.state == AttemptState.FORMAT_ERROR
    if (!hint && !recovery && receipt.state != AttemptState.STATUS) {
        return Template.RECEIPT.render(plan.receipt, label, at = receipt.created)
    }

    // Discard old informational replies across pause/re-arm, but never drop late SMS results.
    if (plan.mode != ListenMode.SEND || receipt.created < plan.armedAt) return null
    if (!recovery && now - receipt.created !in 0L..600_000L) return null
    val listener = status.value
    if (hint) return strings.helpWithStatus(plan, listener, DeviceState.read(this), now)
    val allowed = if (recovery) plan.recoveryNotice else plan.remoteStatus
    if (!allowed) return null

    val heading = if (recovery) label + "\n" +
        strings.getString(R.string.monitor_gap, (receipt.created + receipt.messageId) / 60_000) else label
    val device = DeviceState.read(this)
    // A separately bound inbox may belong to someone else. Keep its activity private.
    val sharedOwner = plan.receive.binding?.owner == plan.binding?.owner
    val rx = if (sharedOwner) {
        runCatching { forwarding.refresh(); forwarding.status.value }.getOrNull()
    } else null
    val incoming = device.receiveLabel(plan.receive)
    val last = listener.lastSuccess.takeIf { it >= plan.armedAt }?.let(::formatTime) ?: "—"
    return strings.getString(R.string.monitor_summary,
        heading + "\n" + strings.getString(listener.connectionLabel(plan.armedAt, now)),
        strings.getString(if (incoming == R.string.enabled) rx?.error ?: incoming else incoming),
        strings.getString(device.sendLabel(plan.subscriptionId)), rx?.queued?.toString() ?: "—", last,
        strings.getString(powerLabel()))
}

internal data class Pulse(val last: Long = 0, val failed: Boolean = false)

/** Runs only after a successful poll. A missing pulse can be detected independently of the phone. */
internal class Heartbeat(private val app: GatewayApp) {
    private val prefs = app.getSharedPreferences("pulse", Context.MODE_PRIVATE)
    private val pulse = MutableStateFlow(Pulse(prefs.getLong("last", 0), prefs.getBoolean("failed", false)))
    val status = pulse.asStateFlow()
    private var attempted = 0L
    private var inFlight = false

    @Synchronized
    fun reset() {
        attempted = 0L
        prefs.edit { clear() }
        pulse.value = Pulse()
    }

    @Synchronized
    fun onPoll(plan: ProfileState, now: Long) {
        if (!plan.heartbeat || plan.mode != ListenMode.SEND || inFlight ||
            now - attempted in 0L until GAP_MILLIS) return
        attempted = now
        inFlight = true
        app.scope.launch(Dispatchers.IO) {
            try {
                val ok = runCatching {
                    val url = app.profiles.heartbeatUrl(plan) ?: return@launch
                    client.newCall(request(url)).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                app.profiles.ifCurrent(plan) {
                    pulse.value = Pulse(if (ok) now else pulse.value.last, !ok)
                    prefs.edit { putLong("last", pulse.value.last); putBoolean("failed", !ok) }
                    if (!ok) app.history.add(R.string.heartbeat_failed)
                }
            } finally {
                synchronized(this@Heartbeat) { inFlight = false }
            }
        }
    }

    companion object {
        private val client by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
        }

        fun valid(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            return url.length <= 2048 && parsed.isHttps && parsed.username.isEmpty() &&
                parsed.password.isEmpty() && parsed.fragment == null && url.none { it.isWhitespace() }
        }

        fun request(url: String): Request {
            require(valid(url))
            return Request.Builder().url(url).post(ByteArray(0).toRequestBody()).build()
        }
    }
}
