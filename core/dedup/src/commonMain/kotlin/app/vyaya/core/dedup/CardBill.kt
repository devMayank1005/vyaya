package app.vyaya.core.dedup

import app.vyaya.core.model.Account
import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.EntityId
import app.vyaya.core.model.Entry
import app.vyaya.core.model.EntrySource
import app.vyaya.core.model.EntryType
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * A credit card's bill paid from a bank account (the user's sample: SBI "trf to CRED Club", 2026-12-02). The card's own
 * spends are already logged, so paying its bill is money moved to the card, a transfer, not spending again (the user's
 * choice, 2026-12-02).
 * - The card is never guessed (card-bill report DATA-003, FLAW-002): it comes from the card's own SMS that the bill
 *   reached it, or from the card the user gave for this payee's bills in earlier months; otherwise Detected asks.
 * - The card's own SMS is a payment into the card, never income, and is the same payment as the bank's SMS, in either
 *   order (DATA-001). A failed bill's money back is a transfer back, not income (DATA-002).
 */
object CardBill {

    /** CRED (its UPI handle `cred.club@…`) collects card bills; banks name the bill "Credit Card", "CC Bill" or "Card Bill". */
    private val CARD_BILL_WORDS = Regex("""\bcredit\s*card\b|\bcc\s*bill\b|\bcard\s*bill\b""", RegexOption.IGNORE_CASE)
    private val CRED_KEYS = setOf("cred", "credclub")

