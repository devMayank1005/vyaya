package app.vyaya.core.dedup

import app.vyaya.core.model.Account
import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntityId
import app.vyaya.core.model.EntryType
import app.vyaya.core.model.Money
import app.vyaya.core.parser.RawMessage
import app.vyaya.core.parser.Source
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A credit card's bill, paid from the bank (the user's sample: SBI "trf to CRED Club", 2026-12-02), moves money to the
 * card: a transfer, not spending, so the card's own spends aren't counted twice (the user's choice, 2026-12-02).
 */
class CardBillTest {

    private val ist = TimeZone.of("Asia/Kolkata")
    private val t0 = Instant.parse("2026-10-14T06:00:00Z")
    private val now = Instant.parse("2026-10-14T07:00:00Z")
    private val epoch = Instant.fromEpochSeconds(0)

    private fun sbi(payee: String = "CRED Club", ref: String = "162800000002") = RawMessage(Source.SMS, "JD-SBIUPI-S",
        "Dear UPI user A/C X5783 debited by 48210.35 on date 14Oct26 trf to $payee Refno $ref If not u? call-1800111109 for other services-18001234-SBI",
        CapturedAt(t0, ist))

    private val bank = Account(EntityId.random(), "SBI", AccountKind.BANK, "5783", epoch, false)
    private fun card(name: String = "ICICI card", mask: String = "7710") = Account(EntityId.random(), name, AccountKind.CARD, mask, epoch, false)

    @Test fun withOneCardTheBillIsATransferToIt() {
        val card = card()
        val e = assertIs<Outcome.Added>(Capture.process(sbi(), emptyList(), now, listOf(bank, card))).entry
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(bank.id, e.accountId)
        assertEquals(card.id, e.toAccountId)
        assertFalse(e.countsAsSpending)
        assertEquals(Money(4_821_035), e.amount)
    }

    @Test fun withNoCardOrSeveralItIsStillATransferAndTheCardIsLeftOpen() {
        listOf(listOf(bank), listOf(bank, card(), card("HDFC card", "4880")), listOf(bank, card().copy(deleted = true))).forEach { accounts ->
            val e = assertIs<Outcome.Added>(Capture.process(sbi(), emptyList(), now, accounts)).entry
            assertEquals(EntryType.TRANSFER, e.type)
            assertNull(e.toAccountId)
        }
    }

    @Test fun anOrdinaryPaymentStaysSpending() {
        val e = assertIs<Outcome.Added>(Capture.process(sbi(payee = "ZOMATO"), emptyList(), now, listOf(bank, card()))).entry
        assertEquals(EntryType.EXPENSE, e.type)
        // CRED's own notification for paying someone else through CRED UPI names that payee.
        val viaCred = RawMessage(Source.NOTIFICATION, "com.dreamplug.androidapp", "₹650 paid to Airtel via CRED UPI", CapturedAt(t0, ist))
        assertEquals(EntryType.EXPENSE, assertIs<Outcome.Added>(Capture.process(viaCred, emptyList(), now)).entry.type)
    }

    @Test fun cardBillPayees() {
        listOf("CRED Club", "CRED", "cred.club@axisb", "CREDCLUB", "HDFC Credit Card", "Credit card bill payment", "ICICI CC Bill")
            .forEach { assertTrue(CardBill.isCardBillPayee(it), it) }
        listOf("Credence Pharma", "Incredible Store", "Credited", "Airtel", "Card Shop", "Cred Avenue Pvt")
            .forEach { assertFalse(CardBill.isCardBillPayee(it), it) }
    }

    @Test fun theSameBillReadAgainIsNotDoubled() {
        val first = assertIs<Outcome.Added>(Capture.process(sbi(), emptyList(), now, listOf(bank))).entry
        assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(first), now, listOf(bank)))
    }

    @Test fun aBillAlreadyLoggedAsSpendingBeforeThisChangeIsNotLoggedAgain() {
        // An SMS import after the update re-reads the bill that was saved as an expense.
        val old = assertIs<Outcome.Added>(Capture.process(sbi(), emptyList(), now)).entry.copy(type = EntryType.EXPENSE, toAccountId = null)
        assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(old), now, listOf(bank)))
    }

    @Test fun theBanksSmsAndTheAppsNotificationForOneBillAreOne() {
        val first = assertIs<Outcome.Added>(Capture.process(sbi(), emptyList(), now, listOf(bank))).entry
        val notif = RawMessage(Source.NOTIFICATION, "com.phonepe.app", "₹48210.35 paid to CRED Club", CapturedAt(t0 + 1.minutes, ist))
        assertIs<Outcome.Duplicate>(Capture.process(notif, listOf(first), now, listOf(bank)))
    }
}
