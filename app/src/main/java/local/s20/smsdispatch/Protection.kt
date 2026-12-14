package local.s20.smsdispatch

import android.database.sqlite.SQLiteDatabase
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Local risk filter. Never extracts, reports or persists a code, matched word or account number. */
internal object SensitiveSms {
    private val keywords = listOf(
        "验证码", "驗證碼", "动态码", "動態碼", "动态口令", "一次性密码", "登录码", "登陆码", "校验码",
        "确认码", "安全码", "認證碼", "授权码", "激活码", "短信口令", "勿泄露", "请勿转发", "切勿透露",
        "动态密码", "一次性口令", "驗證代碼", "认证码", "校驗碼", "支付码", "取款码", "登录密码",
        "银行", "銀行", "信用卡", "借记卡", "储蓄卡", "银行卡", "尾号", "账户余额", "可用余额", "还款日",
        "交易提醒", "扣款", "入账", "到账", "转账", "支付密码", "消费人民币", "支出人民币", "存款余额",
        "verificationcode", "securitycode", "logincode", "onetimepass", "passcode", "onetimepin",
        "authenticationcode", "donotshare", "nevershare", "creditcard", "debitcard", "accountbalance",
        "verificationpin", "signincode", "onetimecode", "availablebalance", "transactionof",
        "cardending", "transactionalert", "bank", "debited", "credited",
    )
    private val codes = Regex("""(?:^|[^a-z])(?:otp|2fa|mfa|pin|tan)(?![a-z])|\bcode\b.{0,16}\d|\d.{0,16}\bcode\b""")
    private val payment = Regex("""(?:消费|支出|转入|转出|存入|取现|扣收|支付|取款|汇入).{0,14}(?:元|￥|人民币|CNY)""")
    private val shortCode = Regex("""[\d\s-]{4,12}""")
    private val bankSenders = Regex("""(?:\+?86)?(?:955\d{2}|961\d{2}|106\d*955\d{2})""")
    private val separators = Regex("""[\s\p{Z}\p{Cf}·._:：-]+""")

    fun matches(sender: String, body: String): Boolean {
        if (bankSenders.matches(sender)) return true
        val normalized = Normalizer.normalize("$sender\n$body", Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val compact = separators.replace(normalized, "")
        return keywords.any(compact::contains) || codes.containsMatchIn(normalized) || payment.containsMatchIn(body) ||
            shortCode.matches(normalized.substringAfter('\n').trim())
    }
}

internal fun canonicalNumber(input: String): String {
    val value = input.trim().uppercase(Locale.ROOT)
    return if (value.matches(Regex("""\+861[3-9]\d{9}"""))) value.drop(3) else value
}

internal fun parseAllowlist(input: String): Set<String> =
    input.split('\n', '\r', ',', '，', '、').map(::canonicalNumber).filter(String::isNotEmpty).toSet()

internal data class TrafficRules(
    val listedOnly: Boolean = false,
    val numbers: Set<String> = emptySet(),
    val daily: Int = 0,
    val perSim: Int = 0,
    val priceFen: Int = 0,
    val budgetFen: Int = 0,
) {
    fun allows(number: String) = !listedOnly || canonicalNumber(number) in numbers

    override fun toString() = "TrafficRules(listedOnly=$listedOnly, entries=${numbers.size}, daily=$daily, perSim=$perSim)"

    fun valid(incoming: Boolean): Boolean {
        val pattern = if (incoming) Regex("""(?:\+?[0-9]{1,20}|[A-Z0-9][A-Z0-9._ -]{0,30})""")
            else Regex("""1[3-9][0-9]{9}""")
        return (!listedOnly || numbers.isNotEmpty()) && numbers.size <= 200 && numbers.all(pattern::matches) &&
            daily in 0..999999 && perSim in 0..999999 && priceFen in 0..999999 &&
            budgetFen in 0..99999999 && (budgetFen == 0 || priceFen > 0)
    }

    fun block(usage: Usage): Limit? = when {
        daily > 0 && usage.count >= daily -> Limit.DAILY
        perSim > 0 && usage.simCount >= perSim -> Limit.SIM
        budgetFen > 0 && (priceFen <= 0 || (usage.count + 1L) * priceFen > budgetFen) -> Limit.COST
        else -> null
    }
}

internal enum class Limit { DAILY, SIM, COST }
internal data class Usage(val count: Int, val simCount: Int)

internal fun localDay(now: Long) = SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(Date(now))

/** Use the same write transaction as the unique message row. Counts survive rebind and queue removal. */
internal class DailyUsage(private val db: SQLiteDatabase, outgoing: Boolean = false) {
    private val table = if (outgoing) "allowance.usage" else "usage"

    fun create() = db.execSQL("CREATE TABLE IF NOT EXISTS $table (" +
        "day TEXT NOT NULL, sim INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(day,sim))")

    fun read(day: String, sim: Int): Usage = db.rawQuery(
        "SELECT sum(n),sum(CASE WHEN sim=? THEN n ELSE 0 END) FROM $table WHERE day=?",
        arrayOf(sim.toString(), day),
    ).use { it.moveToFirst(); Usage(it.getInt(0), it.getInt(1)) }

    fun add(day: String, sim: Int) {
        check(db.inTransaction())
        db.execSQL("INSERT OR IGNORE INTO $table VALUES (?,?,0)", arrayOf<Any>(day, sim))
        db.execSQL("UPDATE $table SET n=n+1 WHERE day=? AND sim=?", arrayOf<Any>(day, sim))
        db.execSQL("DELETE FROM $table WHERE day IN (SELECT DISTINCT day FROM $table ORDER BY day DESC LIMIT -1 OFFSET 32)")
    }
}
