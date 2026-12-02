package app.vyaya.core.statement

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Local only: real statements hold other people's names and numbers, so they never enter the repository. Set
 * VYAYA_STATEMENTS to a folder of them (`PhonePe*.csv`) to check every one reads in full; without it this does nothing.
 * Only counts are printed, never a row.
 */
class RealStatementsTest {

    private val dir = System.getenv("VYAYA_STATEMENTS")?.let(::File)?.takeIf { it.isDirectory }

    @Test fun everyRealPhonePeStatementReadsInFull() {
        val files = dir?.listFiles { f -> f.name.startsWith("PhonePe") && f.name.endsWith(".csv") }.orEmpty()
        for (f in files) {
            val text = f.readText()
            val s = assertIs<ReadResult.Read>(PhonePeCsv.read(text), f.name).statement
            // Every table line between the header and the first blank line is a payment: count them independently.
            val lines = text.lines()
            val table = lines.drop(lines.indexOfFirst { it.startsWith("Date,Time,") } + 1).takeWhile { it.isNotBlank() }
            assertEquals(table.size, s.rows.size, f.name)
            assertTrue(s.rows.all { it.upiRef != null && it.payee != null && it.accountMask != null }, f.name)
            val out = s.rows.filter { it.direction == Direction.OUT }
            println("${f.name}: ${s.rows.size} payments, ${out.size} out, ${s.rows.size - out.size} in, period ${s.period}")
        }
    }
}
