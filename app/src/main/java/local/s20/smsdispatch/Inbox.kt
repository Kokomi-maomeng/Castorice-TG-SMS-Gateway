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

internal enum class QueueIssue(val label: Int, val manual: Boolean = false) {
    READY(R.string.rx_ready),
    SENDING(R.string.rx_sending, true),
    NETWORK(R.string.rx_network),
    RATE(R.string.status_rate_limited),
    PERMISSION(R.string.rx_permission),
    CHAT(R.string.rx_chat_error, true),
    TOKEN(R.string.status_token_rejected, true),
    UNKNOWN(R.string.rx_uncertain, true),
    PROTECTED(R.string.rx_protected, true),
    STORAGE(R.string.rx_store_error, true),
}

internal data class QueueEntry(
    val id: Long, val created: Long, val slot: Int, val part: Int, val total: Int, val issue: QueueIssue,
)

internal enum class Admission { ACCEPTED, DUPLICATE, FULL, LIMIT }

internal class Inbox(
    context: Context, name: String = "forwarding.db",
    private val key: (Boolean) -> javax.crypto.SecretKey = { gatewayKey(it, "CastoriceInbox") },
) : SQLiteOpenHelper(context, name, null, 2), java.io.Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, " +
            "fingerprint BLOB UNIQUE NOT NULL, created INTEGER NOT NULL, payload BLOB, part INTEGER NOT NULL DEFAULT 0)")
        addMetadata(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        addMetadata(db)
    }

    private fun addMetadata(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN slot INTEGER NOT NULL DEFAULT -1")
        db.execSQL("ALTER TABLE messages ADD COLUMN total INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE messages ADD COLUMN issue TEXT NOT NULL DEFAULT 'READY'")
        db.execSQL("ALTER TABLE messages ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
        DailyUsage(db).create()
    }

    fun prune(session: String, now: Long = System.currentTimeMillis()): Int = writableDatabase.transaction {
        val args = arrayOf(session, (now - RETENTION).toString())
        val expired = delete("messages", "session=? AND created<=? AND payload IS NOT NULL", args)
        delete("messages", "session<>? OR created<=?", args)
        expired
    }

    fun count(session: String): Int = readableDatabase.rawQuery(
        "SELECT count(*) FROM messages WHERE session=? AND payload IS NOT NULL", arrayOf(session),
    ).use { it.moveToFirst(); it.getInt(0) }

    fun usage(now: Long, sim: Int) = DailyUsage(readableDatabase).read(localDay(now), sim)

    fun entries(session: String): List<QueueEntry> = readableDatabase.rawQuery(
        "SELECT id,created,slot,part,total,issue FROM messages WHERE session=? AND payload IS NOT NULL " +
            "ORDER BY priority DESC,id", arrayOf(session),
    ).use { row ->
        buildList {
            while (row.moveToNext()) add(QueueEntry(row.getLong(0), row.getLong(1), row.getInt(2),
                row.getInt(3), row.getInt(4), QueueIssue.valueOf(row.getString(5))))
        }
    }

    fun enqueue(session: String, sms: IncomingSms, parts: List<String>, now: Long): Boolean =
        store(session, sms, parts, now, TrafficRules(), false) == Admission.ACCEPTED

    fun store(session: String, sms: IncomingSms, parts: List<String>, now: Long,
              rules: TrafficRules, sensitive: Boolean): Admission {
        require(session.isNotEmpty() && parts.isNotEmpty() && parts.all { it.isNotBlank() && '\u0000' !in it })
        // Only the encrypted envelope holds the sender and classification. v1.1 has total=0 and no header.
        val text = (if (sensitive) "1" else "0") + sms.sender + "\u0000" + parts.joinToString("\u0000")
        val hash = sms.fingerprint(session)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(session.toByteArray() + hash)
        check(cipher.iv.size == 12)
        val payload = cipher.iv + cipher.doFinal(text.toByteArray())
        return writableDatabase.transaction {
            if (count(session) >= CAPACITY) return@transaction Admission.FULL
            val usage = DailyUsage(this)
            val day = localDay(now)
            if (rules.block(usage.read(day, sms.subscription)) != null) return@transaction Admission.LIMIT
            val id = insertWithOnConflict("messages", null, ContentValues().apply {
                put("session", session)
                put("fingerprint", hash)
                put("created", now)
                put("payload", payload)
                put("slot", sms.slot)
                put("total", parts.size)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (id < 0) return@transaction Admission.DUPLICATE
            usage.add(day, sms.subscription)
            Admission.ACCEPTED
        }
    }

    class Item(val id: Long, val index: Int, val parts: List<String>,
               private val sender: String? = null, private val sensitive: Boolean = false) {
        fun permitted(plan: ReceivePlan): Boolean =
            (plan.sensitive || !sensitive) && plan.rules.allows(sender.orEmpty())
    }

    fun next(session: String): Item? {
        val row = entries(session).firstOrNull { !it.issue.manual } ?: return null
        return read(session, row)
    }

    private fun read(session: String, entry: QueueEntry): Item = readableDatabase.rawQuery(
        "SELECT payload,fingerprint FROM messages WHERE session=? AND id=? AND payload IS NOT NULL",
        arrayOf(session, entry.id.toString()),
    ).use { row ->
        check(row.moveToFirst())
        val payload = row.getBlob(0)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, payload, 0, 12))
        cipher.updateAAD(session.toByteArray() + row.getBlob(1))
        val text = String(cipher.doFinal(payload, 12, payload.size - 12), Charsets.UTF_8)
        val fields = text.split('\u0000')
        if (entry.total == 0) {
            // Recheck the complete rendered legacy message. A sender allowlist cannot trust template text.
            Item(entry.id, entry.part, fields.flatMap(::telegramParts), null,
                SensitiveSms.matches("", fields.joinToString("")))
        } else {
            check(fields.size == entry.total + 1 && fields.first().first() in "01")
            Item(entry.id, entry.part, fields.drop(1), fields.first().drop(1), fields.first().first() == '1')
        }
    }

    // Only one drain runs per process. Persist the claim before network I/O so an interrupted
    // request never becomes an automatic duplicate after the process dies.
    fun recoverInterrupted() = writableDatabase.execSQL("UPDATE messages SET issue='UNKNOWN' WHERE issue='SENDING'")

    fun claim(plan: ReceivePlan, now: Long): Item? {
        if (!plan.enabled || plan.paused) return null
        for (entry in entries(plan.session)) {
            if (entry.issue.manual || now - entry.created >= RETENTION) continue
            val item = try {
                read(plan.session, entry).also { check(it.index in it.parts.indices) }
            } catch (_: Exception) {
                change(plan.session, entry, QueueIssue.STORAGE)
                continue
            }
            if (!item.permitted(plan)) {
                change(plan.session, entry, QueueIssue.PROTECTED)
                continue
            }
            if (change(plan.session, entry, QueueIssue.SENDING)) return item
        }
        return null
    }

    private fun change(session: String, entry: QueueEntry, issue: QueueIssue): Boolean =
        writableDatabase.update("messages", ContentValues().apply { put("issue", issue.name) },
            "session=? AND id=? AND part=? AND issue=? AND payload IS NOT NULL",
            arrayOf(session, entry.id.toString(), entry.part.toString(), entry.issue.name)) == 1

    fun fail(item: Item, issue: QueueIssue) = writableDatabase.update("messages", ContentValues().apply {
        put("issue", issue.name)
        put("priority", 0)
    }, "id=? AND part=? AND issue='SENDING'", arrayOf(item.id.toString(), item.index.toString())) == 1

    fun act(session: String, entry: QueueEntry, discard: Boolean): Boolean {
        if (entry.issue == QueueIssue.SENDING) return false
        return writableDatabase.update("messages", ContentValues().apply {
            if (discard) putNull("payload")
            put("issue", QueueIssue.READY.name)
            put("priority", if (discard) 0 else 1)
        }, "session=? AND id=? AND part=? AND issue=? AND payload IS NOT NULL",
            arrayOf(session, entry.id.toString(), entry.part.toString(), entry.issue.name)) == 1
    }

    fun acknowledge(item: Item) = writableDatabase.update("messages", ContentValues().apply {
        if (item.index + 1 == item.parts.size) putNull("payload")
        put("part", item.index + 1)
        put("issue", QueueIssue.READY.name)
    }, "id=? AND part=? AND payload IS NOT NULL", arrayOf(item.id.toString(), item.index.toString())) == 1

    companion object {
        const val CAPACITY = 200
        const val RETENTION = 24 * 60 * 60 * 1000L
    }
}
