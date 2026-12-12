package local.s20.smsdispatch

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.telephony.SubscriptionManager
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class ListenMode { PAUSED, CHECK, SEND }

internal data class ProfileState(
    val hasBinding: Boolean,
    val armedAt: Long,
    val subscriptionId: Int,
    val checkOnly: Boolean,
    val pauseReason: GatewayMessage?,
    val revision: Long,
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

    fun saveBinding(expected: ProfileState, token: String, owner: Long, botId: Long): Boolean =
        ifCurrent(expected) {
            check(expected.mode == ListenMode.PAUSED)
            require(validUserId(owner) && validUserId(botId) && botIdFromToken(token) == botId)
            val oldBot = preferences.getLong("legacy_bot_id", 0).takeIf { it > 0 }
                ?: if (expected.hasBinding && !preferences.contains("journal_scope")) {
                    // Associate the inherited journal with its bot before changing the binding.
                    runCatching { botIdFromToken(readToken()) }.getOrNull()
                } else {
                    null
                }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, tokenKey(create = true))
            val ciphertext = cipher.doFinal(token.toByteArray(Charsets.US_ASCII))
            val envelope = encode(cipher.iv) + "." + encode(ciphertext)
            update {
                putString("sealed_token", envelope)
                putLong("owner", owner)
                putLong("legacy_bot_id", oldBot ?: 0)
                putLong("journal_scope", if (oldBot == botId) 0 else botId)
                putLong("armed_at", 0)
                putBoolean("check_only", false)
                remove("sim")
                remove("pause_reason")
            }
        }

    fun arm(expected: ProfileState, subscriptionId: Int): Boolean = ifCurrent(expected) {
        check(current.hasBinding && SubscriptionManager.isUsableSubscriptionId(subscriptionId))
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
            putString("pause_reason", GatewayMessage.SYSTEM_STOP.name)
        }
    }

    fun ifCurrent(expected: ProfileState, action: () -> Unit): Boolean = synchronized(lock) {
        if (current !== expected) return false
        action()
        true
    }

    private fun readState(revision: Long) = ProfileState(
        hasBinding = preferences.contains("sealed_token"),
        armedAt = preferences.getLong("armed_at", 0),
        subscriptionId = preferences.getInt("sim", SubscriptionManager.INVALID_SUBSCRIPTION_ID),
        checkOnly = preferences.getBoolean("check_only", false),
        pauseReason = preferences.getString("pause_reason", null)?.let { name ->
            GatewayMessage.entries.firstOrNull { it.name == name }
        },
        revision = revision,
    )

    private fun update(action: SharedPreferences.Editor.() -> Unit) {
        val previous = state.value
        if (!preferences.edit().apply(action).commit()) {
            state.value = previous.copy(armedAt = 0, checkOnly = false, pauseReason = GatewayMessage.LOCAL_ERROR,
                revision = previous.revision + 1)
            error("Could not persist gateway configuration")
        }
        state.value = readState(previous.revision + 1)
    }

    private fun readToken(): String {
        val parts = preferences.getString("sealed_token", "").orEmpty().split('.')
        check(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        cipher.init(Cipher.DECRYPT_MODE, tokenKey(create = false), GCMParameterSpec(128, iv))
        val token = cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.US_ASCII)
        check(botIdFromToken(token) != null)
        return token
    }

    private fun tokenKey(create: Boolean): SecretKey {
        // The prototype's Keystore entry and envelope format remain readable in both versions.
        val alias = "S20SmsBotToken"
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
