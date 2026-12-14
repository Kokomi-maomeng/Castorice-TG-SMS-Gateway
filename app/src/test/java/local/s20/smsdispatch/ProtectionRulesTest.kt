package local.s20.smsdispatch

import org.junit.Assert.*
import org.junit.Test

class ProtectionRulesTest {
    @Test
    fun locallyScreensSensitiveTextButKeepsOrdinaryMessages() {
        listOf("登录验 证 码", "驗證碼", "身份校验码", "ＯＴＰ", "Your one-time password",
            "Your security code", "Card ending •••• has been debited", "信用卡还款日", "尾号为…的账户",
            "请勿转发给他人", "银行账户变动", "１２３４５６").forEach {
            assertTrue(it, SensitiveSms.matches("Test", it))
        }
        assertTrue(SensitiveSms.matches("95588", "通知"))
        assertFalse(SensitiveSms.matches("Example", "周日一起去公园吗？"))
        assertFalse(SensitiveSms.matches("Test", "Your parcel is due at 16:00."))
    }

    @Test
    fun listsAreExactAndCannotBeEnabledWithMalformedNumbers() {
        val number = "13" + "0".repeat(9)
        val rules = TrafficRules(true, setOf(number))
        assertTrue(rules.valid(false))
        assertTrue(rules.allows("+86$number"))
        assertFalse(rules.allows("0$number"))
        assertFalse(rules.allows(number.dropLast(1)))
        assertFalse(rules.copy(numbers = emptySet()).valid(false))
        assertFalse(rules.copy(numbers = setOf("13*")).valid(true))
        val sender = rules.copy(numbers = setOf("SERVICE", "10000"))
        assertTrue(sender.valid(true))
        assertFalse(sender.valid(false))
        assertTrue(sender.allows("Service"))
        assertFalse(sender.allows("Service2"))
    }

    @Test
    fun pastedListsSupportCommonSeparatorsAndDeduplicateOnlyExactEntries() {
        val number = "13" + "0".repeat(9)
        val pasted = " +86$number，$number, Sender 1\r\nsender 1、10000 "
        assertEquals(setOf(number, "SENDER 1", "10000"), parseAllowlist(pasted))
        assertFalse(TrafficRules(true, parseAllowlist(pasted)).valid(false))
        assertFalse(TrafficRules(true, parseAllowlist(" ,，\n ")).valid(true))
    }

    @Test
    fun countAndMoneyBoundsAreInclusiveAndZeroMeansUnlimited() {
        val rules = TrafficRules(daily = 9, perSim = 4, priceFen = 12, budgetFen = 60)
        assertTrue(rules.valid(false))
        assertNull(rules.block(Usage(4, 2)))
        assertEquals(Limit.SIM, rules.block(Usage(4, 4)))
        assertEquals(Limit.COST, rules.block(Usage(5, 1)))
        assertEquals(Limit.DAILY, rules.block(Usage(9, 1)))
        assertNull(TrafficRules().block(Usage(Int.MAX_VALUE, 1)))
        assertFalse(rules.copy(priceFen = 0).valid(true))
        assertFalse(rules.copy(daily = -1).valid(false))
        assertEquals(Limit.COST, TrafficRules(priceFen = 999999, budgetFen = 99).block(Usage(Int.MAX_VALUE, 0)))
    }

    @Test
    fun offlineDetectionExcludesPauseClockRollbackAndShortGaps() {
        assertNull(pollGapStart(0, 10, 500_000))
        assertNull(pollGapStart(10, 500_000, 50_000))
        assertNull(pollGapStart(300_000, 100, 500_000))
        assertNull(pollGapStart(1, 200_001, 500_000))
        assertEquals(200_000L, pollGapStart(1, 200_000, 500_000))
        assertEquals(200_000L, pollGapStart(200_000, 1, 500_000))
    }

    @Test
    fun heartbeatHasNoPayloadOrAuthenticationHeaders() {
        assertFalse(Heartbeat.valid("http://example.invalid/health"))
        assertFalse(Heartbeat.valid("https://demo@localhost/health"))
        assertFalse(Heartbeat.valid("https://example.invalid/path#fragment"))
        val request = Heartbeat.request("https://example.invalid/health")
        assertEquals("POST", request.method)
        assertEquals(0L, request.body?.contentLength())
        assertEquals(0, request.headers.size)
    }

    @Test
    fun ambiguousAcknowledgementsRequireManualReview() {
        assertEquals(QueueIssue.UNKNOWN, forwardingIssue(java.net.SocketTimeoutException()))
        assertEquals(QueueIssue.UNKNOWN, forwardingIssue(java.io.IOException()))
        assertEquals(QueueIssue.NETWORK, forwardingIssue(java.net.UnknownHostException()))
        assertEquals(QueueIssue.RATE, forwardingIssue(BotError(429, 42)))
        assertEquals(QueueIssue.TOKEN, forwardingIssue(BotError(401)))
        assertTrue(forwardingIssue(BotError(403)).manual)
    }
}
