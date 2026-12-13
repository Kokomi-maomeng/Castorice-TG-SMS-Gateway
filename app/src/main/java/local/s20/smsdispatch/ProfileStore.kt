package local.s20.smsdispatch

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class ListenMode { PAUSED, CHECK, SEND }

internal data class Binding(val id: Long, val owner: Long, val username: String) {
    val label get() = if (username.isBlank()) "Bot · $id" else "@$username"
    val privateId get() = "••••" + owner.toString().takeLast(4)
}

internal data class ReceivePlan(
    val binding: Binding?,
    val separate: Boolean,
    val session: String,
    val sim: Int,
    val template: String,
) {
    val enabled get() = session.isNotEmpty() && binding != null
}

internal data class ProfileState(
    val hasBinding: Boolean,
    val armedAt: Long,
    val subscriptionId: Int,
    val checkOnly: Boolean,
    val pauseReason: GatewayMessage?,
    val revision: Long,
    val binding: Binding?,
    val receive: ReceivePlan,
    val outgoing: String,
    val receipt: String,
    val recovery: Boolean,
    val poweredPolling: Boolean,
    val theme: ThemeChoice,
    val quickCommand: Boolean,
) {
    val mode: ListenMode
        get() = when {
            pauseReason == GatewayMessage.SYSTEM_STOP -> ListenMode.PAUSED
            checkOnly -> ListenMode.CHECK
            armedAt > 0 -> ListenMode.SEND
            else -> ListenMode.PAUSED
        }
}

internal class BotProfile(val token: String, val owner: Long, val journalScope: Long)

