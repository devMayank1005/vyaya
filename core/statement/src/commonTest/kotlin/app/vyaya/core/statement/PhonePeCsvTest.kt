package app.vyaya.core.statement

import app.vyaya.core.model.Money
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Synthetic statements in the shape of PhonePe's CSV export (names, numbers and references are made up). */
class PhonePeCsvTest {

    private val header = "Date,Time,Transaction Details,Transaction ID,UTR,Transaction Type,Credit/debit instrument,Amount"

    private fun statement(vararg rows: String) = buildString {
        append("Transaction Statement for 9800000000\r\n")
        append("Duration,\"01 Jan, 2026 - 30 Nov, 2026\"\r\n")
        append("\r\n")
        append(header).append("\r\n")
        rows.forEach { append(it).append("\r\n") }
        append("\r\n")
        append("\"This is an automatically generated statement. Customers are requested to report any errors.\"\r\n")
        append("\"Disclaimer : Do not fall prey to fictitious offers\",\" money circulation schemes and cheap funds\",\"\"\r\n")
    }

    private val sample = statement(
        "\"Jul 14, 2026\",\"07:41 pm\",\"Paid to Metro Rail\",\"T2607141941000000000001\",\"504400000001\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\"",
        "\"Jul 15, 2026\",\"12:05 am\",\"Received from Asha Verma\",\"T2607150005000000000002\",\"012300000002\",\"CREDIT\",\"Credited to XXXXXX1234\",\"1100.40\"",
        "\"Aug 01, 2026\",\"12:30 pm\",\"Payment to Corner Store\",\"OM2608011230000000000003\",\"504400000003\",\"DEBIT\",\"Paid by XXXXXX5678\",\"1,250\"",
    )

    private fun read(text: String): Statement = assertIs<ReadResult.Read>(PhonePeCsv.read(text)).statement

    @Test fun readsEveryPaymentAndNotTheDisclaimer() {
        val s = read(sample)
        assertEquals(StatementApp.PHONEPE, s.app)
        assertEquals(3, s.rows.size)
        assertEquals(
            StatementRow(
                at = LocalDateTime(2026, 7, 14, 19, 41),
                amount = Money(5700),
                direction = Direction.OUT,
                payee = "Metro Rail",
                upiRef = "504400000001",
                accountMask = "1234",
            ),
            s.rows[0],
        )
    }

    @Test fun moneyInComesFromCreditAndKeepsPaise() {
        val row = read(sample).rows[1]
        assertEquals(Direction.IN, row.direction)
        assertEquals("Asha Verma", row.payee)
        assertEquals(Money(110040), row.amount)
    }

    @Test fun aReferenceStartingWithZeroIsKeptAsText() {
        assertEquals("012300000002", read(sample).rows[1].upiRef)
    }

    @Test fun twelveAmIsMidnightAndTwelvePmIsNoon() {
        val rows = read(sample).rows
        assertEquals(LocalDateTime(2026, 7, 15, 0, 5), rows[1].at)
        assertEquals(LocalDateTime(2026, 8, 1, 12, 30), rows[2].at)
    }

    @Test fun paymentToIsAMerchantAndGroupedAmountsRead() {
        val row = read(sample).rows[2]
        assertEquals("Corner Store", row.payee)
        assertEquals(Money(125000), row.amount)
        assertEquals("5678", row.accountMask)
    }

    @Test fun thePeriodComesFromTheDurationLine() {
        assertEquals(StatementPeriod(LocalDate(2026, 1, 1), LocalDate(2026, 11, 30)), read(sample).period)
    }

    @Test fun anotherFileIsNotRecognised() {
        assertIs<ReadResult.NotRecognised>(PhonePeCsv.read("date,amount\n2026-01-01,5\n"))
        assertIs<ReadResult.NotRecognised>(PhonePeCsv.read("\"broken"))
    }

    @Test fun oneRowThatDoesNotReadRefusesTheWholeFile() {
        val bad = statement(
            "\"Jul 14, 2026\",\"07:41 pm\",\"Paid to Metro Rail\",\"T1\",\"504400000001\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\"",
            "\"Jul 21, 2026\",\"07:41 pm\",\"Paid to Metro Rail\",\"T2\",\"504400000002\",\"DEBIT\",\"Paid by XXXXXX1234\",\"4x3\"",
        )
        val result = assertIs<ReadResult.Unreadable>(PhonePeCsv.read(bad))
        assertTrue("Payment 2" in result.reason, result.reason)
    }

    @Test fun zeroUnknownTypeAndBadDatesAreUnreadable() {
        fun row(date: String = "Jul 14, 2026", time: String = "07:41 pm", type: String = "DEBIT", amount: String = "57") =
            "\"$date\",\"$time\",\"Paid to X\",\"T1\",\"504400000001\",\"$type\",\"Paid by XXXXXX1234\",\"$amount\""
        listOf(row(amount = "0"), row(amount = "-43"), row(type = "PENDING"), row(date = "Jux 20, 2026"), row(date = "Feb 30, 2026"), row(time = "13:00 pm"))
            .forEach { assertIs<ReadResult.Unreadable>(PhonePeCsv.read(statement(it)), it) }
    }

    @Test fun aRowWithTheWrongNumberOfCellsIsUnreadable() {
        assertIs<ReadResult.Unreadable>(PhonePeCsv.read(statement("\"Jul 14, 2026\",\"07:41 pm\",\"Paid to X\"")))
    }

    @Test fun hiddenCharactersAreRemovedAndLongNamesCut() {
        val rtl = "‮yggiws"
        val long = "N".repeat(150)
        val s = read(
            statement(
                "\"Jul 14, 2026\",\"07:41 pm\",\"Paid to $rtl\",\"T1\",\"504400000001\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\"",
                "\"Jul 14, 2026\",\"07:41 pm\",\"Paid to $long\",\"T2\",\"504400000002\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\"",
            ),
        )
        assertEquals("yggiws", s.rows[0].payee)
        assertEquals(100, s.rows[1].payee!!.length)
    }

    @Test fun aReferenceThatIsNotTwelveDigitsIsLeftOut() {
        val s = read(statement("\"Jul 14, 2026\",\"07:41 pm\",\"Paid to X\",\"T1\",\"=HYPERLINK(1)\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\""))
        assertEquals(null, s.rows[0].upiRef)
    }

    @Test fun tooManyRowsIsRefused() {
        val row = "\"Jul 14, 2026\",\"07:41 pm\",\"Paid to X\",\"T1\",\"504400000001\",\"DEBIT\",\"Paid by XXXXXX1234\",\"57\""
        val result = assertIs<ReadResult.Unreadable>(PhonePeCsv.read(statement(*Array(StatementLimits.MAX_ROWS + 1) { row })))
        assertTrue("too many" in result.reason, result.reason)
    }
}
