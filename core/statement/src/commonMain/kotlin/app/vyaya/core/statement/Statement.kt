package app.vyaya.core.statement

import app.vyaya.core.model.Money
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime

/** The payment apps whose statements Vyaya reads (docs/specs/2026-12-02-statement-import-design.md, A11). */
enum class StatementApp { PHONEPE }

enum class Direction { OUT, IN }

/**
 * One payment as the statement prints it. [at] is the statement's local time; the import places it in the user's home
 * zone (A2). Only what an entry can hold is kept: no phone numbers, emails or the other side's UPI id (C20).
 */
data class StatementRow(
    val at: LocalDateTime,
    val amount: Money,
    val direction: Direction,
    /** Who was paid, or who paid; cleaned of hidden characters and at most 100 characters. */
    val payee: String?,
    /** The 12-digit UPI reference (RRN), as text: some start with 0. Null when the statement has none. */
    val upiRef: String?,
    /** The last digits of the bank account or card the statement names. */
    val accountMask: String?,
)

data class StatementPeriod(val from: LocalDate, val to: LocalDate)

data class Statement(val app: StatementApp, val period: StatementPeriod?, val rows: List<StatementRow>)

sealed interface ReadResult {
    data class Read(val statement: Statement) : ReadResult

    /** This is the format, but Vyaya can't read all of it, so none of it is used (C9). [reason] is shown to the user. */
    data class Unreadable(val reason: String) : ReadResult

    /** Not this reader's format. */
    data object NotRecognised : ReadResult
}

/** Hard limits on a statement (C19). */
object StatementLimits {
    /** Ten years of a busy user's UPI payments is under this. */
    const val MAX_ROWS = 20_000

    /** About 20 MB of text: a statement of [MAX_ROWS] payments is far smaller. */
    const val MAX_CHARS = 20_000_000

    internal const val MAX_PAYEE = 100
}
