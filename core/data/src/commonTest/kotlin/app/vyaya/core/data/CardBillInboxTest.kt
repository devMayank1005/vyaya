package app.vyaya.core.data

import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntryType
import app.vyaya.core.parser.RawMessage
import app.vyaya.core.parser.Source
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** A card bill whose card Vyaya can't tell is asked about in Detected: which card it paid (the user's choice, 2026-12-02). */
class CardBillInboxTest {

    private val ist = TimeZone.of("Asia/Kolkata")
    private val t0 = Instant.parse("2026-10-14T06:00:00Z")
    private val bill = RawMessage(Source.SMS, "JD-SBIUPI-S",
        "Dear UPI user A/C X5783 debited by 48210.35 on date 14Oct26 trf to CRED Club Refno 162800000002 If not u? call-1800111109 for other services-18001234-SBI",
        CapturedAt(t0, ist))

    private fun sms(text: String, at: Instant) = RawMessage(Source.SMS, "JD-SBIUPI-S", text, CapturedAt(at, ist))
    private fun cardCredit(at: Instant) = RawMessage(Source.SMS, "AX-ICICIB-S",
        "Dear Customer, payment of INR 48,210.35 has been credited to your ICICI Bank Credit Card XX7710 on 14-Oct-26.", CapturedAt(at, ist))

    private suspend fun card(catalog: CatalogStore, name: String, mask: String) =
        (catalog.addAccount(name, AccountKind.CARD, mask, t0) as CatalogResult.Saved).item

    @Test fun withTwoCardsTheUserPicksTheCard() = runTest {
        val db = inMemoryDatabase()
        val catalog = CatalogStore(db)
        val icici = card(catalog, "ICICI card", "7710")
        card(catalog, "Federal card", "4880")
        catalog.addAccount("Savings", AccountKind.BANK, "5783", t0)
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)

        val ask = inbox.items().single()
        assertEquals(DetectedKind.CARD_BILL, ask.kind)
        assertEquals(EntryType.TRANSFER, EntryStore(db).byId(ask.entry.id)!!.type, "saved as a transfer before it's answered")
        assertEquals(listOf("Federal card", "ICICI card"), inbox.cards().map { it.name })

