package app.vyaya.core.dedup

import app.vyaya.core.model.Account
import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.Entry
import app.vyaya.core.model.EntryType

/**
 * A credit card's bill paid from a bank account (the user's sample: SBI "trf to CRED Club", 2026-12-02). The card's own
 * spends are already logged, so paying its bill is money moved to the card, a transfer, not spending again (the user's
 * choice, 2026-12-02). The card is the user's only card account; with none or several, it's left for the user to pick
 * in Detected.
 */
object CardBill {

    /** CRED (its UPI handle `cred.club@…`) collects card bills; banks name the bill "Credit Card", "CC Bill" or "Card Bill". */
    private val CARD_BILL_WORDS = Regex("""\bcredit\s*card\b|\bcc\s*bill\b|\bcard\s*bill\b""", RegexOption.IGNORE_CASE)
    private val CRED_KEYS = setOf("cred", "credclub")

    fun isCardBillPayee(payee: String): Boolean = Capture.payeeKey(payee) in CRED_KEYS || CARD_BILL_WORDS.containsMatchIn(payee)

    /** [e] as a card bill transfer when it pays one; otherwise [e] unchanged. */
    internal fun asTransfer(e: Entry, accounts: List<Account>): Entry {
        if (e.type != EntryType.EXPENSE || e.payee?.let(::isCardBillPayee) != true) return e
        val card = accounts.filter { !it.deleted && it.kind == AccountKind.CARD && it.id != e.accountId }.singleOrNull()
        return e.copy(type = EntryType.TRANSFER, toAccountId = card?.id, categoryId = null, splits = emptyList())
    }
}
