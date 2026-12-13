package local.s20.smsdispatch

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.telephony.SmsManager
import androidx.core.database.sqlite.transaction

internal enum class AttemptState(val code: Int, val receipt: String) {
    PENDING(0, "⏳ 已收到指令，正在等手机确认。请解锁网关手机，核对系统发信弹窗并选择允许。请勿重复发送。"),
    SUBMITTED(1, "✅ 发送成功。手机已确认提交短信，对方是否收到仍需核实。"),
    FAILED(2, "❌ 手机报告发送失败，未重发。请检查弹窗、短信权限、信号及余额，必要时联系运营商。"),
    UNKNOWN(3, "⚠️ 已收到指令，手机尚未确认发送结果。可能在等待系统弹窗，或确认已超时。请检查网关手机和已发短信，勿重复发送。收到迟到结果会更新。"),
    FORMAT_ERROR(4, "未发送。请从应用「发信」复制指令模板，填入大陆手机号和正文。"),
    TOO_LONG(5, "未发送。套用模板后超过一条短信的长度，请缩短正文。"),
    NO_SERVICE(6, "❌ 未发送。此卡没有移动网络服务。Wi-Fi 可连接 TG，但短信仍需要运营商服务，请检查信号和 SIM。"),
    RADIO_OFF(7, "❌ 未发送。手机无线电已关闭或不可用，请关闭飞行模式并启用 SIM。"),
    SIM_ERROR(8, "❌ 未发送。所选 SIM 不可用，请解锁、插好或启用该卡，再到「发信」重新选卡。"),
    PERMISSION(9, "❌ 未发送。请在手机的应用权限中允许发短信，并检查系统的后台发信限制。"),
    CANCELLED(10, "❌ 系统取消了发送，未重发。请检查是否拒绝了弹窗或未及时确认。"),
    LIMITED(11, "❌ 手机限制了短信发送频率，未重发。请稍后检查系统提示与发送限制。"),
    REJECTED(12, "❌ 网络拒绝发送，未重发。请检查余额、停机或短信业务限制，具体原因请向运营商确认。"),
    BLOCKED(13, "❌ 系统限制了发信，未重发。请检查短信授权、固定拨号或设备管理策略。"),
    EXPIRED(14, "未发送。指令已超过 10 分钟或手机时钟有误，请核对网络和自动校时。"),
    SMS_CENTER(15, "❌ 短信中心地址异常，未重发。请联系运营商核对短信中心设置。"),
    NETWORK(16, "❌ 移动网络发送失败，未重发。请检查信号、SIM 状态和运营商服务。");

    // Keep the original state column readable by v1.0 and store richer error details separately.
    val baseCode get() = if (code <= TOO_LONG.code) code else FAILED.code

    companion object {
        fun fromAndroid(code: Int) = when (code) {
            Activity.RESULT_OK -> SUBMITTED
            SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_RIL_NO_NETWORK_FOUND,
            SmsManager.RESULT_RIL_NETWORK_NOT_READY -> NO_SERVICE
            SmsManager.RESULT_ERROR_RADIO_OFF, SmsManager.RESULT_RADIO_NOT_AVAILABLE,
            SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE -> RADIO_OFF
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED, SmsManager.RESULT_RIL_REQUEST_RATE_LIMITED -> LIMITED
            Activity.RESULT_CANCELED, SmsManager.RESULT_CANCELLED, SmsManager.RESULT_RIL_CANCELLED -> CANCELLED
            SmsManager.RESULT_NETWORK_REJECT, SmsManager.RESULT_RIL_NETWORK_REJECT,
            SmsManager.RESULT_RIL_ACCESS_BARRED -> REJECTED
            SmsManager.RESULT_NETWORK_ERROR, SmsManager.RESULT_RIL_NETWORK_ERR,
            SmsManager.RESULT_SMS_SEND_RETRY_FAILED -> NETWORK
            SmsManager.RESULT_RIL_INVALID_SIM_STATE, SmsManager.RESULT_RIL_SIM_ABSENT,
            SmsManager.RESULT_RIL_SIM_ERROR, SmsManager.RESULT_RIL_SUBSCRIPTION_NOT_AVAILABLE,
            SmsManager.RESULT_RIL_NO_SUBSCRIPTION -> SIM_ERROR
            SmsManager.RESULT_INVALID_SMSC_ADDRESS, SmsManager.RESULT_RIL_INVALID_SMSC_ADDRESS -> SMS_CENTER
            SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE, SmsManager.RESULT_OPERATION_NOT_ALLOWED,
            SmsManager.RESULT_RIL_OPERATION_NOT_ALLOWED, SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED, SmsManager.RESULT_USER_NOT_ALLOWED -> BLOCKED
            else -> FAILED
        }
    }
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

