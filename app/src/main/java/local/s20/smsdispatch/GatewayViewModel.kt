package local.s20.smsdispatch

import android.app.Application
import android.telephony.SubscriptionManager
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class Feedback(@get:StringRes val message: Int, val error: Boolean = false, val count: Int? = null)

internal data class ScreenOperation(
    val busy: Boolean = false,
    val feedback: Feedback? = null,
    val savedBindings: Int = 0,
)

class GatewayViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.gateway
    private val currentOperation = MutableStateFlow(ScreenOperation())
    internal val operation = currentOperation.asStateFlow()
    internal val profile get() = app.profiles.changes
    internal val status get() = app.status

    internal fun onVisible() {
        app.requestStart(StartTrigger.ACTIVITY)
        app.scheduleRecovery()
    }

    internal fun bind(tokenInput: String, ownerInput: String) {
        val token = tokenInput.trim()
        val owner = ownerInput.trim().toLongOrNull()
        if (ProfileStore.botIdFromToken(token) == null || owner == null || !ProfileStore.validUserId(owner)) {
            showError(R.string.binding_invalid)
            return
        }
        val plan = app.profiles.current
        runOperation(R.string.binding_progress) {
            val verifiedId = BotApi(token).verifyBinding(owner)
            if (app.profiles.saveBinding(plan, token, owner, verifiedId)) {
                withContext(Dispatchers.Main.immediate) {
                    app.clearLastPoll()
                    currentOperation.value = currentOperation.value.copy(
                        savedBindings = currentOperation.value.savedBindings + 1,
                    )
                }
                Feedback(R.string.binding_saved)
            } else {
                Feedback(R.string.settings_changed, error = true)
            }
        }
    }

    internal fun enableSending() {
        if (!app.canSendSms()) {
            showError(R.string.status_missing_sms)
            return
        }
        val subscription = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (!SubscriptionManager.isUsableSubscriptionId(subscription)) {
            showError(R.string.status_invalid_sim)
            return
        }
        val plan = app.profiles.current
        runOperation {
            if (app.profiles.arm(plan, subscription)) {
                withContext(Dispatchers.Main.immediate) { onVisible() }
                null
            } else {
                Feedback(R.string.settings_changed, error = true)
            }
        }
    }

    internal fun startCheck() {
        val plan = app.profiles.current
        runOperation {
            if (app.profiles.startCheck(plan)) {
                withContext(Dispatchers.Main.immediate) { onVisible() }
                null
            } else {
                Feedback(R.string.settings_changed, error = true)
            }
        }
    }

    internal fun pause() {
        val plan = app.profiles.current
        runOperation {
            if (app.profiles.pause(plan)) withContext(Dispatchers.Main.immediate) { app.stopListener() }
            null
        }
    }

    internal fun selfCheck() = runOperation(R.string.self_check_progress) {
        Feedback(R.string.self_check_passed, count = LocalVerification.run(app))
    }

    internal fun showError(@StringRes message: Int) {
        if (!currentOperation.value.busy) {
            currentOperation.value = currentOperation.value.copy(feedback = Feedback(message, error = true))
        }
    }

    private fun runOperation(@StringRes progress: Int? = null, action: suspend () -> Feedback?) {
        if (currentOperation.value.busy) return
        currentOperation.value = currentOperation.value.copy(
            busy = true, feedback = progress?.let { Feedback(it) },
        )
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
            currentOperation.value = currentOperation.value.copy(busy = false, feedback = result)
        }
    }
}
