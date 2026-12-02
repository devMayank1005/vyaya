package app.vyaya.core.dedup

import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntryType
import app.vyaya.core.parser.RawMessage
import app.vyaya.core.parser.Source
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * DATA-002 (real-samples report): a refund whose SMS repeats the payment's reference is money back, income. It isn't the
 * other side of a transfer, and the payment stays spending. Messages are synthetic.
 */
class RefundRefTest {
    private val ist = TimeZone.of("Asia/Kolkata")
    private val t0 = Instant.parse("2026-10-14T06:00:00Z")

    @Test fun aRefundWithThePaymentsReferenceIsIncomeAndThePaymentStaysSpending() {
        val paid = RawMessage(Source.SMS, "JD-SBIUPI-S",
            "Dear UPI user A/C X5783 debited by 500.00 on date 14Oct26 trf to ZOMATO Refno 162800000077 If not u? call-1800111109", CapturedAt(t0, ist))
        val payment = assertIs<Outcome.Added>(Capture.process(paid, emptyList(), t0)).entry
        val back = RawMessage(Source.SMS, "JD-SBIUPI-S",
            "Dear SBI UPI User, ur A/cX5783 credited by Rs500.00 on 15Oct26 refund from ZOMATO (Ref no 162800000077)", CapturedAt(t0 + 1.days, ist))
        val refund = assertIs<Outcome.Added>(Capture.process(back, listOf(payment), t0 + 1.days)).entry
        assertEquals(EntryType.INCOME, refund.type)
    }
}