    override fun onOpen(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS details (id INTEGER PRIMARY KEY, reason INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS pending_receipts ON attempts(owner,reported,id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported journal version")
    }

    private fun SQLiteDatabase.detail(id: Long, state: AttemptState) {
        if (state.code != state.baseCode) {
            execSQL("INSERT OR REPLACE INTO details VALUES (?,?)", arrayOf<Any>(id, state.code))
        }
    }

    fun record(owner: Long, message: Long, now: Long, state: AttemptState): Long = writableDatabase.transaction {
        val id = insertWithOnConflict("attempts", null, ContentValues().apply {
            put("owner", owner)
            put("message_id", message)
            put("created", now)
            put("state", state.baseCode)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        if (id > 0) detail(id, state)
        id
    }

    fun result(id: Long, state: AttemptState): Boolean = writableDatabase.transaction {
        require(state.baseCode in 1..3)
        val eligible = if (state == AttemptState.UNKNOWN) AttemptState.PENDING else AttemptState.UNKNOWN
        val changed = update("attempts", ContentValues().apply {
            put("state", state.baseCode)
            put("reported", 0)
        }, "id=? AND state IN (0,?)", arrayOf(id.toString(), eligible.code.toString())) == 1
        if (changed) detail(id, state)
        changed
    }

    fun expirePending(deadline: Long) = writableDatabase.update("attempts",
        ContentValues().apply { put("state", AttemptState.UNKNOWN.code); put("reported", 0) },
        "state=0 AND created<=?", arrayOf(deadline.toString()))

    fun nextCheckDelay(owner: Long): Long = readableDatabase.rawQuery(
        "SELECT min(created + CASE reported WHEN 0 THEN 15000 ELSE 90000 END) FROM attempts WHERE owner=? AND state=0",
        arrayOf(owner.toString()),
    ).use { row ->
        if (!row.moveToFirst() || row.isNull(0)) return 300_000L
        (row.getLong(0) - System.currentTimeMillis()).coerceIn(100, 90_000)
    }

    fun nextReceipt(owner: Long, waitingBefore: Long = Long.MIN_VALUE): Receipt? = readableDatabase.rawQuery(
        "SELECT a.id,a.message_id,COALESCE(d.reason,a.state),a.created FROM attempts a " +
            "LEFT JOIN details d ON d.id=a.id WHERE a.owner=? AND a.reported=0 " +
            "AND (a.state<>0 OR a.created<=?) ORDER BY a.id LIMIT 1",
        arrayOf(owner.toString(), waitingBefore.toString()),
    ).use { row ->
        if (!row.moveToFirst()) return null
        Receipt(row.getLong(0), row.getLong(1), AttemptState.entries.first { it.code == row.getInt(2) }, row.getLong(3))
    }

    fun markReported(receipt: Receipt): Boolean =
        writableDatabase.update("attempts", ContentValues().apply { put("reported", 1) },
            "id=? AND state=? AND reported=0", arrayOf(receipt.id.toString(), receipt.state.baseCode.toString())) == 1

    data class Receipt(val id: Long, val messageId: Long, val state: AttemptState, val created: Long)

    companion object {
        fun database(scope: Long): String = if (scope == 0L) "sms_attempts.db" else "sms_attempts_$scope.db"
    }
}
