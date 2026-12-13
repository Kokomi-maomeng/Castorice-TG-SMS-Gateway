package local.s20.smsdispatch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

internal data class IncomingSms(
    val sender: String, val body: String, val subscription: Int, val slot: Int, val time: Long,
) {
    fun matches(sim: Int) = sim == ANY_SIM || subscription == sim

    fun render(pattern: String, simLabel: String): List<String> {
        val sections = if ("{分段}" in pattern) body.chunkByCodePoints(1500) else listOf(body)
        return sections.flatMapIndexed { index, section ->
            telegramParts(Template.INCOMING.render(pattern, section, sender, simLabel, time, subscription, index + 1))
        }
    }

    fun fingerprint(session: String): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest("$session\u0000$subscription\u0000$slot\u0000$time\u0000$sender\u0000$body".toByteArray())
}

private fun String.chunkByCodePoints(limit: Int) = buildList {
    var from = 0
    var remaining = codePointCount(0, length)
    while (remaining > 0) {
        val n = minOf(limit, remaining)
        val end = offsetByCodePoints(from, n)
        add(substring(from, end))
        from = end
        remaining -= n
    }
}

internal fun telegramParts(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 4000, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        val part = text.substring(start, end)
        if (part.isNotBlank()) add(part)
        start = end
    }
}

internal class Inbox(context: Context, name: String = "forwarding.db") : SQLiteOpenHelper(context, name, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, " +
            "fingerprint BLOB UNIQUE NOT NULL, created INTEGER NOT NULL, payload BLOB, part INTEGER NOT NULL DEFAULT 0)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown inbox format")

    fun prune(session: String, now: Long = System.currentTimeMillis()): Int = writableDatabase.transaction {
        val args = arrayOf(session, (now - RETENTION).toString())
        val expired = delete("messages", "session=? AND created<? AND payload IS NOT NULL", args)
        delete("messages", "session<>? OR created<?", args)
        expired
    }

    fun count(session: String): Int = readableDatabase.rawQuery(
        "SELECT count(*) FROM messages WHERE session=? AND payload IS NOT NULL", arrayOf(session),
    ).use { it.moveToFirst(); it.getInt(0) }

    fun enqueue(session: String, sms: IncomingSms, parts: List<String>, now: Long): Boolean {
        require(session.isNotEmpty() && parts.isNotEmpty() && parts.all { it.isNotBlank() && '\u0000' !in it })
        // NUL is excluded at ingestion. Older queued bodies have no separators and remain readable.
        val text = parts.joinToString("\u0000")
        val hash = sms.fingerprint(session)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, gatewayKey(true, KEY))
        cipher.updateAAD(session.toByteArray() + hash)
        check(cipher.iv.size == 12)
        val payload = cipher.iv + cipher.doFinal(text.toByteArray())
        return writableDatabase.transaction {
            check(count(session) < 200)
            insertWithOnConflict("messages", null, ContentValues().apply {
                put("session", session)
                put("fingerprint", hash)
                put("created", now)
                put("payload", payload)
            }, SQLiteDatabase.CONFLICT_IGNORE) > 0
        }
    }

    data class Item(val id: Long, val index: Int, val parts: List<String>)

    fun next(session: String): Item? = readableDatabase.rawQuery(
        "SELECT id,part,payload,fingerprint FROM messages WHERE session=? AND payload IS NOT NULL ORDER BY id LIMIT 1",
        arrayOf(session),
    ).use { row ->
        if (!row.moveToFirst()) return null
        val payload = row.getBlob(2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, gatewayKey(false, KEY), GCMParameterSpec(128, payload, 0, 12))
        cipher.updateAAD(session.toByteArray() + row.getBlob(3))
        val text = String(cipher.doFinal(payload, 12, payload.size - 12), Charsets.UTF_8)
        Item(row.getLong(0), row.getInt(1), text.split('\u0000').flatMap(::telegramParts))
    }

    // Clear the encrypted body as soon as all parts are accepted. Keep only the deduplication key.
    fun acknowledge(item: Item) = writableDatabase.update("messages", ContentValues().apply {
        if (item.index + 1 == item.parts.size) putNull("payload")
        put("part", item.index + 1)
    }, "id=? AND part=? AND payload IS NOT NULL", arrayOf(item.id.toString(), item.index.toString())) == 1

    private companion object {
        const val KEY = "CastoriceInbox"
        const val RETENTION = 24 * 60 * 60 * 1000L
    }
}
