package local.s20.smsdispatch

import org.json.JSONObject

internal sealed interface SmsCommand {
    val messageId: Long

    class Send(override val messageId: Long, val recipient: String, val body: String) : SmsCommand
    class InvalidFormat(override val messageId: Long) : SmsCommand
}

private val commandFormat = Regex(
    """【号码】(?:\+86)?(1[3-9][0-9]{9})【/号码】\n【正文】\n([\s\S]+)\n【/正文】""",
)
private val disallowedMessageFields = listOf(
    "forward_origin", "forward_date", "forward_from", "forward_from_chat", "forward_from_message_id",
    "forward_sender_name", "sender_chat", "via_bot", "edit_date",
)

internal fun parseCommand(update: JSONObject, owner: Long, armedAfter: Long, now: Long): SmsCommand? {
    val message = update.optJSONObject("message") ?: return null
    if (disallowedMessageFields.any(message::has) || message.optBoolean("is_automatic_forward")) {
        return null
    }
    val sender = message.optJSONObject("from") ?: return null
    val chat = message.optJSONObject("chat") ?: return null
    if (sender.optBoolean("is_bot") || chat.optString("type") != "private" ||
        sender.integer("id") != owner || chat.integer("id") != owner) return null

    val messageId = message.integer("message_id")
    val date = message.integer("date")
    val text = (message.opt("text") as? String)?.replace("\r\n", "\n") ?: return null
    if (messageId <= 0 || date <= armedAfter || date !in now - 600..now + 30 ||
        !text.startsWith("【号码】")) return null

    if (text.length > 4096 || '\r' in text || '\u0000' in text) return SmsCommand.InvalidFormat(messageId)
    val match = commandFormat.matchEntire(text) ?: return SmsCommand.InvalidFormat(messageId)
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
