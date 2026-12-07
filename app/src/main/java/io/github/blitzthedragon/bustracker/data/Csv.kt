package io.github.blitzthedragon.bustracker.data

import java.io.BufferedReader
import java.io.Reader

/**
 * Small RFC 4180 CSV reader. Handles quoted fields, doubled quotes and commas or line
 * breaks inside quotes. [onRow] gets a fresh list for every record.
 */
object Csv {

    fun read(input: Reader, onRow: (List<String>) -> Unit) {
        val reader = if (input is BufferedReader) input else BufferedReader(input, 1 shl 16)
        val row = ArrayList<String>(32)
        val field = StringBuilder(64)
        var inQuotes = false
        var rowHasContent = false
        var c = reader.read()
        while (c != -1) {
            val ch = c.toChar()
            if (inQuotes) {
                if (ch == '"') {
                    val next = reader.read()
                    if (next == '"'.code) {
                        field.append('"')
                    } else {
                        inQuotes = false
                        c = next
                        continue
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        inQuotes = true
                        rowHasContent = true
                    }
                    ',' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        rowHasContent = true
                    }
                    '\n' -> {
                        if (rowHasContent || field.isNotEmpty()) {
                            row.add(field.toString())
                            onRow(ArrayList(row))
                        }
                        row.clear()
                        field.setLength(0)
                        rowHasContent = false
                    }
                    '\r' -> Unit
                    else -> {
                        field.append(ch)
                        rowHasContent = true
                    }
                }
            }
            c = reader.read()
        }
        if (rowHasContent || field.isNotEmpty()) {
            row.add(field.toString())
            onRow(ArrayList(row))
        }
    }
}
