package local.s20.smsdispatch

import android.content.ContentValues
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.work.testing.WorkManagerTestInitHelper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28, 36])
class GatewayV12Test {
    private val app get() = RuntimeEnvironment.getApplication().gateway
    private val name = "fixture-" + UUID.randomUUID() + ".db"
    private val owner = 30001L
    private val now = 1_800_000_000_000L
    private val binding = Binding(543210L, owner, "example_bot")
    private val plan = ReceivePlan(binding, false, "a", ANY_SIM, Template.INCOMING.initial)
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val sms = IncomingSms("SAMPLE", "ordinary message", 42, 1, now)
    private fun inbox() = Inbox(app, name) { key }

    @Test
    fun installedBuildUsesOnlyItsSelectedMigrationPolicy() {
        app.getSharedPreferences("sender_profile", Context.MODE_PRIVATE).edit().clear()
            .putLong("bot_id", binding.id).putLong("owner", owner).putString("sealed_token", "fixture")
            .putString("in_session", "active").commit()
        if (BuildConfig.APPLICATION_ID.startsWith("app.castorice.")) assertFalse(BuildConfig.RETAIN_ACTIVE_FORWARDING)
        assertEquals(BuildConfig.RETAIN_ACTIVE_FORWARDING, ProfileStore(app).current.receive.sensitive)
    }

