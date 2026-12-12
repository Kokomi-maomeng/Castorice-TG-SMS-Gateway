package local.s20.smsdispatch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal enum class AttemptState(val code: Int, val receipt: String?) {
    PENDING(0, null),
    SUBMITTED(1, "短信已提交运营商。"),
    FAILED(2, "短信发送失败，未自动重试。"),
    UNKNOWN(3, "短信发送结果未确认，未自动重试。若手机显示系统发信确认，请在手机上处理。收到系统结果后会更新。"),
    FORMAT_ERROR(4, "格式不符，未发送短信。请检查号码和正文标签。"),
    TOO_LONG(5, "正文超过一条短信的长度，未发送。"),
}

internal class Journal(context: Context, database: String) : SQLiteOpenHelper(context, database, null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE attempts (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, " +
                "message_id INTEGER NOT NULL, created INTEGER NOT NULL, state INTEGER NOT NULL, " +
                "reported INTEGER NOT NULL DEFAULT 0, UNIQUE(owner, message_id))",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported journal version")
    }

    fun record(owner: Long, message: Long, now: Long, state: AttemptState): Long =
        writableDatabase.insertWithOnConflict(
            "attempts", null, ContentValues().apply {
                put("owner", owner)
                put("message_id", message)
                put("created", now)
                put("state", state.code)
            }, SQLiteDatabase.CONFLICT_IGNORE,
        )

    fun result(id: Long, state: AttemptState): Boolean {
        require(state == AttemptState.SUBMITTED || state == AttemptState.FAILED || state == AttemptState.UNKNOWN)
        // Android can ask the user for confirmation long after the gateway has reported uncertainty.
        val eligible = if (state == AttemptState.UNKNOWN) AttemptState.PENDING else AttemptState.UNKNOWN
        return writableDatabase.update("attempts", ContentValues().apply {
            put("state", state.code)
            put("reported", 0)
        }, "id=? AND state IN (?,?)", arrayOf(
            id.toString(), AttemptState.PENDING.code.toString(), eligible.code.toString(),
        )) == 1
    }

    fun expirePending(deadline: Long) {
        writableDatabase.update("attempts",
            ContentValues().apply { put("state", AttemptState.UNKNOWN.code) },
            "state=? AND created<=?", arrayOf(AttemptState.PENDING.code.toString(), deadline.toString()))
    }

    fun nextReceipt(owner: Long): Receipt? = readableDatabase.query(
        "attempts", arrayOf("id", "message_id", "state"), "owner=? AND state<>? AND reported=0",
        arrayOf(owner.toString(), AttemptState.PENDING.code.toString()), null, null, "id", "1",
    ).use { row ->
        if (!row.moveToFirst()) return null
        Receipt(row.getLong(0), row.getLong(1), AttemptState.entries.first { it.code == row.getInt(2) })
    }

    fun markReported(receipt: Receipt): Boolean =
        writableDatabase.update("attempts", ContentValues().apply { put("reported", 1) },
            "id=? AND state=? AND reported=0", arrayOf(receipt.id.toString(), receipt.state.code.toString())) == 1

    data class Receipt(val id: Long, val messageId: Long, val state: AttemptState)

    companion object {
        fun database(scope: Long): String = if (scope == 0L) "sms_attempts.db" else "sms_attempts_$scope.db"
    }
}
