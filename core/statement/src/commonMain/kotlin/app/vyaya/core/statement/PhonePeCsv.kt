package app.vyaya.core.statement

import app.vyaya.core.model.cleanText
import app.vyaya.core.parser.AmountReader
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/**
 * PhonePe's statement CSV: a few title lines, then the table
 * `Date,Time,Transaction Details,Transaction ID,UTR,Transaction Type,Credit/debit instrument,Amount`, then disclaimers.
 * The UTR is the UPI reference that SMS and notifications carry; PhonePe's own transaction id isn't kept.
 */
object PhonePeCsv {

    private val HEADER = listOf(
        "Date", "Time", "Transaction Details", "Transaction ID", "UTR", "Transaction Type", "Credit/debit instrument", "Amount",
    )
    // [0-9], never \d: regex classes differ between the JVM and Kotlin/Native (parser DATA-007).
    private val DATE = Regex("""^([A-Za-z]{3})[a-z]*\.? ([0-9]{1,2}), ([0-9]{4})$""")
    private val TIME = Regex("""^([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))? ?([AaPp][Mm])$""")
    private val DURATION_DATE = Regex("""^([0-9]{1,2}) ([A-Za-z]{3})[a-z]*,? ([0-9]{4})$""")

    /** The wordings PhonePe's statement uses; other details text may hold a phone number, so it gives no payee (C20). */
    private val PAYEE = Regex("""^(?:Paid to|Payment to|Received from)(?: +(.*))?$""", RegexOption.IGNORE_CASE)
    private val MASK = Regex("""([0-9]{3,6}) *$""")
    private val REF = Regex("""^[0-9]{12}$""")
    /** Title lines before the table and disclaimer lines after it. */
    private const val EXTRA_LINES = 1_000
    private const val TOO_LARGE = "This file is too large to be a PhonePe statement."
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    fun read(text: String): ReadResult {
        // C19: bounded before the text is split, so a file of millions of empty lines never builds millions of records.
        if (text.length > StatementLimits.MAX_CHARS) return ReadResult.Unreadable(TOO_LARGE)
        if (lineBreaks(text) > StatementLimits.MAX_ROWS + EXTRA_LINES) return ReadResult.Unreadable(TOO_LARGE)
        val records = CsvReader.records(text) ?: return ReadResult.NotRecognised
        val headerAt = records.indexOfFirst { r -> r.map { it.trim() } == HEADER }
        if (headerAt < 0) return ReadResult.NotRecognised
        val period = records.take(headerAt).firstOrNull { it.firstOrNull()?.trim() == "Duration" }?.getOrNull(1)?.let(::period)

        val rows = mutableListOf<StatementRow>()
        val after = records.drop(headerAt + 1)
        val end = after.indexOfFirst { r -> r.all { it.isBlank() } }.let { if (it < 0) after.size else it }
        for (record in after.subList(0, end)) {
            if (rows.size == StatementLimits.MAX_ROWS) return ReadResult.Unreadable("This statement has too many payments (over ${StatementLimits.MAX_ROWS}). Download a shorter period.")
            val row = row(record) ?: return unreadable(rows.size + 1)
            rows.add(row)
        }
        // The table ends at the first blank line; only disclaimers may follow. A payment after it means the file was
        // changed or cut, and reading up to the gap would import part of it silently (C9).
        after.drop(end).indexOfFirst { it.size == HEADER.size && DATE.matches(it[0].trim()) }.let { if (it >= 0) return unreadable(rows.size + 1) }
        return ReadResult.Read(Statement(StatementApp.PHONEPE, period, rows))
    }

    private fun row(r: List<String>): StatementRow? {
        if (r.size != HEADER.size) return null
        val cells = r.map { it.trim() }
        val date = date(cells[0]) ?: return null
        val time = time(cells[1]) ?: return null
        val direction = when (cells[5].uppercase()) {
            "DEBIT" -> Direction.OUT
            "CREDIT" -> Direction.IN
            else -> return null
        }
        val amount = AmountReader.read(cells[7]) ?: return null
        val payee = PAYEE.matchEntire(cells[2].cleanText().trim())?.groupValues?.get(1)?.trim()?.take(StatementLimits.MAX_PAYEE)?.ifBlank { null }
        return StatementRow(
            at = LocalDateTime(date, time),
            amount = amount,
            direction = direction,
            payee = payee,
            upiRef = cells[4].takeIf { REF.matches(it) },
            accountMask = MASK.find(cells[6])?.groupValues?.get(1),
        )
    }

    /** LF, CRLF and a lone CR each end one line. */
    private fun lineBreaks(text: String): Int = text.indices.count { i -> text[i] == '\n' || (text[i] == '\r' && text.getOrNull(i + 1) != '\n') }

    private fun unreadable(n: Int) = ReadResult.Unreadable("Payment $n in this PhonePe statement couldn't be read, so nothing was used.")

    /** "Jul 14, 2026". */
    private fun date(text: String): LocalDate? {
        val m = DATE.matchEntire(text) ?: return null
        return localDate(m.groupValues[3], m.groupValues[1], m.groupValues[2])
    }

    /** "07:41 pm"; 12 am is midnight, 12 pm noon. */
    private fun time(text: String): LocalTime? {
        val m = TIME.matchEntire(text) ?: return null
        val hour = m.groupValues[1].toInt()
        if (hour !in 1..12) return null
        val pm = m.groupValues[4].lowercase() == "pm"
        val minute = m.groupValues[2].toInt()
        val second = m.groupValues[3].ifEmpty { "0" }.toInt()
        if (minute > 59 || second > 59) return null
        return LocalTime(hour % 12 + if (pm) 12 else 0, minute, second)
    }

    /** "01 Jan, 2026 - 30 Nov, 2026". */
    private fun period(text: String): StatementPeriod? {
        val parts = text.split(" - ")
        if (parts.size != 2) return null
        val (from, to) = parts.map { p -> DURATION_DATE.matchEntire(p.trim())?.let { localDate(it.groupValues[3], it.groupValues[2], it.groupValues[1]) } }
        return if (from != null && to != null && from <= to) StatementPeriod(from, to) else null
    }

    private fun localDate(year: String, month: String, day: String): LocalDate? {
        val m = MONTHS.indexOf(month.lowercase()) + 1
        if (m == 0) return null
        return try {
            LocalDate(year.toInt(), m, day.toInt())
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
