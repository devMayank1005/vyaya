package app.vyaya.core.statement

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CsvReaderTest {

    @Test fun plainFieldsAndLines() {
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d")), CsvReader.records("a,b\nc,d\n"))
    }

    @Test fun quotedFieldsKeepCommasQuotesAndLineBreaks() {
        val text = "\"Jul 14, 2026\",\"say \"\"hi\"\"\",\"two\nlines\"\r\nx,,\"\"\r\n"
        assertEquals(listOf(listOf("Jul 14, 2026", "say \"hi\"", "two\nlines"), listOf("x", "", "")), CsvReader.records(text))
    }

    @Test fun byteOrderMarkAndBlankLines() {
        assertEquals(listOf(listOf("a"), emptyList(), listOf("b")), CsvReader.records("﻿a\n\nb"))
    }

    @Test fun anUnclosedQuoteIsNotACsv() {
        assertNull(CsvReader.records("a,\"never closed\nb,c\n"))
    }

    @Test fun textAfterAClosingQuoteIsNotACsv() {
        assertNull(CsvReader.records("\"a\"b,c\n"))
    }
}

class CsvReaderEdgeTest {

    @Test fun aQuotedFieldMayEndTheText() {
        assertEquals(listOf(listOf("a", "b")), CsvReader.records("a,\"b\""))
    }

    @Test fun aLoneCarriageReturnEndsARecord() {
        assertEquals(listOf(listOf("a"), listOf("b")), CsvReader.records("a\rb\r"))
    }

    @Test fun aQuoteInsideAnUnquotedFieldIsNotACsv() {
        assertNull(CsvReader.records("a\"b,c\n"))
    }
}
