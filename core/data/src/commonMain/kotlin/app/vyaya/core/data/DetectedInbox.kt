package app.vyaya.core.data

import app.vyaya.core.backup.RecordLines
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.vyaya.core.dedup.Capture
import app.vyaya.core.dedup.Outcome
import app.vyaya.core.model.Entry
import app.vyaya.core.model.EntityId
import app.vyaya.core.engine.Recurring
import app.vyaya.core.engine.Balances
import app.vyaya.core.engine.Repayments
import app.vyaya.core.backup.Snapshot
import app.vyaya.core.model.LedgerDirection
import app.vyaya.core.model.LedgerEntry
import app.vyaya.core.model.Sha256
import app.vyaya.core.parser.RawMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** ADDED: saved by itself (edit or undo). REVIEW: saved only when confirmed. TRANSFER: an added item that became a transfer. */
/**
 * ADDED, REVIEW, TRANSFER: what capture did with a message. BILL: a recurring bill whose month may have been paid by a
 * payment in another category ("Is this your Rent?", branch review 2026-11-18 #3): [DetectedItem.entry] is the rule's
 * entry not yet made, [DetectedItem.possibleDuplicateOf] the payment.
 */
/**
 * REPAY: money in that could be a friend paying back what they owe (split-bills report #2): [DetectedItem.entry] is the
 * income, [DetectedItem.possibleDuplicateOf] the person.
 */
/**
 * CARD_BILL: a credit card's bill paid from the bank, added as a transfer (not spending), whose card Vyaya couldn't tell
 * (no card account, or several): the user picks it, or says it was spending after all (the user's choice, 2026-12-02).
 */
enum class DetectedKind { ADDED, REVIEW, TRANSFER, BILL, REPAY, CARD_BILL }

/** What confirming a review item did. */
enum class ConfirmResult { ADDED, ALREADY_ADDED, NOT_OPEN }

/** An open inbox item: [entry] was added by itself ([DetectedKind.ADDED]) or waits for the user ([DetectedKind.REVIEW]). */
data class DetectedItem(val id: String, val kind: DetectedKind, val entry: Entry, val reason: String?, val possibleDuplicateOf: String?)

/**
 * The Detected inbox (plan step 3; the user's choice: detected payments are added automatically, then listed here to edit
 * or undo). Review items become entries only when confirmed.
 */
class DetectedInbox(private val db: VyayaDatabase) {

    private val entries = EntryStore(db)

    /** Notes what capture did with [message]: added and review outcomes become inbox items, once per message. */
    suspend fun record(message: RawMessage, outcome: Outcome) {
        val (kind, entry, reason, duplicate) = when (outcome) {
            is Outcome.Added -> Quad(if (isOpenCardBill(outcome.entry)) DetectedKind.CARD_BILL else DetectedKind.ADDED, outcome.entry, null, null)
            is Outcome.Review -> Quad(DetectedKind.REVIEW, outcome.draft, outcome.reason?.name, outcome.possibleDuplicateOf?.value)
            // DATA-005: the first side's item now shows the transfer.
            is Outcome.Transfer -> return db.detected().updateEntry(outcome.entry.id.value, DetectedKind.TRANSFER.name, RecordLines.entry(outcome.entry))
            // Merchant memory report #1: the item shows what a later message for the same payment filled in.
            is Outcome.Duplicate -> return outcome.update?.let { u ->
                db.detected().updateLine(u.id.value, RecordLines.entry(u))
                // Card-bill DATA-001: the card's own SMS gave the bill's card: the question is answered.
                if (u.type == app.vyaya.core.model.EntryType.TRANSFER && u.toAccountId != null) db.detected().settleFor(u.id.value, DetectedKind.CARD_BILL.name)
            } ?: Unit
            else -> return
        }
        db.detected().add(DetectedRow(idOf(message), kind.name, "OPEN", RecordLines.entry(entry), reason, duplicate,
            message.receivedAt.instant.toEpochMilliseconds(), entry.id.value))
    }

