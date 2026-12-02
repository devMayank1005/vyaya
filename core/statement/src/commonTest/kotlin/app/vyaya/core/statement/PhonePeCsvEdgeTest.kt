package app.vyaya.core.statement

import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The edges of PhonePe's dates, times and title lines (synthetic data). */
class PhonePeCsvEdgeTest {

    private val header = "Date,Time,Transaction Details,Transaction ID,UTR,Transaction Type,Credit/debit instrument,Amount"

    private fun row(date: String = "Jul 14, 2026", time: String = "07:41 pm", details: String = "Paid to X", instrument: String = "Paid by XXXXXX1234") =
        "\"$date\",\"$time\",\"$details\",\"T1\",\"504400000001\",\"DEBIT\",\"$instrument\",\"57\""

    private fun file(duration: String?, vararg rows: String) = buildString {
        append("Transaction Statement for 9800000000\n")
        if (duration != null) append(duration).append("\n")
        append("\n").append(header).append("\n")
        rows.forEach { append(it).append("\n") }
    }

    private fun read(text: String) = assertIs<ReadResult.Read>(PhonePeCsv.read(text)).statement

    @Test fun withoutAUsableDurationThereIsNoPeriod() {
        listOf(
            null,
            "Duration",
            "Duration,\"02 Dec, 2025\"",
            "Duration,\"02 Dec, 2025 - sometime\"",
            "Duration,\"sometime - 01 Dec, 2026\"",
            "Duration,\"01 Dec, 2026 - 02 Dec, 2025\"",
        ).forEach { assertNull(read(file(it, row())).period, it) }
    }

    @Test fun secondsAndCapitalsInTheTimeAreRead() {
        assertEquals(LocalDateTime(2026, 7, 14, 19, 41, 5), read(file(null, row(time = "07:41:05 PM"))).rows[0].at)
        assertEquals(LocalDateTime(2026, 7, 14, 9, 0), read(file(null, row(time = "9:00 AM"))).rows[0].at)
    }

    @Test fun impossibleDatesAndTimesAreUnreadable() {
        listOf(
            row(date = "20/07/2026"), row(time = "14:22"), row(time = "00:10 am"), row(time = "02:61 pm"), row(time = "02:22:61 pm"),
        ).forEach { assertIs<ReadResult.Unreadable>(PhonePeCsv.read(file(null, it)), it) }
    }

    @Test fun aRowWithNoPayeeOrAccountDigitsStillReads() {
        val r = read(file(null, row(details = "Paid to ", instrument = "Paid by wallet"))).rows[0]
        assertNull(r.payee)
        assertNull(r.accountMask)
    }

    @Test fun aStatementWithNoPaymentsIsEmptyNotRefused() {
        assertEquals(0, read(file(null)).rows.size)
    }
}