        inbox.cardBillPaid(ask.id, icici.id, t0 + 1.minutes)
        val e = EntryStore(db).byId(ask.entry.id)!!
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(icici.id, e.toAccountId)
        assertEquals(emptyList(), inbox.items())
        db.close()
    }

    @Test fun aCardNotInVyayaLeavesTheTransferAsItIs() = runTest {
        val db = inMemoryDatabase()
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val ask = inbox.items().single()
        assertEquals(DetectedKind.CARD_BILL, ask.kind)
        inbox.cardBillPaid(ask.id, null, t0 + 1.minutes)
        val e = EntryStore(db).byId(ask.entry.id)!!
        assertEquals(EntryType.TRANSFER, e.type)
        assertNull(e.toAccountId)
        assertEquals(emptyList(), inbox.items())
        db.close()
    }

    @Test fun itWasSpendingAfterAll() = runTest {
        val db = inMemoryDatabase()
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val ask = inbox.items().single()
        inbox.cardBillWasSpending(ask.id, t0 + 1.minutes)
        val e = EntryStore(db).byId(ask.entry.id)!!
        assertEquals(EntryType.EXPENSE, e.type)
        assertNull(e.toAccountId)
        assertEquals(emptyList(), inbox.items())
        db.close()
    }

    @Test fun anAccountThatIsNotACardIsNotTaken() = runTest {
        val db = inMemoryDatabase()
        val catalog = CatalogStore(db)
        val savings = (catalog.addAccount("Savings", AccountKind.BANK, "9999", t0) as CatalogResult.Saved).item
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val ask = inbox.items().single()
        inbox.cardBillPaid(ask.id, savings.id, t0 + 1.minutes)
        assertNull(EntryStore(db).byId(ask.entry.id)!!.toAccountId)
        assertEquals(DetectedKind.CARD_BILL, inbox.items().single().kind, "still asked")
        db.close()
    }

    @Test fun theBillCanBeUndoneAndAnAnswerAfterThatChangesNothing() = runTest {
        val db = inMemoryDatabase()
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val ask = inbox.items().single()
        inbox.undo(ask.id, t0 + 1.minutes)
        assertTrue(EntryStore(db).byId(ask.entry.id)!!.deleted)
        inbox.cardBillWasSpending(ask.id, t0 + 2.minutes)
        assertTrue(EntryStore(db).byId(ask.entry.id)!!.deleted)
        db.close()
    }

    private fun billOn(day: Int, at: Instant) =
        sms(bill.text.replace("162800000002", "1628000000" + day.toString().padStart(2, '0')).replace("14Oct26", day.toString().padStart(2, '0') + "Oct26"), at)

    @Test fun withOneCardTheFirstBillsAreAskedAndTheAnswerIsRememberedFromTheThirdMonth() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        val inbox = DetectedInbox(db)
        for (month in 0..1) {
            val at = t0 + (month * 30).days
            CaptureStore(db, inbox).process(billOn(10 + month, at), at)
            val ask = inbox.items().single()
            assertEquals(DetectedKind.CARD_BILL, ask.kind, "never guessed, even with one card")
            assertNull(ask.entry.toAccountId)
            inbox.cardBillPaid(ask.id, icici.id, at + 1.minutes)
        }
        // Two months' bills went to this card (outside capture's few-day window): it's used, and nothing is asked.
        CaptureStore(db, inbox).process(billOn(20, t0 + 60.days), t0 + 60.days)
        val next = inbox.items().single()
        assertEquals(DetectedKind.ADDED, next.kind)
        assertEquals(icici.id, next.entry.toAccountId)
        assertEquals(EntryType.TRANSFER, next.entry.type)
        db.close()
    }

    @Test fun theCardsOwnSmsAnswersTheQuestion() = runTest {
        val db = inMemoryDatabase()
        val catalog = CatalogStore(db)
        val icici = card(catalog, "ICICI card", "7710")
        card(catalog, "Federal card", "4880")
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        assertEquals(DetectedKind.CARD_BILL, inbox.items().single().kind)
        CaptureStore(db, inbox).process(cardCredit(t0 + 2.hours), t0 + 2.hours)
        assertEquals(0, inbox.items().count { it.kind == DetectedKind.CARD_BILL }, "the question closes")
        val e = EntryStore(db).all().single()
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(icici.id, e.toAccountId)
        db.close()
    }

    @Test fun theCardsSmsFirstThenTheBankIsOneTransferToThatCard() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(cardCredit(t0 - 5.minutes), t0)
        CaptureStore(db, inbox).process(bill, t0)
        val e = EntryStore(db).all().single()
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(icici.id, e.toAccountId)
        assertEquals("CRED Club", e.payee)
        db.close()
    }

    @Test fun aRememberedBillCanStillBeCalledSpending() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        val inbox = DetectedInbox(db)
        for (month in 0..1) {
            val at = t0 + (month * 30).days
            CaptureStore(db, inbox).process(billOn(10 + month, at), at)
            inbox.cardBillPaid(inbox.items().single().id, icici.id, at + 1.minutes)
        }
        CaptureStore(db, inbox).process(billOn(20, t0 + 60.days), t0 + 60.days)
        val added = inbox.items().single()
        assertEquals(icici.id, added.entry.toAccountId)
        inbox.cardBillWasSpending(added.id, t0 + 61.days)
        assertEquals(EntryType.EXPENSE, EntryStore(db).byId(added.entry.id)!!.type)
        // The answer is final: app open doesn't ask about it as a past bill.
        AppOpen(db).run(t0 + 62.days)
        assertEquals(emptyList(), inbox.items().filter { it.kind == DetectedKind.CARD_BILL })
        db.close()
    }

    @Test fun theCardsSmsAloneIsAPaymentIntoTheCardNotIncome() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        CaptureStore(db, DetectedInbox(db)).process(cardCredit(t0), t0)
        val e = EntryStore(db).all().single()
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(icici.id, e.toAccountId)
        db.close()
    }

    // --- FLAW-001: bills saved as spending before this update are asked about once ---------------------------------

    @Test fun flaw001_aBillSavedAsSpendingBeforeIsAskedOnceAtAppOpen() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val item = inbox.items().single()
        // As an older version saved it: spending, with no question.
        val old = EntryStore(db).byId(item.entry.id)!!.copy(type = EntryType.EXPENSE)
        db.detected().setStatus(item.id, "CLOSED")
        db.close()
        val db2 = inMemoryDatabase()
        CatalogStore(db2).let { c -> c.addAccount("ICICI card", AccountKind.CARD, "7710", t0) }
        val card2 = CatalogStore(db2).accounts().single()
        EntryStore(db2).save(listOf(old))
        val inbox2 = DetectedInbox(db2)
        AppOpen(db2).run(t0 + 10.days)
        val ask = inbox2.items().single()
        assertEquals(DetectedKind.CARD_BILL, ask.kind)
        inbox2.cardBillPaid(ask.id, card2.id, t0 + 10.days)
        val e = EntryStore(db2).byId(old.id)!!
        assertEquals(EntryType.TRANSFER, e.type)
        assertEquals(card2.id, e.toAccountId)
        AppOpen(db2).run(t0 + 11.days)
        assertEquals(emptyList(), inbox2.items(), "asked once")
        assertTrue(icici.id != card2.id)
        db2.close()
    }

    @Test fun flaw001_spendingStaysSpendingAndIsNotAskedAgain() = runTest {
        val db = inMemoryDatabase()
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        inbox.cardBillWasSpending(inbox.items().single().id, t0 + 1.minutes)
        AppOpen(db).run(t0 + 2.days)
        AppOpen(db).run(t0 + 3.days)
        assertEquals(emptyList(), inbox.items(), "the user already said it was spending")
        assertEquals(EntryType.EXPENSE, EntryStore(db).all().single().type)
        db.close()
    }
}
