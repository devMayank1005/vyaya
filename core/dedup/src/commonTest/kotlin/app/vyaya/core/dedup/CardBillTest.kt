package app.vyaya.core.dedup

import app.vyaya.core.model.Account
import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntityId
import app.vyaya.core.model.Entry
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
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A credit card's bill, paid from the bank (the user's sample: SBI "trf to CRED Club", 2026-12-02), moves money to the
 * card: a transfer, not spending, so the card's own spends aren't counted twice (the user's choice, 2026-12-02). The card
 * is asked the first time (never guessed); an answer is remembered for later bills. Messages are synthetic.
 */
class CardBillTest {

    private val ist = TimeZone.of("Asia/Kolkata")
    private val t0 = Instant.parse("2026-10-14T06:00:00Z")
    private val now = Instant.parse("2026-10-14T07:00:00Z")
    private val epoch = Instant.fromEpochSeconds(0)

    private fun sbi(payee: String = "CRED Club", ref: String = "162800000002", at: Instant = t0) = RawMessage(Source.SMS, "JD-SBIUPI-S",
        "Dear UPI user A/C X5783 debited by 48210.35 on date 14Oct26 trf to $payee Refno $ref If not u? call-1800111109 for other services-18001234-SBI",
        CapturedAt(at, ist))

    /** The card's own SMS that the bill reached it, with or without the UPI reference. */
    private fun cardCredit(ref: String? = "162800000002", at: Instant = t0, amount: String = "48,210.35") = RawMessage(Source.SMS, "AX-ICICIB-S",
        "Dear Customer, payment of INR $amount has been credited to your ICICI Bank Credit Card XX7710 on 14-Oct-26." +
            (ref?.let { " UPI Ref $it." } ?: ""),
        CapturedAt(at, ist))

    private fun refund(amount: String = "48210.35", at: Instant = t0 + 1.days) = RawMessage(Source.SMS, "JD-SBIUPI-S",
        "Dear SBI UPI User, ur A/cX5783 credited by Rs$amount on 15Oct26 by CRED Club (Ref no 162800000009)", CapturedAt(at, ist))

    private val bank = Account(EntityId.random(), "SBI", AccountKind.BANK, "5783", epoch, false)
    private val icici = Account(EntityId.random(), "ICICI card", AccountKind.CARD, "7710", epoch, false)
    private val federal = Account(EntityId.random(), "Federal card", AccountKind.CARD, "4880", epoch, false)

    private fun added(o: Outcome) = assertIs<Outcome.Added>(o).entry

    @Test fun theFirstBillIsATransferAndItsCardIsAskedEvenWithOneCard() {
        listOf(listOf(bank), listOf(bank, icici), listOf(bank, icici, federal)).forEach { accounts ->
            val e = added(Capture.process(sbi(), emptyList(), now, accounts))
            assertEquals(EntryType.TRANSFER, e.type)
            assertEquals(bank.id, e.accountId)
            assertNull(e.toAccountId, "never guessed")
            assertFalse(e.countsAsSpending)
            assertEquals(Money(4_821_035), e.amount)
        }
    }

    private fun answered(daysAgo: Int, card: Account?) =
        added(Capture.process(sbi(ref = "1628000001" + daysAgo.toString().padStart(2, '0'), at = t0 - daysAgo.days), emptyList(), now, listOf(bank)))
            .copy(toAccountId = card?.id)

    @Test fun aCardTheUserGaveForThisPayeeInTwoMonthsIsUsed() {
        val e = added(Capture.process(sbi(), emptyList(), now, listOf(bank, icici, federal), cardBills = listOf(answered(30, icici), answered(61, icici))))
        assertEquals(icici.id, e.toAccountId)
    }

    @Test fun aRememberedCardIsNotUsedUnlessItIsSure() {
        val accounts = listOf(bank, icici, federal)
        fun card(vararg bills: Entry) = added(Capture.process(sbi(), emptyList(), now, accounts, cardBills = bills.toList())).toAccountId
        // One answer: two cards' bills in one month can't be told apart yet (card-bill SIM-001).
        assertNull(card(answered(30, icici)))
        // Both in one month.
        assertNull(card(answered(30, icici), answered(31, icici)))
        // Bills to two cards, or to a card not in Vyaya, or not answered yet.
        assertNull(card(answered(30, icici), answered(61, federal)))
        assertNull(card(answered(30, icici), answered(61, icici), answered(45, null)))
        // The card is gone.
        assertNull(added(Capture.process(sbi(), emptyList(), now, listOf(bank, icici.copy(deleted = true)),
            cardBills = listOf(answered(30, icici), answered(61, icici)))).toAccountId)
        // Another payee's bills.
        assertNull(card(answered(30, icici).copy(payee = "HDFC Credit Card"), answered(61, icici).copy(payee = "HDFC Credit Card")))
        // Long ago.
        assertNull(card(answered(120, icici), answered(150, icici)))
    }

    @Test fun anOrdinaryPaymentStaysSpending() {
        assertEquals(EntryType.EXPENSE, added(Capture.process(sbi(payee = "ZOMATO"), emptyList(), now, listOf(bank, icici))).type)
        // CRED's own notification for paying someone else through CRED UPI names that payee.
        val viaCred = RawMessage(Source.NOTIFICATION, "com.dreamplug.androidapp", "₹650 paid to Airtel via CRED UPI", CapturedAt(t0, ist))
        assertEquals(EntryType.EXPENSE, added(Capture.process(viaCred, emptyList(), now)).type)
    }

    @Test fun cardBillPayees() {
        listOf("CRED Club", "CRED", "cred.club@axisb", "CREDCLUB", "HDFC Credit Card", "Credit card bill payment", "ICICI CC Bill")
            .forEach { assertTrue(CardBill.isCardBillPayee(it), it) }
        listOf("Credence Pharma", "Incredible Store", "Credited", "Airtel", "Card Shop", "Cred Avenue Pvt")
            .forEach { assertFalse(CardBill.isCardBillPayee(it), it) }
    }

    @Test fun theSameBillReadAgainIsNotDoubled() {
        val first = added(Capture.process(sbi(), emptyList(), now, listOf(bank)))
        assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(first), now, listOf(bank)))
    }

    @Test fun aBillAlreadyLoggedAsSpendingBeforeThisChangeIsNotLoggedAgain() {
        val old = added(Capture.process(sbi(), emptyList(), now)).copy(type = EntryType.EXPENSE, toAccountId = null)
        assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(old), now, listOf(bank)))
    }

    @Test fun theBanksSmsAndTheAppsNotificationForOneBillAreOne() {
        val first = added(Capture.process(sbi(), emptyList(), now, listOf(bank)))
        val notif = RawMessage(Source.NOTIFICATION, "com.phonepe.app", "₹48210.35 paid to CRED Club", CapturedAt(t0 + 1.minutes, ist))
        assertIs<Outcome.Duplicate>(Capture.process(notif, listOf(first), now, listOf(bank)))
    }

    // --- DATA-001: the card's own SMS that the bill reached it -------------------------------------------------------

    @Test fun data001_theCardsSmsIsAPaymentIntoTheCardNeverIncome() {
        // Its wording: a payment into a credit card (not a refund).
        listOf(listOf(bank, icici), listOf(bank)).forEach { accounts ->
            listOf<String?>("162800000002", null).forEach { ref ->
                val e = added(Capture.process(cardCredit(ref = ref), emptyList(), now, accounts))
                assertEquals(EntryType.TRANSFER, e.type)
                assertFalse(e.countsAsIncome)
                assertNull(e.accountId)
                assertEquals(if (icici in accounts) icici.id else null, e.toAccountId)
            }
        }
    }

    @Test fun data001_aCreditInWordingNotKnownWithTheBillsReferenceIsTheBill() {
        // The card's SMS may be worded in a way the card-payment match doesn't know; its reference and amount still say it's the bill.
        val odd = RawMessage(Source.SMS, "AX-ICICIB-S", "INR 48,210.35 credited to ICICI Bank Card XX7710 on 14-Oct-26. UPI Ref 162800000002.", CapturedAt(t0 - 5.minutes, ist))
        listOf(listOf(bank, icici), listOf(bank)).forEach { accounts ->
            val credit = added(Capture.process(odd, emptyList(), now, accounts))
            assertEquals(EntryType.INCOME, credit.type, "not known as a card payment")
            val dup = assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(credit), now, accounts))
            assertEquals(credit.id, dup.of)
            val bill = dup.update!!
            assertEquals(EntryType.TRANSFER, bill.type)
            assertEquals(bank.id, bill.accountId)
            assertEquals(if (icici in accounts) icici.id else null, bill.toAccountId)
            assertEquals("CRED Club", bill.payee)
            // And in the other order.
            val first = added(Capture.process(sbi(), emptyList(), now, accounts))
            val again = assertIs<Outcome.Duplicate>(Capture.process(odd.copy(receivedAt = CapturedAt(t0 + 5.minutes, ist)), listOf(first), now, accounts))
            assertEquals(first.id, again.of)
        }
    }

    @Test fun data001_cardPaymentWording() {
        fun type(sender: String, text: String) = added(Capture.process(RawMessage(Source.SMS, sender, text, CapturedAt(t0, ist)), emptyList(), now, listOf(bank, icici))).type
        listOf(
            "Payment of Rs. 4,000.00 received towards your ICICI Bank Credit Card XX7710 on 14-Oct-26. Thank you.",
            "We have received payment of Rs.4,000.00 towards your ICICI Bank Credit Card ending 7710 on 14/10/26.",
        ).forEach { assertEquals(EntryType.TRANSFER, type("AX-ICICIB-S", it), it) }
        // A salary whose SMS ends with a card promotion stays income.
        listOf(
            "Rs 50,000.00 credited to your A/c XX5783 on 14Oct26 by NEFT salary payment. Pay your ICICI credit card dues on iMobile.",
            "Your A/c X5783 is credited by Rs.50,000.00 on 14Oct26 (salary payment). Get a credit card today!",
        ).forEach { assertEquals(EntryType.INCOME, type("JD-SBIUPI-S", it), it) }
    }

    @Test fun data001_aRefundToTheCardStaysIncome() {
        val refundToCard = RawMessage(Source.SMS, "AX-ICICIB-S",
            "Refund of INR 1,280.00 from THE GARDEN has been credited to your ICICI Bank Credit Card XX7710 on 14-Oct-26.", CapturedAt(t0, ist))
        assertEquals(EntryType.INCOME, added(Capture.process(refundToCard, emptyList(), now, listOf(bank, icici))).type)
    }

    @Test fun data001_theCardsSmsFirstThenTheBankAreOneBill() {
        listOf(listOf(bank, icici, federal), listOf(bank)).forEach { accounts ->
            listOf<String?>("162800000002", null).forEach { ref ->
                val credit = added(Capture.process(cardCredit(ref = ref, at = t0 - 5.minutes), emptyList(), now, accounts))
                val dup = assertIs<Outcome.Duplicate>(Capture.process(sbi(), listOf(credit), now, accounts))
                assertEquals(credit.id, dup.of)
                val bill = dup.update!!
                assertEquals(EntryType.TRANSFER, bill.type)
                assertEquals(accounts.firstOrNull { it.kind == AccountKind.BANK }?.id, bill.accountId, "the bank's SMS gives the account")
                assertEquals(if (icici in accounts) icici.id else null, bill.toAccountId, "the card's SMS says which card")
                assertEquals("CRED Club", bill.payee)
                assertEquals("162800000002", bill.upiRef)
            }
        }
    }

    @Test fun data001_theBankFirstThenTheCardsSmsFillsInTheCard() {
        listOf<String?>("162800000002", null).forEach { ref ->
            val bill = added(Capture.process(sbi(), emptyList(), now, listOf(bank, icici, federal)))
            val dup = assertIs<Outcome.Duplicate>(Capture.process(cardCredit(ref = ref, at = t0 + 2.hours), listOf(bill), now, listOf(bank, icici, federal)))
            assertEquals(bill.id, dup.of)
            assertEquals(icici.id, dup.update?.toAccountId)
            assertEquals(EntryType.TRANSFER, dup.update?.type)
        }
    }

    @Test fun data001_withoutReferenceTheCardsSmsIsTheBillOnlyWhenClose() {
        val bill = added(Capture.process(sbi(), emptyList(), now, listOf(bank, icici)))
        // Days later: another payment into the card.
        assertIs<Outcome.Added>(Capture.process(cardCredit(ref = null, at = t0 + 4.days), listOf(bill), now, listOf(bank, icici)))
        // Another amount.
        assertIs<Outcome.Added>(Capture.process(cardCredit(ref = null, amount = "5,000.00"), listOf(bill), now, listOf(bank, icici)))
        // Another reference.
        assertIs<Outcome.Added>(Capture.process(cardCredit(ref = "162800000099"), listOf(bill), now, listOf(bank, icici)))
    }

    @Test fun data001_anUndoneIncomeDoesNotSwallowTheBill() {
        val income = added(Capture.process(cardCredit(), emptyList(), now, listOf(bank, icici))).copy(type = EntryType.INCOME, deleted = true)
        assertEquals(EntryType.TRANSFER, added(Capture.process(sbi(), listOf(income), now, listOf(bank, icici))).type)
    }

    // --- DATA-002: a failed bill's money back ------------------------------------------------------------------------

    @Test fun data002_aBillsMoneyBackIsATransferBackNotIncome() {
        val bill = added(Capture.process(sbi(), emptyList(), now, listOf(bank, icici))).copy(toAccountId = icici.id)
        val back = added(Capture.process(refund(), listOf(bill), now, listOf(bank, icici)))
        assertEquals(EntryType.TRANSFER, back.type)
        assertFalse(back.countsAsIncome)
        assertEquals(bill.id, back.linkedEntryId)
        assertEquals(icici.id, back.accountId)
        assertEquals(bank.id, back.toAccountId)
    }

    @Test fun data002_moneyFromCredWithoutAMatchingBillStaysIncome() {
        val bill = added(Capture.process(sbi(), emptyList(), now, listOf(bank)))
        // Cashback: another amount.
        assertEquals(EntryType.INCOME, added(Capture.process(refund(amount = "25.00"), listOf(bill), now, listOf(bank))).type)
        // Weeks later.
        assertEquals(EntryType.INCOME, added(Capture.process(refund(at = t0 + 10.days), listOf(bill), now, listOf(bank))).type)
        // A bill that was undone.
        assertEquals(EntryType.INCOME, added(Capture.process(refund(), listOf(bill.markDeleted(now)), now, listOf(bank))).type)
    }

    @Test fun data002_aBillIsGivenBackOnlyOnce() {
        val bill = added(Capture.process(sbi(), emptyList(), now, listOf(bank)))
        val back = added(Capture.process(refund(), listOf(bill), now, listOf(bank)))
        val again = refund(at = t0 + 2.days).copy(text = "Dear SBI UPI User, ur A/cX5783 credited by Rs48210.35 on 16Oct26 by CRED Club (Ref no 162800000010)")
        assertEquals(EntryType.INCOME, added(Capture.process(again, listOf<Entry>(bill, back), now, listOf(bank))).type)
    }
}
