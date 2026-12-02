package app.vyaya.core.statement

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review points on the PhonePe reader: no partial reads, no stored phone numbers, bounded work (synthetic data). */
class PhonePeCsvSafetyTest {

    private val header = "Date,Time,Transaction Details,Transaction ID,UTR,Transaction Type,Credit/debit instrument,Amount"

    private fun row(details: String = "Paid to X", ref: String = "504400000001") =
        "\"Jul 14, 2026\",\"07:41 pm\",\"$details\",\"T1\",\"$ref\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\""

    private fun file(vararg lines: String) = "Transaction Statement for 9800000000\n\n$header\n" + lines.joinToString("\n") + "\n"

    @Test fun aBlankLineInsideTheTableRefusesTheFileInsteadOfDroppingTheRest() {
        val result = assertIs<ReadResult.Unreadable>(PhonePeCsv.read(file(row(), "", row(), "", "\"Disclaimer\"")))
        assertTrue("couldn't be read" in result.reason, result.reason)
    }

    @Test fun detailsWithAnUnknownWordingKeepNoPayee() {
        // Such text may hold a phone or account number (C20): it isn't stored as a name.
        assertNull(assertIs<ReadResult.Read>(PhonePeCsv.read(file(row(details = "Mobile recharged 9800000000")))).statement.rows[0].payee)
    }

    @Test fun theWordingsPhonePeUsesGiveThePayee() {
        listOf("Paid to Metro Rail", "Payment to Metro Rail", "Received from Metro Rail").forEach {
            assertEquals("Metro Rail", assertIs<ReadResult.Read>(PhonePeCsv.read(file(row(details = it)))).statement.rows[0].payee, it)
        }
    }

    @Test fun aReferenceInOtherDigitsIsNotAReference() {
        // Captured references are ASCII digits; Devanagari digits must not pass as one (regex classes differ on iOS).
        assertNull(assertIs<ReadResult.Read>(PhonePeCsv.read(file(row(ref = "५०४४०००००००१")))).statement.rows[0].upiRef)
    }

    @Test fun aHugeFileIsRefusedBeforeItIsSplit() {
        val result = assertIs<ReadResult.Unreadable>(PhonePeCsv.read("\n".repeat(StatementLimits.MAX_ROWS * 2)))
        assertTrue("too many" in result.reason || "too large" in result.reason, result.reason)
        assertIs<ReadResult.Unreadable>(PhonePeCsv.read("x".repeat(StatementLimits.MAX_CHARS + 1)))
    }
}
