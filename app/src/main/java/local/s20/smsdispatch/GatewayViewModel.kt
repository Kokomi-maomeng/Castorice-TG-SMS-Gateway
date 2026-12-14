package local.s20.smsdispatch

import android.Manifest
import android.app.Application
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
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

internal class PendingPermission(private val saved: SavedStateHandle) {
    fun begin(incoming: Boolean, sim: Int, plan: ProfileState): Boolean {
        if (saved.contains(KEY) || !canEnable(incoming, plan)) return false
        // The persisted profile generation changes even if a token is replaced with the same bot ID.
        saved[KEY] = longArrayOf(if (incoming) 1 else 0, sim.toLong(), plan.generation)
        return true
    }

    fun take(incoming: Boolean, plan: ProfileState): Int? {
        val value = saved.remove<LongArray>(KEY) ?: return null
        if (value.size != 3 || (value[0] == 1L) != incoming ||
            value[2] != plan.generation || !canEnable(incoming, plan)) return null
        return value[1].toInt()
    }

    private fun canEnable(incoming: Boolean, plan: ProfileState) =
        if (incoming) !plan.receive.enabled && plan.receive.binding != null
        else plan.hasBinding && plan.mode == ListenMode.PAUSED

    private companion object { const val KEY = "pending_sms_permission" }
}

class GatewayViewModel(application: Application, saved: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application.gateway
    private val permission = PendingPermission(saved)
    // Unsaved allowlists survive rotation but never enter a Bundle or a disk-backed saved state.
    private val drafts = mutableMapOf<Boolean, String>()
    internal fun numberDraft(incoming: Boolean, rules: TrafficRules) =
        drafts[incoming] ?: rules.numbers.joinToString("\n")
    internal fun setNumberDraft(incoming: Boolean, value: String) { drafts[incoming] = value }
    internal fun clearNumberDraft(incoming: Boolean) { drafts.remove(incoming) }
    private val store = app.profiles
    private val currentOperation = MutableStateFlow(ScreenOperation())
    private val hardware = MutableStateFlow(DeviceState.read(app))
    internal val device = hardware.asStateFlow()
    internal val operation = currentOperation.asStateFlow()
    internal val profile get() = store.changes
    internal val status get() = app.status
    internal val forwarding get() = app.forwarding.status
    internal val pulse get() = app.heartbeat.status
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

    internal fun refreshQueue() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.forwarding.refresh() }.onFailure { app.history.add(R.string.rx_store_error) }
        }
    }

    internal fun reconnect() {
        app.recoverListener(force = true)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.forwarding.wake() }.onFailure { app.history.add(R.string.rx_store_error) }
        }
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

    internal fun beginPermission(incoming: Boolean, sim: Int) = permission.begin(incoming, sim, store.current)

    internal fun finishPermission(incoming: Boolean, granted: Boolean) {
        refreshDevice()
        val expected = store.current
        val sim = permission.take(incoming, expected)
        if (!granted) return showError(R.string.permission_denied)
        if (sim == null) return showError(R.string.settings_changed)
        if (incoming) enableReceiving(sim, expected) else enableSending(sim, expected)
    }

    internal fun enableSending(sim: Int, expected: ProfileState = store.current) {
        if (!app.canSendSms()) return showError(R.string.status_missing_sms)
        if (!app.smsCapable() || !DeviceState.read(app).canUse(sim, false)) {
            return showError(R.string.status_invalid_sim)
        }
        modify { it === expected && store.arm(expected, sim) }
    }

    internal fun enableReceiving(sim: Int, plan: ProfileState = store.current) {
        if (!app.granted(Manifest.permission.RECEIVE_SMS)) return showError(R.string.rx_permission)
        if (!app.smsCapable() || !DeviceState.read(app).canUse(sim, true)) {
            return showError(R.string.status_invalid_sim)
        }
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

    internal fun pauseForwarding(value: Boolean) = modify { plan ->
        store.pauseForwarding(plan, value).also { if (it) app.forwarding.wake() }
    }

    internal fun queueAction(session: String, item: QueueEntry, discard: Boolean) = runOperation {
        if (app.forwarding.act(session, item, discard)) null else changed()
    }

    internal fun sensitive(value: Boolean) = modify { store.sensitive(it, value) }

    internal fun rules(incoming: Boolean, value: TrafficRules) = modify(R.string.rules_saved) {
        store.rules(it, incoming, value)
    }

    internal suspend fun usage(incoming: Boolean, sim: Int): Usage? = withContext(Dispatchers.IO) {
        runCatching {
            if (incoming) return@runCatching app.forwarding.usage(sim)
            val path = app.getDatabasePath(Journal.ALLOWANCE)
            if (!path.exists()) return@runCatching Usage(0, 0)
            android.database.sqlite.SQLiteDatabase.openDatabase(path.absolutePath, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                DailyUsage(db).read(localDay(System.currentTimeMillis()), sim)
            }
        }.getOrNull()
    }

    internal fun language(value: ReplyLanguage) = modify { store.language(it, value) }
    internal fun monitoring(status: Boolean, notices: Boolean) = modify { store.monitoring(it, status, notices) }
    internal fun heartbeat(url: String?) = modify { plan ->
        store.heartbeat(plan, url).also { if (it) app.heartbeat.reset() }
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
