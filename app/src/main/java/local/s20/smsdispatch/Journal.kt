package local.s20.smsdispatch

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.telephony.SmsManager
import androidx.core.database.sqlite.transaction

internal enum class AttemptState(val code: Int, @get:androidx.annotation.StringRes val label: Int) {
    PENDING(0, R.string.reply_pending),
    SUBMITTED(1, R.string.reply_submitted),
    FAILED(2, R.string.reply_failed),
    UNKNOWN(3, R.string.reply_unknown),
    FORMAT_ERROR(4, R.string.reply_format_error),
    TOO_LONG(5, R.string.reply_too_long),
    NO_SERVICE(6, R.string.reply_no_service),
    RADIO_OFF(7, R.string.reply_radio_off),
    SIM_ERROR(8, R.string.reply_sim_error),
    PERMISSION(9, R.string.reply_permission),
    CANCELLED(10, R.string.reply_cancelled),
    LIMITED(11, R.string.reply_limited),
    REJECTED(12, R.string.reply_rejected),
    BLOCKED(13, R.string.reply_blocked),
    EXPIRED(14, R.string.reply_expired),
    SMS_CENTER(15, R.string.reply_sms_center),
    NETWORK(16, R.string.reply_network),
    NOT_LISTED(17, R.string.reply_not_listed),
    DAILY(18, R.string.reply_daily),
    SIM_LIMIT(19, R.string.reply_sim_limit),
    BUDGET(20, R.string.reply_budget),
    STATUS(21, R.string.reply_status),
    RECOVERED(22, R.string.reply_recovered);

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

internal class Journal(context: Context, database: String, private val allowancePath: String? = null) :
    SQLiteOpenHelper(context, database, null, 1), java.io.Closeable {
    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
        // The daily budget is shared across all bot journals, including the inherited one.
        if (allowancePath != null) db.execSQL("ATTACH DATABASE ? AS allowance", arrayOf(allowancePath))
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE attempts (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, " +
                "message_id INTEGER NOT NULL, created INTEGER NOT NULL, state INTEGER NOT NULL, " +
                "reported INTEGER NOT NULL DEFAULT 0, UNIQUE(owner, message_id))",
        )
    }

    override fun onOpen(db: SQLiteDatabase) {
        if (allowancePath != null) DailyUsage(db, true).create()
        db.execSQL("CREATE INDEX IF NOT EXISTS age ON attempts(created)")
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

    data class Recorded(val id: Long, val state: AttemptState)

    fun record(owner: Long, message: Long, now: Long, state: AttemptState): Long =
        reserve(owner, message, now, state, TrafficRules(), ANY_SIM).id

    fun reserve(owner: Long, message: Long, now: Long, initial: AttemptState, rules: TrafficRules,
                sim: Int): Recorded = writableDatabase.transaction {
        check(initial != AttemptState.PENDING || allowancePath != null ||
            (rules.daily == 0 && rules.perSim == 0 && rules.budgetFen == 0))
        val usage = if (initial == AttemptState.PENDING && allowancePath != null) DailyUsage(this, true) else null
        val day = localDay(now)
        val state = when (usage?.let { rules.block(it.read(day, sim)) }) {
            Limit.DAILY -> AttemptState.DAILY
            Limit.SIM -> AttemptState.SIM_LIMIT
            Limit.COST -> AttemptState.BUDGET
            null -> initial
        }
        val id = insertWithOnConflict("attempts", null, ContentValues().apply {
            put("owner", owner)
            put("message_id", message)
            put("created", now)
            put("state", state.baseCode)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        if (id > 0) {
            detail(id, state)
            if (state == AttemptState.PENDING) usage?.add(day, sim)
        }
        Recorded(id, state)
    }

    fun usage(now: Long, sim: Int) = DailyUsage(readableDatabase, true).read(localDay(now), sim)

    // Keep pending, unknown and unreported results for late callbacks and reliable receipt delivery.
    fun prune(now: Long): Int = writableDatabase.transaction {
        val args = arrayOf((now - 30L * 86_400_000).toString())
        val eligible = "reported=1 AND state NOT IN (0,3) AND created<?"
        delete("details", "id IN (SELECT id FROM attempts WHERE $eligible)", args)
        delete("attempts", eligible, args)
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
        const val ALLOWANCE = "send_allowance.db"
        fun forSending(context: Context, scope: Long) =
            Journal(context, database(scope), context.getDatabasePath(ALLOWANCE).absolutePath)

        fun pruneAll(context: Context, now: Long) {
            val journalName = Regex("""sms_attempts(?:_[0-9]+)?\.db""")
            for (name in context.databaseList().filter(journalName::matches)) {
                Journal(context, name).use { it.prune(now) }
            }
        }

        fun database(scope: Long): String = if (scope == 0L) "sms_attempts.db" else "sms_attempts_$scope.db"
    }
}
