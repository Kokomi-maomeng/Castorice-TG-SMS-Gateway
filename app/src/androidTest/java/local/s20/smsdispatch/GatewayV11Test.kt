package local.s20.smsdispatch

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class GatewayV11Test {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = 7_800_003L
    private val token = "$id:" + "Z".repeat(35)
    private val owner = 4_123_456_789L

    @Test
    fun detailedHeaderPreservesDateSubscriptionAndNumberedUnicodeParts() {
        val date = java.util.Calendar.getInstance().apply {
            clear()
            set(2026, 11, 13, 9, 7, 5)
        }
        val body = "x".repeat(1499) + "🍵" + "{SIM}\nline"
        val sms = IncomingSms("test", body, 42, 1, date.timeInMillis)
        val rendered = sms.render("Device " + DETAILED_SMS, "SIM 2")
        val header = "Device SMS Inbox\nFrom: test\nSent: 2026-12-13 09:07:05\nSIM: 42\nPart: "
        assertEquals(listOf(header + "1\n\n" + "x".repeat(1499) + "🍵", header + "2\n\n{SIM}\nline"), rendered)
        val name = "parts-${UUID.randomUUID()}.db"
        try {
            Inbox(context, name).use { queue ->
                assertTrue(queue.enqueue("receive", sms, rendered, System.currentTimeMillis()))
                val item = checkNotNull(queue.next("receive"))
                assertEquals(rendered, item.parts)
                assertTrue(queue.acknowledge(item))
            }
            Inbox(context, name).use { queue ->
                val item = checkNotNull(queue.next("receive"))
                assertEquals(1, item.index)
                assertEquals(rendered[1], item.parts[item.index])
                assertTrue(queue.acknowledge(item))
                assertNull(queue.next("receive"))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun protectedBroadcastAndRealPduParser() {
        val pdu = "00000B913100000000F0000842213121436500044F60597D"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val intent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            .putExtra("format", "3gpp").putExtra("pdus", arrayOf<Any>(pdu, pdu))
            .putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 42)
            .putExtra(SubscriptionManager.EXTRA_SLOT_INDEX, 1)
        val decoded = checkNotNull(readSms(context, intent))
        assertEquals("你好你好", decoded.body)
        assertEquals(1, decoded.slot)
        assertTrue(decoded.matches(42))
        assertTrue(decoded.matches(ANY_SIM))
        assertFalse(decoded.matches(1))
        assertFalse(decoded.copy(subscription = ANY_SIM).matches(42))
        val receiver = context.packageManager.getReceiverInfo(
            android.content.ComponentName(context, IncomingSmsReceiver::class.java), 0)
        assertEquals(android.Manifest.permission.BROADCAST_SMS, receiver.permission)
        assertTrue(receiver.exported)
    }

    @Test
    fun encryptedQueueSurvivesRestartAndDeduplicatesBySession() {
        val name = "isolated-inbox-${UUID.randomUUID()}.db"
        val sms = IncomingSms("sender-private", "body-private", 4, 1, 5000)
        val body = "body-private" + "A".repeat(3987) + "🍵end"
        try {
            Inbox(context, name).use { queue ->
                assertTrue(queue.enqueue("a", sms, telegramParts(body), 1000))
                assertFalse(queue.enqueue("a", sms, telegramParts(body), 1100))
                assertNull(queue.next("b"))
                assertEquals(1, queue.count("a"))
                val item = checkNotNull(queue.next("a"))
                assertEquals(2, item.parts.size)
                assertEquals(body, item.parts.joinToString(""))
                assertFalse(item.parts.first().last().isHighSurrogate())
                assertTrue(queue.acknowledge(item))
                assertFalse(queue.acknowledge(item))
            }
            val db = context.getDatabasePath(name).readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(db.contains(sms.sender))
            assertFalse(db.contains(sms.body))
            Inbox(context, name).use { queue ->
                val item = checkNotNull(queue.next("a"))
                assertEquals(1, item.index)
                assertTrue(queue.acknowledge(item))
                assertNull(queue.next("a"))
                assertFalse(queue.enqueue("a", sms, telegramParts(body), 1200))
                assertTrue(queue.enqueue("b", sms, telegramParts(body), 2000))
                assertEquals(1, queue.prune("b", 86_402_001L))
                assertEquals(0, queue.count("b"))
                assertTrue(queue.enqueue("b", sms, telegramParts(body), 3000))
                queue.prune("", 4000)
                assertNull(queue.next("b"))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun independentBindingCannotInheritPendingMessages() {
        val name = "profile-${UUID.randomUUID()}"
        val fixture = object : ContextWrapper(context) {
            override fun getSharedPreferences(key: String, mode: Int) = context.getSharedPreferences(name, mode)
        }
        try {
            val store = ProfileStore(fixture)
            assertFalse(store.current.receive.enabled)
            assertTrue(store.saveBinding(store.current, token, owner, id))
            assertTrue(store.arm(store.current, 2))
            val other = id + 1
            assertTrue(store.saveBinding(store.current, "$other:" + "A".repeat(35), owner + 1, other, "inbox", true))
            assertTrue(store.configureReceive(store.current, true, 3))
            val plan = store.current
            val session = plan.receive.session
            assertEquals(owner + 1, store.loadIncoming(session)?.owner)
            assertEquals(owner, store.load(plan)?.owner)
            assertEquals(3, plan.receive.sim)
            assertEquals(2, plan.subscriptionId)
            assertFalse(plan.canEditBinding(true))
            assertTrue(store.pause(plan))
            assertTrue(store.current.receive.enabled)
            assertTrue(store.configureReceive(store.current, false))
            assertTrue(store.forget(store.current, true))
            assertTrue(store.configureReceive(store.current, true))
            assertNull(store.loadIncoming(session))
            assertEquals(owner, store.loadIncoming(store.current.receive.session)?.owner)
            assertFalse(store.current.canEditBinding(false))
            assertTrue(store.holdAfterSystemStop(store.current))
            assertFalse(ProfileStore(fixture).current.receive.enabled)
        } finally {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun waitingTimeoutAndLateSignalNeverResend() {
        val name = "receipts-${UUID.randomUUID()}.db"
        try {
            Journal(context, name).use { journal ->
                val row = journal.record(owner, 101, 1000, AttemptState.PENDING)
                assertNull(journal.nextReceipt(owner, 999))
                val waiting = checkNotNull(journal.nextReceipt(owner, 1000))
                assertEquals(AttemptState.PENDING, waiting.state)
                assertTrue(journal.markReported(waiting))
                assertNull(journal.nextReceipt(owner, 1001))
                assertEquals(1, journal.expirePending(1000))
                val timeout = checkNotNull(journal.nextReceipt(owner))
                assertEquals(AttemptState.UNKNOWN, timeout.state)
                assertTrue(journal.result(row, AttemptState.NO_SERVICE))
                assertFalse(journal.markReported(timeout))
                assertEquals(AttemptState.NO_SERVICE, journal.nextReceipt(owner)?.state)
                assertEquals(-1L, journal.record(owner, 101, 2000, AttemptState.PENDING))
                assertFalse(journal.result(row, AttemptState.SUBMITTED))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun diagnosticsAndSignals() {
        assertEquals(AttemptState.SUBMITTED, AttemptState.fromAndroid(Activity.RESULT_OK))
        assertEquals(AttemptState.CANCELLED, AttemptState.fromAndroid(SmsManager.RESULT_CANCELLED))
        assertEquals(AttemptState.NO_SERVICE, AttemptState.fromAndroid(SmsManager.RESULT_ERROR_NO_SERVICE))
        assertEquals(AttemptState.REJECTED, AttemptState.fromAndroid(SmsManager.RESULT_NETWORK_REJECT))
        assertEquals(AttemptState.SIM_ERROR, AttemptState.fromAndroid(SmsManager.RESULT_RIL_SIM_ABSENT))
        assertEquals(AttemptState.RADIO_OFF, AttemptState.fromAndroid(SmsManager.RESULT_ERROR_RADIO_OFF))
        assertEquals(AttemptState.FAILED, AttemptState.fromAndroid(999))
        val online = ListenerStatus(GatewayMessage.ONLINE, 1000, running = true)
        assertFalse(online.stale(90_999))
        assertTrue(online.stale(91_000))
        assertFalse(online.copy(running = false).stale(91_000))
        assertFalse(usableSim(Int.MAX_VALUE))
        assertFalse(usableSim(ANY_SIM))
    }

    @Test
    fun templatesAndStrictOptionalCommand() {
        val sms = Template.INCOMING
        assertTrue(sms.valid(sms.initial))
        assertFalse(sms.valid("{正文}{正文}"))
        assertFalse(sms.valid("{正文}{wrong}"))
        assertFalse(Template.RECEIPT.valid("success"))
        assertEquals("{SIM} {时间}", sms.render("{发件人} {正文}", "{时间}", "{SIM}"))
        val text = "/sms 13" + "0".repeat(9) + " example"
        val command = JSONObject().put("message", message(text, 1000))
        assertTrue(parseCommand(command, owner, 500, 1100) is SmsCommand.InvalidFormat)
        assertTrue(parseCommand(command, owner, 500, 1100, true) is SmsCommand.Send)
        assertTrue(parseCommand(command, owner, 500, 2000, true, true) is SmsCommand.Expired)
        assertNull(parseCommand(command, owner + 1, 500, 1100, true))
        assertNull(parseCommand(command, owner, 1000, 1100, true))
        command.getJSONObject("message").put("forward_date", 900)
        assertNull(parseCommand(command, owner, 500, 1100, true))
    }

    @Test
    fun pairingAndOutboundPayloadStayPrivate() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            requests.add(JSONObject(buffer.readUtf8()))
            val now = System.currentTimeMillis() / 1000
            val result = when (request.url.pathSegments.last()) {
                "getUpdates" -> JSONArray().put(JSONObject().put("message", message("/bind 12345678", now)))
                    .put(JSONObject().put("message", message("/bind 22345678", now).put("forward_date", now)))
                "sendMessage" -> JSONObject().put("message_id", 1)
                else -> error("Unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("ok", true).put("result", result).toString().toResponseBody()).build()
        }.build()
        val bot = BotApi(token, http)
        assertEquals(owner, bot.findOwner("12345678"))
        assertNull(bot.findOwner("22345678"))
        assertFalse(requests.first().has("offset"))
        bot.forward(owner, "{正文} <b>example</b>")
        assertEquals(owner, requests.last().integer("chat_id"))
        assertFalse(requests.last().has("parse_mode"))
        assertTrue(requests.last().getJSONObject("link_preview_options").getBoolean("is_disabled"))
        bot.receipt(owner, 9, "example")
        assertEquals(9, requests.last().getJSONObject("reply_parameters").getInt("message_id"))
    }

    private fun message(text: String, time: Long) = JSONObject().put("text", text)
        .put("message_id", 42).put("date", time)
        .put("from", JSONObject().put("id", owner))
        .put("chat", JSONObject().put("id", owner).put("type", "private"))
}
