package io.github.blitzthedragon.bustracker.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.StringReader

class CsvTest {

    private fun parse(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        Csv.read(StringReader(text)) { rows += it }
        return rows
    }

    @Test
    fun simpleRowsWithWindowsLineEndings() {
        assertEquals(listOf(listOf("a", "b", "c"), listOf("1", "2", "3")), parse("a,b,c\r\n1,2,3\r\n"))
    }

    @Test
    fun quotedFieldsWithCommasQuotesAndNewlines() {
        val rows = parse("id,note\r\n1,\"Hello, \"\"world\"\"\nsecond line\"\r\n2,plain\r\n")
        assertEquals(3, rows.size)
        assertEquals("Hello, \"world\"\nsecond line", rows[1][1])
        assertEquals(listOf("2", "plain"), rows[2])
    }

    @Test
    fun emptyFieldsAndNoTrailingNewline() {
        assertEquals(listOf(listOf("a", "", "c"), listOf("", "", "")), parse("a,,c\n,,"))
    }
}
