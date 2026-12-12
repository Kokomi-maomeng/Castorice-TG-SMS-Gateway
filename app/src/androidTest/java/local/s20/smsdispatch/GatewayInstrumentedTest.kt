package local.s20.smsdispatch

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class GatewayInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun rulesAndSimulatedTelephony() {
        assertEquals(40, LocalVerification.run(context))
    }

    @Test
    fun prototypeProfileSurvivesReadPauseAndRebind() {
        val base = context
        check(base.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val preferencesName = "profile-test-" + UUID.randomUUID()
        val fixture = object : android.content.ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences(preferencesName, mode)
        }
        val prefs = base.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val originalToken = token(LEGACY_BOT)
        try {
            assertTrue(prefs.edit().putString("sealed_token", legacyEnvelope(originalToken))
                .putLong("owner", OWNER).putLong("armed_at", 12_345L).putInt("sim", 2).commit())
            val store = ProfileStore(fixture)
            val original = store.current
            assertEquals(ListenMode.SEND, original.mode)
            assertEquals(12_345L, original.armedAt)
            assertEquals(2, original.subscriptionId)
            assertEquals(originalToken, store.load(original)?.token)
            assertEquals(OWNER, store.load(original)?.owner)
            assertEquals(0L, store.load(original)?.journalScope)

            assertTrue(store.startCheck(original))
            assertEquals(ListenMode.CHECK, ProfileStore(fixture).current.mode)
            assertEquals(original.armedAt, prefs.getLong("armed_at", 0))
            assertFalse(store.arm(original, 2))
            assertTrue(store.holdAfterSystemStop(store.current))
            assertEquals(ListenMode.PAUSED, ProfileStore(fixture).current.mode)
            assertEquals(original.armedAt, prefs.getLong("armed_at", 0))
            assertEquals(GatewayMessage.SYSTEM_STOP, store.current.pauseReason)

            val other = 7_800_001L
            assertTrue(store.saveBinding(store.current, token(other), OWNER, other))
            assertEquals(other, store.load(store.current)?.journalScope)
            assertEquals(ListenMode.PAUSED, ProfileStore(fixture).current.mode)
            assertEquals(0L, store.current.armedAt)
            assertEquals(false, store.current.checkOnly)
            try {
                store.arm(store.current, Int.MAX_VALUE)
                fail("Android's dynamic default SIM sentinel was accepted")
            } catch (_: IllegalStateException) {
                assertEquals(ListenMode.PAUSED, store.current.mode)
            }
            assertTrue(store.saveBinding(store.current, originalToken, OWNER, LEGACY_BOT))
            assertEquals(0L, store.load(store.current)?.journalScope)
            assertTrue(store.arm(store.current, 2))
            assertTrue(store.pause())
            assertEquals(ListenMode.PAUSED, ProfileStore(fixture).current.mode)
        } finally {
            base.deleteSharedPreferences(preferencesName)
        }
    }

    @Test
    fun lateAndroidResultReopensReceiptWithoutResendingOrOverwritingACallback() = runBlocking {
        val base = context
        check(base.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val scope = 7_800_002L
        val database = Journal.database(scope)
        check(!base.getDatabasePath(database).exists())
        try {
            Journal(base, database).use { journal ->
                val id = journal.record(OWNER, 42, 100, AttemptState.PENDING)
                assertTrue(id > 0)
                journal.expirePending(100)
                val unknown = checkNotNull(journal.nextReceipt(OWNER))
                assertEquals(AttemptState.UNKNOWN, unknown.state)
                assertTrue(journal.markReported(unknown))
                assertNull(journal.nextReceipt(OWNER))

                SmsResultReceiver.callback(base, scope, id).send(Activity.RESULT_OK)
                val completed = withTimeout(5_000) {
                    var result = journal.nextReceipt(OWNER)
                    while (result == null) {
                        delay(25)
                        result = journal.nextReceipt(OWNER)
                    }
                    result
                }
                assertEquals(AttemptState.SUBMITTED, completed.state)
                assertFalse(journal.markReported(unknown))
                assertEquals(-1L, journal.record(OWNER, 42, 110, AttemptState.PENDING))
                assertFalse(journal.result(id, AttemptState.FAILED))
                assertTrue(journal.markReported(completed))
                assertNull(journal.nextReceipt(OWNER))
            }
        } finally {
            base.deleteDatabase(database)
        }
    }

    @Test
    fun opensPrototypeJournalWithoutMigratingOrResending() {
        val name = "prototype-test-" + UUID.randomUUID() + ".db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("CREATE TABLE attempts (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, " +
                    "message_id INTEGER NOT NULL, created INTEGER NOT NULL, state INTEGER NOT NULL, " +
                    "reported INTEGER NOT NULL DEFAULT 0, UNIQUE(owner, message_id))")
                old.execSQL("INSERT INTO attempts (owner, message_id, created, state) VALUES (?, 7, 100, 0)",
                    arrayOf(OWNER))
                old.version = 1
            }
            Journal(context, name).use { journal ->
                assertEquals(-1L, journal.record(OWNER, 7, 110, AttemptState.PENDING))
                journal.expirePending(101)
                assertEquals(AttemptState.UNKNOWN, journal.nextReceipt(OWNER)?.state)
                assertNull(journal.nextReceipt(OWNER + 1))
            }
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY)
                .use { old ->
                    assertEquals(1, old.version)
                    old.rawQuery("SELECT state, reported FROM attempts WHERE message_id=7", null).use { row ->
                        assertTrue(row.moveToFirst())
                        assertEquals(3, row.getInt(0))
                        assertEquals(0, row.getInt(1))
                        assertFalse(row.moveToNext())
                    }
                }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun bindingVerifiesArbitraryBotAndExactPrivateChatAndCheckLeavesQueueAlone() = runBlocking {
        val methods = mutableListOf<String>()
        val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("api.telegram.org", request.url.host)
            val method = request.url.pathSegments.last()
            methods.add(method)
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            val args = JSONObject(buffer.readUtf8())
            val result = when (method) {
                "getMe" -> JSONObject().put("id", LEGACY_BOT).put("is_bot", true)
                "getWebhookInfo" -> JSONObject().put("url", "")
                "getChat" -> {
                    assertEquals(OWNER, args.integer("chat_id"))
                    JSONObject().put("type", "private").put("id", OWNER)
                }
                "getUpdates" -> {
                    assertEquals(20, args.getInt("timeout"))
                    assertFalse(args.has("offset"))
                    assertFalse(args.has("allowed_updates"))
                    org.json.JSONArray().put(JSONObject().put("update_id", 100))
                }
                else -> error("Unexpected Bot API method")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("ok", true).put("result", result).toString().toResponseBody()).build()
        }.build()
        val api = BotApi(token(LEGACY_BOT), fakeHttp)
        assertEquals(LEGACY_BOT, api.verifyBinding(OWNER))
        assertTrue(api.checkPoll())
        assertEquals(listOf("getMe", "getWebhookInfo", "getChat", "getUpdates"), methods)
    }

    @Test
    fun invalidChatAndConfiguredWebhookDoNotBind() = runBlocking {
        fun api(webhook: Boolean): BotApi {
            val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val result = when (request.url.pathSegments.last()) {
                    "getMe" -> JSONObject().put("id", LEGACY_BOT).put("is_bot", true)
                    "getWebhookInfo" -> JSONObject().put("url", if (webhook) "https://example.invalid" else "")
                    "getChat" -> {
                        assertFalse(webhook)
                        JSONObject().put("type", "group").put("id", OWNER)
                    }
                    else -> error("Unexpected Bot API method")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(JSONObject().put("ok", true).put("result", result).toString().toResponseBody()).build()
            }.build()
            return BotApi(token(LEGACY_BOT), fakeHttp)
        }
        try {
            api(webhook = true).verifyBinding(OWNER)
            fail("Binding with a webhook was accepted")
        } catch (error: BotError) {
            assertEquals(409, error.status)
        }
        try {
            api(webhook = false).verifyBinding(OWNER)
            fail("Group chat binding was accepted")
        } catch (error: BotError) {
            assertTrue(error.invalidChat)
        }
    }

    private fun legacyEnvelope(value: String): String {
        val alias = "S20SmsBotToken"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + "." +
            Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.US_ASCII)), Base64.NO_WRAP)
    }

    private fun token(id: Long) = "$id:" + "T".repeat(34)

    private companion object {
        const val OWNER = 5_000_000_001L
        const val LEGACY_BOT = 7_800_000L
    }
}