    /**
     * The card's own SMS that a payment reached it: "payment of INR … credited to your … Credit Card", "Payment of Rs …
     * received towards your … Credit Card", "We have received payment of Rs … towards your … Credit Card": one clause that
     * says a payment reached *your* card (a salary SMS ending "Pay your credit card dues…" isn't one). Bounded, so no
     * backtracking blow-up on long text. A refund, cashback or reversal to the card is money back, so it stays income.
     */
    private val CARD_PAYMENT_WORDS = Regex(
        """\bpayment\b.{0,80}?\b(?:credited|received)\b.{0,20}?\b(?:to|towards|for|on|in)\s+your\b.{0,40}?\b(?:credit\s*card|onecard)\b""" +
            """|\breceived\s+(?:a\s+|your\s+)?payment\b.{0,60}?\b(?:to|towards|for|on|in)\s+your\b.{0,40}?\b(?:credit\s*card|onecard)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NOT_A_PAYMENT = Regex("""\brefund|\bcash\s*back|\brevers""", RegexOption.IGNORE_CASE)

    /** What the card's own SMS is called until the bank's SMS names the bill's payee. */
    const val CARD_PAYMENT = "Card payment"

    /** The card's SMS comes within hours of the bank's; a few days covers slow issuers and weekends. */
    private val CARD_PAYMENT_NEARBY = 3.days

    /** A failed bill's money comes back within days. */
    private val MONEY_BACK_WITHIN = 7.days

    /** A bill's card is remembered from this payee's bills of about the last three months... */
    val REMEMBER_FROM = 100.days

    /** ...when two of them, a month apart, went to that card: two cards' bills paid in one month can't be told apart. */
    private val MONTHS_APART = 20.days

    private val CAPTURED = setOf(EntrySource.SMS, EntrySource.NOTIFICATION, EntrySource.SCREENSHOT, EntrySource.SHORTCUT)

    fun isCardBillPayee(payee: String): Boolean = Capture.payeeKey(payee) in CRED_KEYS || CARD_BILL_WORDS.containsMatchIn(payee)

    /** A bill paid to a card (not its money back). */
    fun isCardBill(e: Entry): Boolean = e.type == EntryType.TRANSFER && e.linkedEntryId == null && e.payee?.let(::isCardBillPayee) == true

    /** The card's own SMS of a payment into it, not yet met by the bank's SMS for it. */
    fun isCardPayment(e: Entry): Boolean = e.type == EntryType.TRANSFER && e.linkedEntryId == null && e.payee == CARD_PAYMENT

    /**
     * [e] as a card bill transfer when it pays one; otherwise [e] unchanged. The card is the one this payee's bills of
     * the last months ([cardBills]) all went to, when two of them were a month apart and it's still a card; otherwise open.
     */
    internal fun asTransfer(e: Entry, accounts: List<Account>, cardBills: List<Entry>): Entry {
        val payee = e.payee
        if (e.type != EntryType.EXPENSE || payee == null || !isCardBillPayee(payee)) return e
        val key = Capture.payeeKey(payee)
        val t = e.occurredAt.instant
        val recent = cardBills.filter { b ->
            !b.deleted && isCardBill(b) && Capture.payeeKey(b.payee!!) == key && (t - b.occurredAt.instant).absoluteValue <= REMEMBER_FROM
        }
        val card = recent.map { it.toAccountId }.distinct().singleOrNull()
            ?.takeIf { id -> id != e.accountId && isCard(id, accounts) }
            ?.takeIf { recent.maxOf { it.occurredAt.instant } - recent.minOf { it.occurredAt.instant } >= MONTHS_APART }
        return e.copy(type = EntryType.TRANSFER, toAccountId = card, categoryId = null, splits = emptyList())
    }

    /** [e], an income, as a payment into a card when the card's SMS says so ([text]); otherwise [e] unchanged. */
    internal fun asCardPayment(e: Entry, text: String, accounts: List<Account>): Entry {
        if (e.type != EntryType.INCOME || !CARD_PAYMENT_WORDS.containsMatchIn(text) || NOT_A_PAYMENT.containsMatchIn(text)) return e
        val card = e.accountId?.takeIf { isCard(it, accounts) }
        return e.copy(type = EntryType.TRANSFER, accountId = null, toAccountId = card, payee = CARD_PAYMENT, categoryId = null, splits = emptyList())
    }

    /**
     * DATA-001: the bank's SMS for a bill and the card's SMS for it are one payment, in either order: the same reference,
     * or (no reference to compare) the same amount within days. Returns the entry already saved and what it becomes: the
     * bill, from the bank's account, to the card the card's SMS gave.
     */
    internal fun sameBill(e: Entry, existing: List<Entry>, accounts: List<Account>, now: Instant): Pair<EntityId, Entry?>? {
        val other: (Entry) -> Boolean = when {
            // A card SMS worded in a way not known as a card payment was saved as income; its reference still ties it to
            // the bill (an undone one stays undone).
            isCardBill(e) -> { x -> isCardPayment(x) || (!x.deleted && isOtherIncome(x) && sameRef(e, x)) }
            isCardPayment(e) -> { x -> isCardBill(x) && !givenBack(x, existing) }
            isOtherIncome(e) -> { x -> isCardBill(x) && !givenBack(x, existing) && sameRef(e, x) }
            else -> return null
        }
        val found = existing.filter { x -> x.source in CAPTURED && other(x) && x.amount == e.amount && samePayment(e, x) }
            .minByOrNull { (it.occurredAt.instant - e.occurredAt.instant).absoluteValue } ?: return null
        val (bill, payment) = if (isCardBill(e)) e to found else found to e
        // The card the payment reached: the card's SMS gave it, or the income was on a card account.
        val card = payment.toAccountId ?: payment.accountId?.takeIf { payment.type == EntryType.INCOME && isCard(it, accounts) }
        val merged = found.copy(
            type = EntryType.TRANSFER, accountId = bill.accountId, // the bank's account; the payment's is the card's own
            toAccountId = card ?: bill.toAccountId,
            payee = bill.payee, upiRef = found.upiRef ?: e.upiRef, categoryId = null, splits = emptyList(),
        )
        return found.id to (if (merged == found || found.deleted) null else merged.copy(updatedAt = now))
    }

    /**
     * DATA-002: money in from a card-bill payee within days of a bill of the same amount, not given back yet, is that bill
     * failing: a transfer back (card to bank), linked to the bill, not income. Anything else (cashback) stays income.
     */
    internal fun moneyBack(credit: Entry, existing: List<Entry>): Entry? {
        if (credit.type != EntryType.INCOME || credit.payee?.let(::isCardBillPayee) != true) return null
        val t = credit.occurredAt.instant
        val bill = existing.filter { e ->
            !e.deleted && isCardBill(e) && e.amount == credit.amount && e.occurredAt.instant <= t && t - e.occurredAt.instant <= MONEY_BACK_WITHIN &&
                !givenBack(e, existing)
        }.maxByOrNull { it.occurredAt.instant } ?: return null
        return credit.copy(type = EntryType.TRANSFER, accountId = bill.toAccountId, toAccountId = bill.accountId, linkedEntryId = bill.id, categoryId = null)
    }

    /** Income not from a card-bill payee (money from CRED is a bill's money back: [moneyBack]). */
    private fun isOtherIncome(e: Entry) = e.type == EntryType.INCOME && e.payee?.let(::isCardBillPayee) != true

    private fun sameRef(a: Entry, b: Entry) = a.upiRef != null && a.upiRef == b.upiRef

    private fun givenBack(bill: Entry, existing: List<Entry>) = existing.any { it.linkedEntryId == bill.id && !it.deleted }

    /** Same reference; or, with no reference to compare, within days. */
    private fun samePayment(a: Entry, b: Entry): Boolean =
        if (a.upiRef != null && b.upiRef != null) a.upiRef == b.upiRef
        else (a.occurredAt.instant - b.occurredAt.instant).absoluteValue <= CARD_PAYMENT_NEARBY

    private fun isCard(id: EntityId, accounts: List<Account>) = accounts.any { it.id == id && !it.deleted && it.kind == AccountKind.CARD }
}
