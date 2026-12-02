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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** A card bill whose card Vyaya can't tell is asked about in Detected: which card it paid (the user's choice, 2026-12-02). */
class CardBillInboxTest {

    private val ist = TimeZone.of("Asia/Kolkata")
    private val t0 = Instant.parse("2026-10-14T06:00:00Z")
    private val bill = RawMessage(Source.SMS, "JD-SBIUPI-S",
        "Dear UPI user A/C X5783 debited by 48210.35 on date 14Oct26 trf to CRED Club Refno 162800000002 If not u? call-1800111109 for other services-18001234-SBI",
        CapturedAt(t0, ist))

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

    @Test fun withOneCardNothingIsAsked() = runTest {
        val db = inMemoryDatabase()
        val icici = card(CatalogStore(db), "ICICI card", "7710")
        val inbox = DetectedInbox(db)
        CaptureStore(db, inbox).process(bill, t0)
        val item = inbox.items().single()
        assertEquals(DetectedKind.ADDED, item.kind)
        assertEquals(icici.id, item.entry.toAccountId)
        db.close()
    }
}
