package local.s20.smsdispatch

import android.Manifest
import android.app.Application
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

internal class BindingCode(private val issuedAt: Long = SystemClock.elapsedRealtime()) {
    val value = (SecureRandom().nextInt(90_000_000) + 10_000_000).toString()

    fun remainingMillis(now: Long = SystemClock.elapsedRealtime()) =
        (issuedAt + 300_000L - now).coerceAtLeast(0L)
}

internal data class Feedback(@get:StringRes val message: Int, val error: Boolean = false, val count: Int? = null)
internal data class ScreenOperation(val busy: Boolean = false, val feedback: Feedback? = null)

class GatewayViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.gateway
    private val store = app.profiles
    private val currentOperation = MutableStateFlow(ScreenOperation())
    private val hardware = MutableStateFlow(DeviceState.read(app))
    internal val device = hardware.asStateFlow()
    internal val operation = currentOperation.asStateFlow()
    internal val profile get() = store.changes
    internal val status get() = app.status
    internal val forwarding get() = app.forwarding.status
    internal val history get() = app.history.events

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { store.identifyLegacy() }.onFailure { app.history.add(R.string.status_invalid_profile) }
        }
    }

    internal fun onVisible() {
        refreshDevice()
        app.requestStart(StartTrigger.ACTIVITY)
        if (app.status.value.stale(System.currentTimeMillis())) app.recoverListener()
        app.scheduleRecovery()
        app.refreshInbox()
    }

    internal fun refreshDevice() {
        viewModelScope.launch { hardware.value = withContext(Dispatchers.IO) { DeviceState.read(app) } }
    }

    internal fun reconnect() {
        app.recoverListener(force = true)
        app.refreshInbox()
        refreshDevice()
    }

    internal fun bind(tokenInput: String, ownerInput: String, incoming: Boolean, code: BindingCode?) {
        if (code?.remainingMillis() == 0L) return showError(R.string.code_expired)
        val token = tokenInput.trim()
        val entered = ownerInput.trim().toLongOrNull()
        if (ProfileStore.botIdFromToken(token) == null ||
            (code == null && (entered == null || !ProfileStore.validUserId(entered)))) {
            showError(R.string.binding_invalid)
            return
        }
        val plan = store.current
        runOperation(R.string.binding_progress) {
            val api = BotApi(token)
            val owner = if (code != null) api.findOwner(code.value) ?: return@runOperation Feedback(
                R.string.code_missing, error = true,
            ) else checkNotNull(entered)
            val verified = api.verify(owner, incoming)
            if (code?.remainingMillis() == 0L) return@runOperation Feedback(R.string.code_expired, error = true)
            if (!store.saveBinding(plan, token, owner, verified.id, verified.username, incoming)) return@runOperation changed()
            if (!incoming) withContext(Dispatchers.Main.immediate) { app.clearLastPoll() }
            Feedback(R.string.binding_saved)
        }
    }

    internal fun forget(incoming: Boolean) = modify { plan ->
        store.forget(plan, incoming).also { if (it && !incoming) app.clearLastPoll() }
    }

    internal fun enableSending(sim: Int) {
        if (!app.canSendSms()) return showError(R.string.status_missing_sms)
        if (!app.smsCapable() || !DeviceState.read(app).canUse(sim, false)) {
            return showError(R.string.status_invalid_sim)
        }
        modify { store.arm(it, sim) }
    }

    internal fun enableReceiving(sim: Int) {
        if (!app.granted(Manifest.permission.RECEIVE_SMS)) return showError(R.string.rx_permission)
        if (!app.smsCapable() || !DeviceState.read(app).canUse(sim, true)) {
            return showError(R.string.status_invalid_sim)
        }
        val plan = store.current
        runOperation(R.string.binding_progress) {
            val profile = store.incomingTarget(plan) ?: return@runOperation changed()
            val target = BotApi(profile.token).verify(profile.owner, receivingOnly = true)
            if (!store.configureReceive(plan, true, sim, target)) return@runOperation changed()
            app.history.add(R.string.rx_started, false)
            withContext(Dispatchers.Main.immediate) { app.scheduleRecovery() }
            Feedback(R.string.rx_started)
        }
    }

    internal fun stopReceiving() = modify { plan ->
        store.configureReceive(plan, false).also {
            if (it) {
                app.forwarding.stop()
                app.history.add(R.string.rx_stopped, false)
            }
        }
    }

    internal fun startCheck() = modify { store.startCheck(it) }
    internal fun pause() = modify { store.pause(it) }
    internal fun quick(value: Boolean) = modify { store.setQuick(it, value) }
    internal fun recovery(value: Boolean) = modify { store.setRecovery(it, value) }
    internal fun poweredPolling(value: Boolean) = modify { store.setPoweredPolling(it, value) }
    internal fun theme(value: ThemeChoice) = modify { store.setTheme(it, value) }
    internal fun template(type: Template, value: String) = modify(R.string.template_saved) {
        store.saveTemplate(it, type, value)
    }

    internal fun clearHistory() = app.history.clear()

    internal fun selfCheck() = runOperation(R.string.self_check_progress) {
        Feedback(R.string.self_check_passed, count = LocalVerification.run(app))
    }

    private fun changed() = Feedback(R.string.settings_changed, error = true)

    private fun modify(@StringRes success: Int? = null, action: (ProfileState) -> Boolean) {
        val plan = store.current
        runOperation {
            if (!action(plan)) return@runOperation changed()
            withContext(Dispatchers.Main.immediate) {
                if (store.current.mode == ListenMode.PAUSED) app.stopListener()
                else app.requestStart(StartTrigger.ACTIVITY)
                app.scheduleRecovery()
            }
            success?.let { Feedback(it) }
        }
    }

    internal fun showError(@StringRes message: Int) {
        if (!operation.value.busy) currentOperation.value = ScreenOperation(feedback = Feedback(message, error = true))
    }

    internal fun dismissFeedback() {
        if (!operation.value.busy) currentOperation.value = ScreenOperation()
    }

    private fun runOperation(@StringRes progress: Int? = null, action: suspend () -> Feedback?) {
        if (operation.value.busy) return
        currentOperation.value = ScreenOperation(busy = true, feedback = progress?.let { Feedback(it) })
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: BotError) {
                val message = when {
                    error.invalidChat -> R.string.binding_chat
                    error.status == 401 || error.status == 404 -> R.string.status_token_rejected
                    error.status == 409 -> R.string.status_conflict
                    error.status == 429 -> R.string.status_rate_limited
                    else -> R.string.binding_network
                }
                Feedback(message, error = true)
            } catch (_: java.io.IOException) {
                Feedback(R.string.binding_network, error = true)
            } catch (_: org.json.JSONException) {
                Feedback(R.string.binding_network, error = true)
            } catch (_: Exception) {
                Feedback(if (progress == R.string.self_check_progress) R.string.self_check_failed
                    else R.string.status_local_error, error = true)
            }
            currentOperation.value = ScreenOperation(feedback = result)
        }
    }
}
