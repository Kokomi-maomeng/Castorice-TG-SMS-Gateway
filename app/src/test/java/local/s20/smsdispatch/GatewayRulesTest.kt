package local.s20.smsdispatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GatewayRulesTest {
    @Test
    fun codeExpiresFiveMinutesAfterIssue() {
        val code = BindingCode(issuedAt = 1_000)
        assertTrue(code.value.matches(Regex("[0-9]{8}")))
        assertEquals(300_000L, code.remainingMillis(1_000))
        assertEquals(1L, code.remainingMillis(300_999))
        assertEquals(0L, code.remainingMillis(301_000))
        assertEquals(0L, code.remainingMillis(900_000))
    }

    @Test
    fun rejectNestedFieldsEvenIfRemovingTheInnerFieldWouldMakeTheOuterOneValid() {
        assertFalse(Template.INCOMING.valid("{{正文}分段}"))
        assertFalse(Template.INCOMING.valid("{{SIM}正文}{正文}"))
        assertFalse(Template.RECEIPT.valid("{结果}{不存在}"))
        assertTrue(Template.INCOMING.valid(DETAILED_SMS))
        assertEquals("{SIM} {正文}", Template.INCOMING.render("{发件人} {正文}", "{正文}", "{SIM}"))
    }

    @Test
    fun aFullBatchOnlySchedulesMoreWhenUnsentPartsRemain() {
        for (count in listOf(0, 1, 19, 20, 21, 41, 200)) {
            val parts = List(count) { "part $it" }
            val delivered = mutableListOf<String>()
            var scheduled = 0
            do {
                val before = scheduled
                forwardBatch(
                    next = { delivered.size.takeIf { it < count }?.let { Inbox.Item(1L, it, parts) } },
                    scheduleMore = { scheduled++ },
                ) { item -> delivered.add(item.parts[item.index]) }
                assertEquals(if (delivered.size < count) 1 else 0, scheduled - before)
            } while (delivered.size < count)
            assertEquals(parts, delivered)
            assertEquals((count - 1).coerceAtLeast(0) / 20, scheduled)
        }
    }

    @Test
    fun aFailedPartIsLeftToTheRetryHandler() {
        var sent = 0
        var scheduled = false
        assertThrows(IOException::class.java) {
            forwardBatch(
                next = { Inbox.Item(1L, sent, listOf("one", "two")) },
                scheduleMore = { scheduled = true },
            ) {
                if (it.index == 1) throw IOException()
                sent++
            }
        }
        assertEquals(1, sent)
        assertFalse(scheduled)
    }
}