    /** Open items, newest first. A row that can't be read is skipped, not fatal (FLAW-010). */
    suspend fun items(): List<DetectedItem> = db.detected().open().mapNotNull(::itemOf)

    /** [items], again each time they change (a payment captured while the screen is open). */
    fun changes(): Flow<List<DetectedItem>> = db.detected().watchOpen().map { rows -> rows.mapNotNull(::itemOf) }

    private fun itemOf(row: DetectedRow): DetectedItem? {
        val entry = RecordLines.entryOf(row.entryLine) ?: return null
        val kind = DetectedKind.entries.firstOrNull { it.name == row.kind } ?: return null
        return DetectedItem(row.id, kind, entry, row.reason, row.possibleDuplicateOf)
    }

    /** An added payment the user didn't make: soft-deleted, so the SMS import won't bring it back. A transfer isn't undone. */
    suspend fun undo(id: String, now: Instant) {
        val item = open(id, DetectedKind.ADDED) ?: open(id, DetectedKind.CARD_BILL) ?: return
        entries.byId(item.entry.id)?.let { entries.save(listOf(it.markDeleted(now))) }
        db.detected().setStatus(id, "UNDONE")
    }

    /**
     * A review item the user confirms: it becomes an entry. Review 2026-11-06 #4: unless the same payment was captured
     * since (its bank SMS after an unverified app's notification); then the item closes and nothing is added. Checked
     * and saved in one write transaction, so a capture can't come in between.
     */
    suspend fun confirm(id: String, now: Instant): ConfirmResult = db.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val item = open(id, DetectedKind.REVIEW) ?: return@immediateTransaction ConfirmResult.NOT_OPEN
            val draft = item.entry
            val t = draft.occurredAt.instant
            val nearby = entries.nearOrWithRef(t - LOOK_AROUND, t + LOOK_AROUND, listOfNotNull(draft.upiRef))
            if (Capture.capturedCopyOf(draft, nearby) != null) {
                db.detected().setStatus(id, "DUPLICATE")
                ConfirmResult.ALREADY_ADDED
            } else {
                entries.save(listOf(draft.copy(updatedAt = now)))
                db.detected().setStatus(id, "CONFIRMED")
                ConfirmResult.ADDED
            }
        }
    }

    /** Called by app open, in its transaction: asks once (the row's id is the bill month's), however often the app opens. */
    internal suspend fun askBill(draft: Entry, payment: Entry) {
        db.detected().add(DetectedRow("bill:${draft.id.value}", DetectedKind.BILL.name, "OPEN", RecordLines.entry(draft), null,
            payment.id.value, payment.occurredAt.instant.toEpochMilliseconds(), draft.id.value))
    }

    /** Called by capture, in its transaction, for income it added: asks once if a friend who owes that much sent it. */
    internal suspend fun askRepayment(income: Entry) {
        val records = SnapshotStore(db).peopleInTransaction()
        val person = Repayments.from(income.payee, income.amount, records.people, Balances.of(records.ledger)) ?: return
        // The reason holds the person's name, for the question; possibleDuplicateOf their id.
        db.detected().add(DetectedRow("repay:${income.id.value}", DetectedKind.REPAY.name, "OPEN", RecordLines.entry(income), person.name,
            person.id.value, income.occurredAt.instant.toEpochMilliseconds(), income.id.value))
    }

    /**
     * "Yes, Rahul paid me back": a pay-back in People, and the income is taken out (soft-deleted, so the SMS import won't
     * bring it back): it isn't income. When he no longer owes that much (settled meanwhile) or the income is gone, the
     * question just closes. One transaction.
     */
    suspend fun confirmRepayment(id: String, now: Instant) = db.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val item = open(id, DetectedKind.REPAY) ?: return@immediateTransaction
            // Still income: one made a transfer or an expense since isn't deleted by a "yes".
            val income = entries.byId(item.entry.id)?.takeIf { !it.deleted && it.type == app.vyaya.core.model.EntryType.INCOME }
            val person = item.possibleDuplicateOf?.let(EntityId::parse)
            val owed = person?.let { Balances.of(SnapshotStore(db).peopleInTransaction().ledger).of(it).paise } ?: 0L
            if (income == null || person == null || owed < income.amount.paise) {
                return@immediateTransaction db.detected().setStatus(id, "SETTLED")
            }
            val back = LedgerEntry(EntityId.random(), person, LedgerDirection.BORROWED, income.amount,
                income.occurredAt.localDate, "Paid back", false, now, false)
            db.records().upsert(SnapshotStore.recordRows(Snapshot.empty().copy(ledger = listOf(back))))
            entries.save(listOf(income.markDeleted(now)))
            db.detected().setStatus(id, "CONFIRMED")
        }
    }

    /** "No, it's income": it stays as it is. */
    suspend fun denyRepayment(id: String) {
        open(id, DetectedKind.REPAY) ?: return
        db.detected().setStatus(id, "DISMISSED")
    }

    /** "Yes, it's my Rent": the payment stands for the bill's month (as automatic linking does). One transaction. */
    suspend fun confirmBill(id: String, now: Instant) = db.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val item = open(id, DetectedKind.BILL) ?: return@immediateTransaction
            if (settled(item)) return@immediateTransaction db.detected().setStatus(id, "SETTLED")
            val payment = item.possibleDuplicateOf?.let { entries.byId(EntityId.parse(it) ?: return@let null) }
            if (payment == null || payment.deleted) entries.save(listOf(item.entry.copy(updatedAt = now))) // the payment is gone: the bill as usual
            else entries.save(Recurring.linked(item.entry, payment, now))
            db.detected().setStatus(id, "CONFIRMED")
        }
    }

    /** "No, a different payment": the bill's entry is made as usual. */
    suspend fun denyBill(id: String, now: Instant) = db.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val item = open(id, DetectedKind.BILL) ?: return@immediateTransaction
            if (settled(item)) return@immediateTransaction db.detected().setStatus(id, "SETTLED")
            entries.save(listOf(item.entry.copy(updatedAt = now)))
            db.detected().setStatus(id, "DISMISSED")
        }
    }

    /** The bill's month already has its key (linked by the app meanwhile, or answered): answering again must not double it. */
    private suspend fun settled(item: DetectedItem): Boolean = entries.byId(item.entry.id) != null

    /** Called by app open, in its transaction: questions whose month got settled meanwhile close (branch review #3). */
    internal suspend fun closeSettledBills() {
        db.detected().open().filter { it.kind == DetectedKind.BILL.name }.forEach { row ->
            itemOf(row)?.takeIf { settled(it) }?.let { db.detected().setStatus(row.id, "SETTLED") }
        }
    }

    /** The card accounts a card bill may have paid, by name. */
    suspend fun cards(): List<app.vyaya.core.model.Account> =
        CatalogStore(db).accounts().filter { it.kind == app.vyaya.core.model.AccountKind.CARD }

    /**
     * "It paid this card" ([card]), or "a card not in Vyaya" (null): the transfer keeps its type and gets the card. An
     * account that isn't a current card changes nothing; a bill undone meanwhile stays undone. One transaction.
     */
    suspend fun cardBillPaid(id: String, card: EntityId?, now: Instant) = answerCardBill(id) { found ->
        // A bill saved as spending before card bills were known (FLAW-001) becomes the transfer.
        val bill = if (found.type == app.vyaya.core.model.EntryType.EXPENSE) {
            found.copy(type = app.vyaya.core.model.EntryType.TRANSFER, categoryId = null, splits = emptyList(), updatedAt = now)
        } else found
        if (card == null) return@answerCardBill bill
        // Read in this transaction (not through a second connection), as capture reads accounts.
        val isCard = SnapshotStore(db).captureRecordsInTransaction().accounts
            .any { !it.deleted && it.kind == app.vyaya.core.model.AccountKind.CARD && it.id == card && it.id != bill.accountId }
        if (isCard) bill.copy(toAccountId = card, updatedAt = now) else null
    }

    /** "It was spending": not a card bill after all, so an expense again. */
    suspend fun cardBillWasSpending(id: String, now: Instant) = answerCardBill(id) { bill ->
        bill.copy(type = app.vyaya.core.model.EntryType.EXPENSE, toAccountId = null, updatedAt = now)
    }

    /** [change] gives the bill as answered, or null to leave the question open. */
    private suspend fun answerCardBill(id: String, change: suspend (Entry) -> Entry?) = db.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            // Card-bill FLAW-002: an added bill (its card remembered or given by the card's SMS) can be answered too.
            val item = (open(id, DetectedKind.CARD_BILL) ?: open(id, DetectedKind.ADDED) ?: open(id, DetectedKind.TRANSFER))
                ?.takeIf { it.kind == DetectedKind.CARD_BILL || app.vyaya.core.dedup.CardBill.isCardBill(it.entry) }
                ?: return@immediateTransaction
            val bill = entries.byId(item.entry.id)
            if (bill == null || bill.deleted) return@immediateTransaction db.detected().setStatus(id, "SETTLED")
            val answered = change(bill) ?: return@immediateTransaction
            if (answered != bill) entries.save(listOf(answered))
            db.detected().setStatus(id, "CONFIRMED")
            // Answered from an added item: recorded as asked, so app open's past-bill question (FLAW-001) never asks again.
            if (item.kind != DetectedKind.CARD_BILL && db.detected().countFor(bill.id.value, DetectedKind.CARD_BILL.name) == 0) {
                db.detected().add(DetectedRow("cardbill:${bill.id.value}", DetectedKind.CARD_BILL.name, "CONFIRMED", RecordLines.entry(answered), null, null,
                    answered.occurredAt.instant.toEpochMilliseconds(), bill.id.value))
            }
        }
    }

    /**
     * Card-bill FLAW-001, called by app open in its transaction: a captured card bill of the last months saved as spending
     * (before card bills were known) is asked about once: never again after any answer, or if it was asked before.
     */
    internal suspend fun askPastCardBills(now: Instant) {
        val captured = setOf(app.vyaya.core.model.EntrySource.SMS, app.vyaya.core.model.EntrySource.NOTIFICATION,
            app.vyaya.core.model.EntrySource.SCREENSHOT, app.vyaya.core.model.EntrySource.SHORTCUT)
        entries.cardBillExpensesSince(now - PAST_CARD_BILLS).filter { it.source in captured && it.splits.isEmpty() }.forEach { e ->
            if (db.detected().countFor(e.id.value, DetectedKind.CARD_BILL.name) > 0) return@forEach
            db.detected().add(DetectedRow("cardbill:${e.id.value}", DetectedKind.CARD_BILL.name, "OPEN", RecordLines.entry(e), null, null,
                e.occurredAt.instant.toEpochMilliseconds(), e.id.value))
        }
    }

    /** A review item the user says isn't a payment of theirs; it stays dismissed when the message is read again. */
    suspend fun dismiss(id: String) {
        open(id, DetectedKind.REVIEW) ?: return
        db.detected().setStatus(id, "DISMISSED")
    }

    private suspend fun open(id: String, kind: DetectedKind): DetectedItem? =
        db.detected().byId(id)?.takeIf { it.status == "OPEN" }?.let(::itemOf)?.takeIf { it.kind == kind }

    private data class Quad(val kind: DetectedKind, val entry: Entry, val reason: String?, val duplicate: String?)

    companion object {
        private fun isOpenCardBill(e: Entry) = e.type == app.vyaya.core.model.EntryType.TRANSFER && e.toAccountId == null &&
            e.payee?.let(app.vyaya.core.dedup.CardBill::isCardBillPayee) == true

        /** How far back bills saved as spending are asked about: about six months. */
        private val PAST_CARD_BILLS = 183.days

        /** As far as capture looks around a message (CaptureStore). */
        private val LOOK_AROUND = 6.days

        /** The same message (sender, text, time) always gives the same id. */
        fun idOf(m: RawMessage): String =
            Sha256().apply { update("${m.source}|${m.sender}|${m.receivedAt.instant.toEpochMilliseconds()}|${m.text}") }.hexDigest().take(32)
    }
}
