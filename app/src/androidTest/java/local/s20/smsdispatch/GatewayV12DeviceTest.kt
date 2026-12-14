package local.s20.smsdispatch

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Exercises Android Keystore and platform SQLite in the isolated debug app. No real messages. */
@RunWith(AndroidJUnit4::class)
class GatewayV12DeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.also {
        check(BuildConfig.DEBUG && it.packageName.endsWith(".debug"))
    }
    private val owner = 500_001L
    private val bot = 780_000L
    private val number = "13" + "0".repeat(9)
    private val now = System.currentTimeMillis()

    @Test
    fun encryptedRulesAndPauseSurviveRestartAndResetOnRebind() {
        val base = context
        val name = "rules-" + UUID.randomUUID()
        val prefs = base.getSharedPreferences(name, Context.MODE_PRIVATE)
        val fixture = object : ContextWrapper(base) {
            override fun getSharedPreferences(key: String, mode: Int) = prefs
        }
        val rules = TrafficRules(true, setOf(number), 10, 5, 10, 80)
        val endpoint = "https://example.invalid/pulse"
        try {
            val store = ProfileStore(fixture)
            assertFalse(store.current.receive.sensitive)
            assertTrue(store.saveBinding(store.current, "$bot:" + "Z".repeat(35), owner, bot))
            assertTrue(store.rules(store.current, false, rules))
            assertTrue(store.rules(store.current, true, rules.copy(numbers = setOf("EXAMPLE"))))
            assertTrue(store.heartbeat(store.current, endpoint))
            assertTrue(store.monitoring(store.current, true, true))
            assertTrue(store.arm(store.current, 42))
            assertTrue(store.configureReceive(store.current, true, 42))
            val session = store.current.receive.session
            assertTrue(store.pauseForwarding(store.current, true))
            assertTrue(store.sensitive(store.current, true))
            val reopened = ProfileStore(fixture)
            assertEquals(rules, reopened.current.sendRules)
            assertTrue(reopened.current.receive.rules.allows("Example"))
            assertEquals(endpoint, reopened.heartbeatUrl(reopened.current))
            assertFalse(prefs.all.values.any { number in it.toString() || endpoint in it.toString() })
            assertTrue(reopened.current.receive.paused)
            assertNull(reopened.loadIncoming(session))
            assertTrue(reopened.pauseForwarding(reopened.current, false))
            assertEquals(owner, reopened.loadIncoming(session)?.owner)
            assertTrue(reopened.configureReceive(reopened.current, false))
            assertTrue(reopened.pause())
            assertTrue(reopened.forget(reopened.current, false))
            assertFalse(reopened.current.receive.sensitive)
            assertFalse(reopened.current.heartbeat || reopened.current.remoteStatus || reopened.current.recoveryNotice)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun malformedInputAlwaysGetsPrivateTemplateThenConnectionStatus() {
        val app = context.gateway
        val plan = app.profiles.current.copy(
            binding = Binding(bot, owner, "example"), hasBinding = true, armedAt = now - 1_000,
            subscriptionId = 42, replyLanguage = ReplyLanguage.CHINESE, remoteStatus = false,
        )
        val help = Journal.Receipt(1L, 13L, AttemptState.FORMAT_ERROR, now)
        val previous = app.status.value
        try {
            app.updateStatus(GatewayMessage.ONLINE, running = true, success = true)
            val reply = checkNotNull(app.replyText(plan, help, System.currentTimeMillis()))
            assertTrue(reply.contains("【/正文】\n\n网关已连接 Telegram\n收信"))
            assertFalse(reply.contains("/status") || reply.contains(owner.toString()) || reply.contains("example"))
            assertNull(app.replyText(plan, help.copy(state = AttemptState.STATUS), now))
        } finally {
            app.updateStatus(previous.message, running = previous.running)
        }
    }

    @Test
    fun attachedAllowanceSurvivesReopenAndNoNonCommandEntersTelephony() {
        val tag = UUID.randomUUID()
        val db = "attempts-$tag.db"
        val usage = "usage-$tag.db"
        val rules = TrafficRules(true, setOf(number), daily = 1)
        val transport = object : SmsTransport {
            var calls = 0
            override fun isSinglePart(body: String) = true
            override fun submit(command: SmsCommand.Send, attemptId: Long) { calls++ }
        }
        fun open() = Journal(context, db, context.getDatabasePath(usage).absolutePath)
        fun parse(id: Long, text: String): SmsCommand {
            val message = JSONObject().put("message_id", id).put("text", text).put("date", now / 1000)
                .put("from", JSONObject().put("id", owner))
                .put("chat", JSONObject().put("id", owner).put("type", "private"))
            return checkNotNull(parseCommand(JSONObject().put("message", message), owner, 1, now / 1000,
                quick = true, status = true))
        }
        fun send(journal: Journal, id: Long, text: String) =
            dispatch(journal, transport, owner, parse(id, text), now, rules = rules, sim = 42)
        try {
            open().use { journal ->
                assertEquals(AttemptState.FORMAT_ERROR, send(journal, 1, "hello"))
                assertEquals(AttemptState.STATUS, send(journal, 2, "/status"))
                assertEquals(AttemptState.NOT_LISTED, send(journal, 3, "/sms ${number.dropLast(1)}1 example"))
                assertEquals(0, transport.calls)
                assertEquals(AttemptState.PENDING, send(journal, 4, "/sms $number example"))
            }
            open().use { journal ->
                assertNull(send(journal, 4, "/sms $number example"))
                assertEquals(AttemptState.DAILY, send(journal, 5, "/sms $number example"))
                assertEquals(Usage(1, 1), journal.usage(now, 42))
                assertEquals(1, transport.calls)
            }
        } finally {
            context.deleteDatabase(db)
            context.deleteDatabase(usage)
        }
    }

    @Test
    fun interruptedForwardRequiresExplicitActionAndHonoursPrivacyChanges() {
        val name = "queue-" + UUID.randomUUID() + ".db"
        val plan = ReceivePlan(Binding(bot, owner, "example"), false, "fixture", ANY_SIM,
            Template.INCOMING.initial, sensitive = true)
        val sms = IncomingSms("EXAMPLE", "synthetic notice", 42, 0, now)
        try {
            Inbox(context, name).use { queue ->
                assertEquals(Admission.ACCEPTED, queue.store(plan.session, sms, listOf("part1", "part2"),
                    now, TrafficRules(), true))
                assertNull(queue.claim(plan.copy(paused = true), now))
                assertTrue(queue.acknowledge(checkNotNull(queue.claim(plan, now))))
                assertEquals(1, queue.claim(plan, now)?.index)
            }
            Inbox(context, name).use { queue ->
                queue.recoverInterrupted()
                val entry = queue.entries(plan.session).single()
                assertEquals(QueueIssue.UNKNOWN, entry.issue)
                assertNull(queue.claim(plan, now))
                assertTrue(queue.act(plan.session, entry, false))
                assertNull(queue.claim(plan.copy(sensitive = false), now))
                val held = queue.entries(plan.session).single()
                assertEquals(QueueIssue.PROTECTED, held.issue)
                assertEquals(1, held.part)
                assertTrue(queue.act(plan.session, held, true))
                assertEquals(0, queue.count(plan.session))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