internal class ProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences("sender_profile", Context.MODE_PRIVATE)
    private val lock = Any()
    private val state = MutableStateFlow(readState(0))
    val changes = state.asStateFlow()
    val current: ProfileState get() = state.value

    fun load(expected: ProfileState): BotProfile? = synchronized(lock) {
        if (current !== expected || !current.hasBinding) return null
        BotProfile(readToken(), preferences.getLong("owner", 0).also { check(validUserId(it)) },
            preferences.getLong("journal_scope", 0).also { check(it == 0L || validUserId(it)) })
    }

    fun loadIncoming(session: String): BotProfile? = synchronized(lock) {
        val plan = current.receive
        if (!plan.enabled || plan.session != session) return null
        readIncoming(plan)
    }

    fun incomingTarget(expected: ProfileState): BotProfile? = synchronized(lock) {
        if (expected !== current) return null
        readIncoming(expected.receive)
    }

    private fun readIncoming(plan: ReceivePlan): BotProfile {
        val bot = checkNotNull(plan.binding)
        val token = readToken(if (plan.separate) "in_sealed_token" else "sealed_token")
        check(botIdFromToken(token) == bot.id)
        return BotProfile(token, bot.owner, bot.id)
    }

    fun saveBinding(expected: ProfileState, token: String, owner: Long, botId: Long,
                    username: String = "", incoming: Boolean = false): Boolean =
        ifCurrent(expected) {
            check(canEditBinding(expected, incoming))
            require(validUserId(owner) && validUserId(botId) && botIdFromToken(token) == botId)
            val envelope = sealToken(token)
            if (incoming) {
                update {
                    putString("in_sealed_token", envelope)
                    putLong("in_owner", owner)
                    putLong("in_bot_id", botId)
                    putString("in_username", username)
                }
                return@ifCurrent
            }
            val oldBot = preferences.getLong("legacy_bot_id", 0).takeIf { it > 0 }
                ?: if (expected.hasBinding && !preferences.contains("journal_scope")) {
                    // Associate the inherited journal with its bot before changing the binding.
                    runCatching { botIdFromToken(readToken()) }.getOrNull()
                } else {
                    null
                }
            update {
                putString("sealed_token", envelope)
                putLong("owner", owner)
                putLong("bot_id", botId)
                putString("username", username)
                putLong("legacy_bot_id", oldBot ?: 0)
                putLong("journal_scope", if (oldBot == botId) 0 else botId)
                putLong("armed_at", 0)
                putBoolean("check_only", false)
                remove("sim")
                remove("pause_reason")
            }
        }

    fun canEditBinding(plan: ProfileState, incoming: Boolean) =
        if (incoming) !plan.receive.enabled
        else plan.mode == ListenMode.PAUSED && (!plan.receive.enabled || plan.receive.separate)

    fun forget(expected: ProfileState, incoming: Boolean) = ifCurrent(expected) {
        check(canEditBinding(expected, incoming))
        val prefix = if (incoming) "in_" else ""
        val inherited = if (!incoming && !preferences.contains("journal_scope")) expected.binding?.id else null
        update {
            listOf("sealed_token", "owner", "bot_id", "username").forEach { remove(prefix + it) }
            if (!incoming) {
                if (inherited != null) putLong("legacy_bot_id", inherited)
                remove("armed_at")
                remove("sim")
                remove("pause_reason")
            }
        }
    }

    fun configureReceive(expected: ProfileState, enabled: Boolean, sim: Int = expected.receive.sim,
                         verified: Binding? = null) =
        ifCurrent(expected) {
            require(sim == ANY_SIM || usableSim(sim))
            val target = expected.receive.binding
            check(!enabled || target != null)
            if (verified != null) check(verified.id == target?.id && verified.owner == target.owner)
            update {
                if (verified != null) putString(if (expected.receive.separate) "in_username" else "username",
                    verified.username)
                putInt("in_sim", sim)
                if (enabled) putString("in_session", UUID.randomUUID().toString()) else remove("in_session")
            }
        }

    fun saveTemplate(expected: ProfileState, template: Template, value: String) = ifCurrent(expected) {
        require(template.valid(value))
        if (template == Template.OUTGOING) check(expected.mode == ListenMode.PAUSED)
        update { putString(template.name, value) }
    }

    fun setQuick(expected: ProfileState, enabled: Boolean) = ifCurrent(expected) {
        check(expected.mode == ListenMode.PAUSED)
        update { putBoolean("quick", enabled) }
    }

    fun setTheme(expected: ProfileState, theme: ThemeChoice) = ifCurrent(expected) {
        update { putString("theme", theme.name) }
    }

    fun setRecovery(expected: ProfileState, enabled: Boolean) = ifCurrent(expected) {
        update { putBoolean("recovery", enabled) }
    }

    fun setPoweredPolling(expected: ProfileState, enabled: Boolean) = ifCurrent(expected) {
        update { putBoolean("powered_polling", enabled) }
    }

    fun arm(expected: ProfileState, subscriptionId: Int): Boolean = ifCurrent(expected) {
        check(current.hasBinding && usableSim(subscriptionId))
        update {
            putLong("armed_at", System.currentTimeMillis())
            putInt("sim", subscriptionId)
            putBoolean("check_only", false)
            remove("pause_reason")
        }
    }

    fun startCheck(expected: ProfileState): Boolean = ifCurrent(expected) {
        check(current.hasBinding)
        update {
            putBoolean("check_only", true)
            remove("pause_reason")
        }
    }

    fun pause(expected: ProfileState = current, reason: GatewayMessage? = null): Boolean =
        ifCurrent(expected) {
            update {
                putLong("armed_at", 0)
                putBoolean("check_only", false)
                putString("pause_reason", reason?.name)
            }
        }

    fun holdAfterSystemStop(expected: ProfileState): Boolean = ifCurrent(expected) {
        update {
            putBoolean("check_only", false)
            remove("in_session")
            putString("pause_reason", GatewayMessage.SYSTEM_STOP.name)
        }
    }

    fun ifCurrent(expected: ProfileState, action: () -> Unit): Boolean = synchronized(lock) {
        if (current !== expected) return false
        action()
        true
    }

    private fun binding(prefix: String): Binding? {
        if (!preferences.contains(prefix + "sealed_token")) return null
        val id = preferences.getLong(prefix + "bot_id", 0)
        return Binding(id, preferences.getLong(prefix + "owner", 0),
            preferences.getString(prefix + "username", "").orEmpty())
    }

    // v1.0 did not persist a display identity. Populate it off the main thread, without changing modes.
    fun identifyLegacy() = synchronized(lock) {
        val plan = current
        if (plan.binding?.id == 0L) {
            val id = checkNotNull(botIdFromToken(readToken()))
            update { putLong("bot_id", id) }
        }
    }

    private fun pattern(type: Template) = preferences.getString(type.name, null)
        ?.takeIf(type::valid) ?: type.initial

    private fun readState(revision: Long) = ProfileState(
        hasBinding = preferences.contains("sealed_token"),
        armedAt = preferences.getLong("armed_at", 0),
        subscriptionId = preferences.getInt("sim", ANY_SIM),
        checkOnly = preferences.getBoolean("check_only", false),
        pauseReason = preferences.getString("pause_reason", null)?.let { name ->
            GatewayMessage.entries.firstOrNull { it.name == name }
        },
        revision = revision,
        binding = binding(""),
        receive = ReceivePlan(binding("in_") ?: binding(""), preferences.contains("in_sealed_token"),
            preferences.getString("in_session", "").orEmpty(), preferences.getInt("in_sim", ANY_SIM),
            pattern(Template.INCOMING)),
        outgoing = pattern(Template.OUTGOING),
        receipt = pattern(Template.RECEIPT),
        recovery = preferences.getBoolean("recovery", true),
        poweredPolling = preferences.getBoolean("powered_polling", true),
        theme = ThemeChoice.entries.find { it.name == preferences.getString("theme", null) } ?: ThemeChoice.SYSTEM,
        quickCommand = preferences.getBoolean("quick", false),
    )

    private fun update(action: SharedPreferences.Editor.() -> Unit) {
        val previous = state.value
        if (!preferences.edit().apply(action).commit()) {
            state.value = previous.copy(armedAt = 0, checkOnly = false, pauseReason = GatewayMessage.LOCAL_ERROR,
                receive = previous.receive.copy(session = ""),
                revision = previous.revision + 1)
            error("Could not persist gateway configuration")
        }
        state.value = readState(previous.revision + 1)
    }

    private fun sealToken(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, gatewayKey(create = true))
        return encode(cipher.iv) + "." + encode(cipher.doFinal(token.toByteArray(Charsets.US_ASCII)))
    }

    private fun readToken(name: String = "sealed_token"): String {
        val parts = preferences.getString(name, "").orEmpty().split('.')
        check(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        cipher.init(Cipher.DECRYPT_MODE, gatewayKey(create = false), GCMParameterSpec(128, iv))
        val token = cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.US_ASCII)
        check(botIdFromToken(token) != null)
        return token
    }

    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)

    companion object {
        private val tokenFormat = Regex("[0-9]{6,15}:[A-Za-z0-9_-]{30,80}")

        fun validUserId(id: Long): Boolean = id in 1 until (1L shl 52)

        fun botIdFromToken(token: String): Long? = if (tokenFormat.matches(token)) {
            token.substringBefore(':').toLong().takeIf(::validUserId)
        } else {
            null
        }
    }
}

@Synchronized
internal fun gatewayKey(create: Boolean, alias: String = "S20SmsBotToken"): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    check(create)
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        generateKey()
    }
}