    @Test
    fun rotationKeepsThePendingRequestUntilTheActivityResultIsConsumed() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        app.getSharedPreferences("sender_profile", Context.MODE_PRIVATE).edit().clear()
            .putLong("bot_id", binding.id).putLong("owner", owner).putString("sealed_token", "fixture").commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun model() = ViewModelProvider(controller.get())[GatewayViewModel::class.java]
            assertTrue(model().beginPermission(false, 42))
            controller.recreate()
            assertFalse(model().beginPermission(true, ANY_SIM))
            model().finishPermission(false, false)
            assertEquals(R.string.permission_denied, model().operation.value.feedback?.message)
            assertTrue(model().beginPermission(true, ANY_SIM))
            assertEquals(ListenMode.PAUSED, model().profile.value.mode)
        } finally {
            controller.pause().stop().destroy()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun concurrentUniqueAndDuplicateCommandsCannotExceedTheBudget() {
        Journal.forSending(app, 44).use { journal ->
            val pool = Executors.newFixedThreadPool(4)
            try {
                journal.writableDatabase
                val reservations = (1..40).map { id ->
                    pool.submit<Journal.Recorded> {
                        journal.reserve(owner, (id % 20 + 1).toLong(), now, AttemptState.PENDING,
                            TrafficRules(daily = 8), 42)
                    }
                }.map { it.get() }
                assertEquals(20, reservations.count { it.id > 0 })
                assertEquals(8, reservations.count { it.id > 0 && it.state == AttemptState.PENDING })
                assertEquals(Usage(8, 8), journal.usage(now, 42))
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun fullBacklogAllowsSingleRemovalAndRetainsTheDailyCount() {
        inbox().use { q ->
            for (i in 1..200) assertTrue(q.enqueue("a", sms.copy(time = now + i), listOf("example $i"), now))
            assertEquals(Admission.FULL, q.store("a", sms, listOf("example"), now, TrafficRules(), false))
            val selected = q.entries("a")[99]
            assertTrue(q.act("a", selected, false))
            assertEquals(selected.id, q.claim(plan, now)?.id)
            q.recoverInterrupted()
            assertTrue(q.act("a", q.entries("a").first(), true))
            assertTrue(q.enqueue("a", sms, listOf("last"), now))
            assertEquals(200, q.count("a"))
            assertEquals(201, q.usage(now, 42).count)
            assertEquals(0, q.prune("b", now))
            assertTrue(q.entries("a").isEmpty())
        }
    }

    @Test
    fun corruptFirstEnvelopeCannotBlockFollowingMessages() {
        inbox().use { q ->
            assertTrue(q.enqueue("a", sms, listOf("first"), now))
            assertTrue(q.enqueue("a", sms.copy(time = now + 1), listOf("next"), now))
            q.writableDatabase.execSQL("UPDATE messages SET payload=X'00' WHERE id=1")
            assertEquals("next", q.claim(plan, now)?.parts?.single())
            assertEquals(QueueIssue.STORAGE, q.entries("a").first().issue)
        }
    }

    @Test
    fun defaultsAndUpgradeAreOneTimeAndPausedSessionSurvivesRelaunch() {
        val prefs = app.getSharedPreferences("sender_profile", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertFalse(ProfileStore(app, true).current.receive.sensitive)
        prefs.edit().clear().putLong("bot_id", binding.id).putLong("owner", owner)
            .putString("sealed_token", "fixture").putString("in_session", "a").commit()
        assertFalse(ProfileStore(app, false).current.receive.sensitive)
        prefs.edit().remove("in_sensitive").commit()
        val store = ProfileStore(app, true)
        assertTrue(store.current.receive.sensitive)
        assertTrue(store.sensitive(store.current, false))
        assertTrue(store.pauseForwarding(store.current, true))
        val restored = ProfileStore(app, true)
        assertFalse(restored.current.receive.sensitive)
        assertTrue(restored.current.receive.paused && restored.current.receive.enabled)
        assertFalse(restored.current.canEditBinding(false))
        assertTrue(restored.configureReceive(restored.current, false))
        assertFalse(restored.current.receive.paused)
        assertFalse(restored.current.receive.enabled)
        assertTrue(restored.sensitive(restored.current, true))
        assertTrue(restored.forget(restored.current, false))
        assertFalse(restored.current.receive.sensitive)
    }

    @Test
    fun restoredPermissionIsSingleUseAndChecksDirectionAndProfileRevision() {
        val state = ProfileStore(app).current.copy(hasBinding = true, binding = binding,
            receive = plan.copy(session = ""), generation = 24)
        val saved = SavedStateHandle()
        val request = PendingPermission(saved)
        assertTrue(request.begin(true, ANY_SIM, state))
        assertFalse(request.begin(false, 42, state))
        val reloaded = SavedStateHandle(saved.keys().associateWith { saved.get<LongArray>(it) })
        val restored = PendingPermission(reloaded)
        assertEquals(ANY_SIM, restored.take(true, state))
        assertNull(restored.take(true, state))
        assertTrue(restored.begin(false, 42, state))
        assertNull(restored.take(false, state.copy(generation = 25)))
        assertTrue(restored.begin(false, 42, state))
        assertNull(restored.take(true, state))
        assertTrue(restored.begin(false, 42, state))
        assertEquals(42, restored.take(false, state))
        assertFalse(restored.begin(true, ANY_SIM, state.copy(receive = plan)))
    }

    @Test
    fun unknownPrivateInputYieldsOnlyApplicableHintsAndStatusIsOptIn() {
        fun parse(text: String?, status: Boolean = true, edit: JSONObject.() -> Unit = {}): SmsCommand? {
            val message = JSONObject().put("text", text).put("date", 990).put("message_id", 18)
                .put("chat", JSONObject().put("id", owner).put("type", "private"))
                .put("from", JSONObject().put("id", owner)).apply(edit)
            return parseCommand(JSONObject().put("message", message), owner, 200, 1000,
                reportExpired = true, status = status)
        }
        assertTrue(parse("hello") is SmsCommand.InvalidFormat)
        assertTrue(parse("【号码】broken") is SmsCommand.InvalidFormat)
        assertTrue(parse("/sms example test") is SmsCommand.InvalidFormat)
        assertTrue(parse(null) { put("sticker", JSONObject()) } is SmsCommand.InvalidFormat)
        assertTrue(parse("/status") is SmsCommand.Status)
        assertTrue(parse("/status", false) is SmsCommand.InvalidFormat)
        assertNull(parse(null))
        assertNull(parse("hello") { put("date", 300) })
        assertNull(parse("hello") { put("date", 200) })
        assertNull(parse("hello") { put("edit_date", 1000) })
        assertNull(parse("hello") { put("business_connection_id", "example") })
        assertNull(parse("hello") { put("via_bot", JSONObject()) })
        assertNull(parse("hello") { put("forward_origin", JSONObject()) })
        assertNull(parse("hello") { getJSONObject("from").put("is_bot", true) })
        assertNull(parse("/status") { getJSONObject("chat").put("type", "group") })
        assertNull(parse("/status") { getJSONObject("from").put("id", owner + 1) })
        val en = ReplyLanguage.ENGLISH.context(app)
        val zh = ReplyLanguage.CHINESE.context(app)
        for (state in AttemptState.entries) assertNotEquals(en.getString(state.label), zh.getString(state.label))
        assertTrue(zh.commandHelp(true, true).contains("/sms"))
        assertTrue(zh.commandHelp(true, true).contains("/status"))
        assertFalse(en.commandHelp(false, false).contains("/sms"))
        assertFalse(en.commandHelp(false, false).contains("/status"))
        assertTrue(en.commandHelp(false, false).contains("【正文】\n"))
    }

    @Test
    fun templateAlwaysPrecedesMinimalLiveStatusWithoutEnablingRemoteQueries() {
        val profile = ProfileStore(app).current.copy(binding = binding, hasBinding = true, armedAt = now - 1_000,
            subscriptionId = 42, receive = plan, replyLanguage = ReplyLanguage.CHINESE)
        val device = DeviceState(true, true, true, false, true, true, 42, null)
        val online = ListenerStatus(GatewayMessage.ONLINE, now, running = true)
        val zh = ReplyLanguage.CHINESE.context(app)
        val en = ReplyLanguage.ENGLISH.context(app)
        assertFalse(profile.remoteStatus)
        val text = zh.helpWithStatus(profile, online, device, now)
        assertTrue(text.startsWith(zh.commandHelp(false, false) + "\n\n"))
        assertTrue(text.endsWith("网关已连接 Telegram\n收信 已开启 · 发信 已开启"))
        assertFalse(text.contains("/status") || text.contains("/sms") || text.contains(owner.toString()))
        assertFalse(text.contains(binding.username) || text.contains("SIM") || text.contains("待转发"))
        val other = en.helpWithStatus(profile.copy(quickCommand = true), online, device, now)
        assertTrue(other.indexOf("/sms") in 1 until other.indexOf("Gateway connected to Telegram"))
        assertFalse(other.contains("/status"))
        val receipt = Journal.Receipt(1, 22, AttemptState.FORMAT_ERROR, now)
        assertTrue(checkNotNull(app.replyText(profile, receipt, now)).contains("【/正文】\n\n"))
        assertNull(app.replyText(profile.copy(armedAt = now + 1), receipt, now))
        assertNull(app.replyText(profile, receipt, now + 600_001))
        assertNull(app.replyText(profile.copy(armedAt = 0), receipt, now))
        assertNotNull(app.replyText(profile, receipt.copy(state = AttemptState.SUBMITTED), now + 600_001))
    }

    @Test
    fun helpDoesNotReportSuccessForStaleOrInterruptedPolling() {
        val status = ListenerStatus(GatewayMessage.ONLINE, now, running = true)
        assertEquals(R.string.gateway_online, status.connectionLabel(1, now + 89_999))
        assertEquals(R.string.poll_stale, status.connectionLabel(1, now + 90_000))
        assertEquals(R.string.status_connecting, status.connectionLabel(now + 1, now + 10))
        assertEquals(R.string.status_connecting, status.copy(running = false).connectionLabel(1, now))
        assertEquals(R.string.status_timeout,
            status.copy(message = GatewayMessage.REQUEST_TIMEOUT).connectionLabel(1, now))
    }

    @Test
    fun statusAndGapSummaryMaskPrivateDataAndStopWhenDisabled() {
        val profile = ProfileStore(app).current.copy(binding = binding, hasBinding = true, armedAt = now - 600_000,
            remoteStatus = true, recoveryNotice = true, receive = plan, replyLanguage = ReplyLanguage.ENGLISH)
        val query = Journal.Receipt(1, 42, AttemptState.STATUS, now)
        val message = checkNotNull(app.replyText(profile, query, now))
        assertTrue(message.contains("Gateway status"))
        assertFalse(message.contains(binding.username) || message.contains(owner.toString()))
        assertNull(app.replyText(profile.copy(remoteStatus = false), query, now))
        assertNull(app.replyText(profile, query, now + 600_001))
        val notice = query.copy(messageId = -(now - 300_000), state = AttemptState.RECOVERED)
        assertTrue(checkNotNull(app.replyText(profile, notice, now)).contains("5 min"))
        assertNull(app.replyText(profile.copy(recoveryNotice = false), notice, now))
        assertNull(app.replyText(profile.copy(armedAt = now + 1), notice, now))
    }

    @Test
    fun outgoingCountsOnlyNewPermittedSubmissionsAcrossBotsAndDays() {
        val number = "13" + "0".repeat(9)
        var calls = 0
        val transport = object : SmsTransport {
            override fun isSinglePart(body: String) = true
            override fun submit(command: SmsCommand.Send, attemptId: Long) { calls++ }
        }
        val rules = TrafficRules(true, setOf(number), daily = 2, perSim = 1)
        Journal.forSending(app, 91).use { journal ->
            fun send(id: Long, target: String = "+86$number") =
                dispatch(journal, transport, owner, SmsCommand.Send(id, target, "example"), now,
                    rules = rules, sim = 7)
            assertEquals(AttemptState.NOT_LISTED, send(1, "other"))
            assertEquals(AttemptState.FORMAT_ERROR, dispatch(journal, transport, owner, SmsCommand.InvalidFormat(2), now))
            assertEquals(AttemptState.STATUS, dispatch(journal, transport, owner, SmsCommand.Status(3), now))
            assertEquals(Usage(0, 0), journal.usage(now, 7))
            assertEquals(AttemptState.PENDING, send(4))
            assertNull(send(4))
            assertEquals(AttemptState.SIM_LIMIT, send(5))
            assertEquals(Usage(1, 1), journal.usage(now, 7))
        }
        Journal.forSending(app, 92).use { journal ->
            fun send(id: Long, time: Long, limits: TrafficRules = rules) =
                dispatch(journal, transport, owner, SmsCommand.Send(id, number, "example"), time,
                    rules = limits, sim = 8)
            assertEquals(Usage(1, 0), journal.usage(now, 8))
            assertEquals(AttemptState.BUDGET, send(1, now, rules.copy(priceFen = 12, budgetFen = 20)))
            assertEquals(AttemptState.PENDING, send(2, now))
            assertEquals(AttemptState.DAILY, send(3, now))
            assertEquals(AttemptState.PENDING, send(4, now + 86_400_000))
            assertEquals(3, calls)
        }
    }

    @Test
    fun cleanupKeepsUnreportedUnknownAndLateCallbacks() {
        Journal(app, name).use { j ->
            val old = now - 31L * 86_400_000
            j.record(owner, 1, old, AttemptState.NO_SERVICE)
            j.markReported(checkNotNull(j.nextReceipt(owner)))
            val late = j.record(owner, 2, old, AttemptState.UNKNOWN)
            j.markReported(checkNotNull(j.nextReceipt(owner)))
            j.record(owner, 3, old, AttemptState.PENDING)
            j.record(owner, 4, old, AttemptState.REJECTED)
            j.record(owner, 5, now, AttemptState.SUBMITTED)
            assertEquals(1, j.prune(now))
            assertTrue(j.result(late, AttemptState.SUBMITTED))
            assertEquals(2L, j.nextReceipt(owner)?.messageId)
            assertEquals(-1L, j.record(owner, 3, now, AttemptState.PENDING))
            assertEquals(-1L, j.record(owner, 4, now, AttemptState.PENDING))
            assertEquals(-1L, j.record(owner, 5, now, AttemptState.PENDING))
            j.readableDatabase.rawQuery("SELECT count(*) FROM details", null).use {
                it.moveToFirst()
                assertEquals(1, it.getInt(0))
            }
        }
    }

    @Test
    fun queueSupportsPauseManualRetryRemovalAndInterruptedClaims() {
        inbox().use { q ->
            assertTrue(q.enqueue("a", sms, listOf("first", "second"), now))
            assertTrue(q.enqueue("a", sms.copy(time = now + 1), listOf("later"), now))
            assertNull(q.claim(plan.copy(paused = true), now))
            assertEquals(2, q.count("a"))
            val first = checkNotNull(q.claim(plan, now))
            assertFalse(q.act("a", q.entries("a").first(), true))
            assertTrue(q.acknowledge(first))
            assertEquals(1, q.claim(plan, now)?.index)
        }
        inbox().use { q ->
            q.recoverInterrupted()
            val entry = q.entries("a").first()
            assertEquals(QueueIssue.UNKNOWN, entry.issue)
            assertEquals(1, entry.part)
            assertEquals(2, entry.total)
            assertEquals("later", q.claim(plan, now)?.parts?.single())
            assertFalse(q.act("b", entry, false))
            assertTrue(q.act("a", entry, false))
            val retry = checkNotNull(q.claim(plan, now))
            assertEquals("second", retry.parts[retry.index])
            assertTrue(q.acknowledge(retry))
            assertFalse(q.act("a", entry, true))
            q.recoverInterrupted()
            assertTrue(q.act("a", q.entries("a").single(), true))
            assertEquals(0, q.count("a"))
            assertFalse(q.enqueue("a", sms, listOf("first"), now))
            assertEquals(Usage(2, 2), q.usage(now, sms.subscription))
        }
    }

    @Test
    fun inboundLimitsAndTightenedPrivacyApplyToQueuedItems() {
        inbox().use { q ->
            val rules = TrafficRules(daily = 2)
            assertEquals(Admission.ACCEPTED, q.store("a", sms, listOf("example"), now, rules, true))
            assertEquals(Admission.DUPLICATE, q.store("a", sms, listOf("example"), now, rules, true))
            assertNull(q.claim(plan, now))
            assertEquals(QueueIssue.PROTECTED, q.entries("a").single().issue)
            assertTrue(q.act("a", q.entries("a").single(), false))
            val other = plan.copy(sensitive = true, rules = TrafficRules(true, setOf("OTHER")))
            assertNull(q.claim(other, now))
            assertEquals(Admission.ACCEPTED, q.store("a", sms.copy(time = now + 1), listOf("other"), now, rules, false))
            assertEquals("other", q.claim(plan, now)?.parts?.single())
            assertEquals(Admission.LIMIT, q.store("b", sms, listOf("again"), now, rules, false))
            assertEquals(2, q.prune("a", now + Inbox.RETENTION))
            assertTrue(q.entries("a").isEmpty())
        }
    }

    @Test
    fun v11EncryptedQueueMigrationPreservesSessionPartAndDeduplication() {
        val hash = sms.fingerprint("a")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD("a".toByteArray() + hash)
        val payload = cipher.iv + cipher.doFinal("first\u0000next".toByteArray())
        app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, " +
                "fingerprint BLOB UNIQUE NOT NULL, created INTEGER NOT NULL, payload BLOB, part INTEGER NOT NULL DEFAULT 0)")
            db.insertOrThrow("messages", null, ContentValues().apply {
                put("session", "a"); put("created", now); put("fingerprint", hash)
                put("payload", payload); put("part", 1)
            })
            db.version = 1
        }
        inbox().use { q ->
            assertEquals(1, q.entries("a").single().part)
            assertNull(q.next("b"))
            val item = checkNotNull(q.claim(plan, now))
            assertEquals("next", item.parts[item.index])
            assertTrue(q.acknowledge(item))
            assertFalse(q.enqueue("a", sms, listOf("first"), now))
            assertTrue(q.entries("a").isEmpty())
        }
    }
}
