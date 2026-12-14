package local.s20.smsdispatch

import android.content.Context
import android.telephony.SmsMessage
import android.util.Log
import org.json.JSONObject
import java.util.UUID

internal object LocalVerification {
    private const val OWNER = 5_000_000_001L
    private const val NOW = 1_800_000_000L
    private const val ARMED = NOW - 60

    fun run(context: Context): Int {
        var checks = 0
        fun verify(condition: Boolean) {
            check(condition) { "Local check " + (checks + 1) + " failed" }
            checks++
        }
        val number = "13" + "0".repeat(9)
        val body = "示例\n第二行"
        val sample = "【号码】+86$number【/号码】\n【正文】\n$body\n【/正文】"

        fun parse(
            text: String = sample,
            from: Any = OWNER,
            chat: Long = OWNER,
            type: String = "private",
            date: Long = NOW,
            armed: Long = ARMED,
            updateType: String = "message",
            extra: JSONObject.() -> Unit = {},
        ): SmsCommand? {
            val message = JSONObject().put("message_id", 12).put("date", date).put("text", text)
                .put("from", JSONObject().put("id", from)).put("chat", JSONObject().put("id", chat).put("type", type))
                .apply(extra)
            return parseCommand(JSONObject().put(updateType, message), OWNER, armed, NOW)
        }

        val command = parse() as SmsCommand.Send
        verify(command.recipient == "+86$number" && command.body == body)
        verify((parse(text = sample.replace("+86", "")) as SmsCommand.Send).recipient == command.recipient)
        verify((parse(text = sample.replace("\n", "\r\n")) as SmsCommand.Send).body == body)
        verify(parse(from = OWNER + 1) == null)
        verify(parse(from = OWNER.toString()) == null)
        verify(parse(chat = OWNER + 1) == null)
        verify(parse(type = "group") == null)
        verify(parse(updateType = "edited_message") == null)
        verify(parse(extra = { put("forward_origin", JSONObject()) }) == null)
        verify(parse(extra = { put("forward_date", NOW) }) == null)
        verify(parse(extra = { put("via_bot", JSONObject()) }) == null)
        verify(parse(extra = { put("is_automatic_forward", true) }) == null)
        verify(parse(extra = { getJSONObject("from").put("is_bot", true) }) == null)
        verify(parse(date = ARMED) == null)
        verify(parse(date = NOW - 601, armed = NOW - 700) == null)
        verify(parse(date = NOW - 600, armed = NOW - 700) is SmsCommand.Send)
        verify(parse(date = NOW + 31) == null)
        verify(parse(text = "普通聊天") is SmsCommand.InvalidFormat)
        verify(parse(text = "$sample\n其他文字") is SmsCommand.InvalidFormat)
        verify(parse(text = sample.replace("+86$number", "10086")) is SmsCommand.InvalidFormat)
        verify(parse(text = sample.replace("+86$number", "+1$number")) is SmsCommand.InvalidFormat)
        verify(parse(text = sample.replace("+86$number", "$number,$number")) is SmsCommand.InvalidFormat)
        verify(parse(text = sample.replace(body, " \u3000")) is SmsCommand.InvalidFormat)
        verify(parse(text = sample.replace(body, "【正文】")) is SmsCommand.InvalidFormat)

        val incoming = IncomingSms("example", "hello", 7, 1, NOW)
        verify(incoming.matches(ANY_SIM))
        verify(incoming.matches(7) && !incoming.matches(1))
        verify(!incoming.copy(subscription = ANY_SIM).matches(7))
        verify(Template.entries.all { it.valid(it.initial) })
        verify(!Template.INCOMING.valid("{正文}{正文}"))
        verify(!Template.RECEIPT.valid("OK"))
        verify(Template.OUTGOING.render("SMS {正文}", "{时间}") == "SMS {时间}")
        val unicode = "x".repeat(3999) + "🍵"
        verify(telegramParts(unicode).let { it.size == 2 && it.joinToString("") == unicode && it.last() == "🍵" })
        verify(ListenerStatus(GatewayMessage.ONLINE, NOW, running = true).stale(NOW + 90_000))
        verify(AttemptState.fromAndroid(android.telephony.SmsManager.RESULT_ERROR_NO_SERVICE) == AttemptState.NO_SERVICE)

        fun single(text: String) = SmsMessage.calculateLength(text, false).first() == 1
        val longText = "示".repeat(200)
        verify(single(command.body))
        verify(!single(longText))
        val simulated = object : SmsTransport {
            var calls = 0
            var attempt = 0L
            var throwAtSubmit = false
            override fun isSinglePart(body: String): Boolean = single(body)

            override fun submit(command: SmsCommand.Send, attemptId: Long) {
                calls++
                attempt = attemptId
                if (throwAtSubmit) error("Simulated submission uncertainty")
            }
        }

        val database = "gateway-self-check-" + UUID.randomUUID() + ".db"
        try {
            Journal(context, database).use { journal ->
                dispatch(journal, simulated, OWNER, command, NOW)
                verify(simulated.calls == 1 && simulated.attempt > 0)
                verify(journal.nextReceipt(OWNER) == null)
            }
            Journal(context, database).use { journal ->
                dispatch(journal, simulated, OWNER, command, NOW + 1)
                verify(simulated.calls == 1)
                journal.expirePending(NOW)
                val unconfirmed = checkNotNull(journal.nextReceipt(OWNER))
                verify(unconfirmed.messageId == 12L && unconfirmed.state == AttemptState.UNKNOWN)
                verify(journal.result(unconfirmed.id, AttemptState.SUBMITTED))
                verify(!journal.markReported(unconfirmed))
                verify(journal.nextReceipt(OWNER)?.state == AttemptState.SUBMITTED)
                verify(journal.markReported(checkNotNull(journal.nextReceipt(OWNER))))

                dispatch(journal, simulated, OWNER, SmsCommand.Send(13, command.recipient, longText), NOW)
                verify(simulated.calls == 1 && journal.nextReceipt(OWNER)?.state == AttemptState.TOO_LONG)
                journal.markReported(checkNotNull(journal.nextReceipt(OWNER)))
                dispatch(journal, simulated, OWNER, SmsCommand.InvalidFormat(14), NOW)
                verify(simulated.calls == 1 && journal.nextReceipt(OWNER)?.state == AttemptState.FORMAT_ERROR)
                journal.markReported(checkNotNull(journal.nextReceipt(OWNER)))

                dispatch(journal, simulated, OWNER, SmsCommand.Send(15, command.recipient, body), NOW)
                journal.result(simulated.attempt, AttemptState.SUBMITTED)
                verify(journal.nextReceipt(OWNER)?.state == AttemptState.SUBMITTED)
                journal.markReported(checkNotNull(journal.nextReceipt(OWNER)))
                dispatch(journal, simulated, OWNER, SmsCommand.Send(16, command.recipient, body), NOW)
                journal.result(simulated.attempt, AttemptState.FAILED)
                verify(journal.nextReceipt(OWNER)?.state == AttemptState.FAILED)
                journal.markReported(checkNotNull(journal.nextReceipt(OWNER)))

                simulated.throwAtSubmit = true
                val uncertain = SmsCommand.Send(17, command.recipient, body)
                dispatch(journal, simulated, OWNER, uncertain, NOW)
                dispatch(journal, simulated, OWNER, uncertain, NOW)
                verify(simulated.calls == 4 && journal.nextReceipt(OWNER)?.state == AttemptState.UNKNOWN)
                verify(journal.nextReceipt(OWNER + 1) == null)
            }
        } finally {
            context.deleteDatabase(database)
        }
        Log.i("CastoriceGateway", "self_check_passed count=$checks")
        return checks
    }
}
