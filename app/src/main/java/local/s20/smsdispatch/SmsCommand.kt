package local.s20.smsdispatch

import org.json.JSONObject

internal sealed interface SmsCommand {
    val messageId: Long

    class Send(override val messageId: Long, val recipient: String, val body: String) : SmsCommand
    class InvalidFormat(override val messageId: Long) : SmsCommand
    class Expired(override val messageId: Long) : SmsCommand
    class Status(override val messageId: Long) : SmsCommand
}

private val commandFormat = Regex(
    """【号码】(?:\+86)?(1[3-9][0-9]{9})【/号码】\n【正文】\n([\s\S]+)\n【/正文】""",
)
private val quickFormat = Regex("""/sms (?:\+86)?(1[3-9][0-9]{9}) ([\s\S]+)""")
private val disallowedMessageFields = listOf(
    "forward_origin", "forward_date", "forward_from", "forward_from_chat", "forward_from_message_id",
    "forward_sender_name", "sender_chat", "via_bot", "edit_date", "business_connection_id", "sender_business_bot",
)

internal fun JSONObject.isOwnerMessage(owner: Long): Boolean {
    if (disallowedMessageFields.any(::has) || optBoolean("is_automatic_forward")) return false
    val sender = optJSONObject("from") ?: return false
    val chat = optJSONObject("chat") ?: return false
    return ProfileStore.validUserId(owner) && !sender.optBoolean("is_bot") && chat.optString("type") == "private" &&
        sender.integer("id") == owner && chat.integer("id") == owner
}

internal fun parseCommand(update: JSONObject, owner: Long, armedAfter: Long, now: Long,
                          quick: Boolean = false, reportExpired: Boolean = false,
                          status: Boolean = false): SmsCommand? {
    val message = update.optJSONObject("message") ?: return null
    if (!message.isOwnerMessage(owner)) return null

    val messageId = message.integer("message_id")
    val date = message.integer("date")
    if (messageId <= 0 || date <= armedAfter) return null
    val text = (message.opt("text") as? String)?.replace("\r\n", "\n")
    if (text == null) {
        val media = listOf("photo", "voice", "video", "document", "audio", "sticker", "animation",
            "video_note", "location", "contact", "poll", "dice", "venue").any(message::has)
        return if (media && date in now - 600..now + 30) SmsCommand.InvalidFormat(messageId) else null
    }
    val short = quick && text.startsWith("/sms ")
    if (!short && !text.startsWith("【号码】")) {
        if (date !in now - 600..now + 30) return null
        if (status && text.trim() == "/status") return SmsCommand.Status(messageId)
        return SmsCommand.InvalidFormat(messageId)
    }
    if (date !in now - 600..now + 30) return if (reportExpired) SmsCommand.Expired(messageId) else null

    if (text.length > 4096 || '\r' in text || '\u0000' in text) return SmsCommand.InvalidFormat(messageId)
    val match = (if (short) quickFormat else commandFormat).matchEntire(text)
        ?: return SmsCommand.InvalidFormat(messageId)
    val (number, body) = match.destructured
    if (body.isBlank() || "【号码】" in body || "【正文】" in body || "【/正文】" in body) {
        return SmsCommand.InvalidFormat(messageId)
    }
    return SmsCommand.Send(messageId, "+86$number", body)
}

internal fun JSONObject.integer(key: String): Long = when (val value = opt(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> 0
}
