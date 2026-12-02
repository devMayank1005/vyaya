package app.vyaya.core.statement

/**
 * Splits CSV text (RFC 4180) into records of fields: quoted fields may hold commas, line breaks and doubled quotes; a
 * leading byte-order mark is skipped; CRLF and LF both end a record. An empty line is an empty record. Null when the
 * text isn't valid CSV (an unclosed quote, or text after a closing quote).
 */
object CsvReader {

    fun records(text: String): List<List<String>>? {
        val records = mutableListOf<List<String>>()
        var fields = mutableListOf<String>()
        val field = StringBuilder()
        var i = if (text.startsWith('﻿')) 1 else 0
        var quoted = false // inside a quoted field
        var closed = false // a quoted field just ended: only a comma or a line break may follow
        var started = false // the current record has any content

        fun endField() {
            fields.add(field.toString()); field.clear(); closed = false
        }

        fun endRecord() {
            if (started) endField()
            records.add(fields); fields = mutableListOf(); started = false
        }

        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else { quoted = false; closed = true }
                } else field.append(c)
            } else when (c) {
                ',' -> { started = true; endField() }
                '\r', '\n' -> {
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    endRecord()
                }
                '"' -> {
                    if (field.isNotEmpty()) return null
                    quoted = true; started = true
                }
                else -> {
                    if (closed) return null
                    field.append(c); started = true
                }
            }
            i++
        }
        if (quoted) return null
        if (started) endRecord()
        return records
    }
}
