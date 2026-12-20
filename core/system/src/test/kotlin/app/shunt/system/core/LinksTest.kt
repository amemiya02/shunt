package app.shunt.system.core

import app.shunt.model.Links
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksTest {
    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun shortNamesAreOnlyCleaned() {
        assertEquals("a_b_c.iso", Links.sanitizeFileName("a/b:c.iso"))
        assertEquals("download", Links.sanitizeFileName(" .. "))
        assertEquals("报告.pdf", Links.sanitizeFileName("报告.pdf"))
    }

    @Test
    fun longCjkNameIsCutByBytesAndKeepsItsExtension() {
        // 100 CJK characters are 300 UTF-8 bytes although only 100 chars: a char limit would let them through.
        val name = "文".repeat(100) + ".mp4"
        val clean = Links.sanitizeFileName(name)
        assertTrue(bytes(clean) <= Links.MAX_NAME_BYTES)
        assertTrue(clean.endsWith(".mp4"))
        assertEquals("文".repeat(65) + ".mp4", clean)
        // A ` (n)` counter and the partial-file suffix still fit in a 255-byte file name.
        assertTrue(bytes("$clean (99).shunt.part") <= 255)
    }

    @Test
    fun cutNeverSplitsACodePoint() {
        val emoji = "😀".repeat(60)
        val clean = Links.sanitizeFileName(emoji + ".txt")
        assertEquals("😀".repeat(49) + ".txt", clean)
        assertEquals(clean, String(clean.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        // Mixed widths: the cut lands on the last whole character within the budget.
        val mixed = "a" + "文".repeat(70)
        assertEquals("a" + "文".repeat(66), Links.sanitizeFileName(mixed))
    }

    @Test
    fun nameWithoutRealExtensionIsCutAsAWhole() {
        val name = "第" + "一".repeat(80) + "季 final cut"
        val clean = Links.sanitizeFileName(name)
        assertTrue(bytes(clean) <= Links.MAX_NAME_BYTES)
        assertTrue(name.startsWith(clean))
    }

    @Test
    fun truncateUtf8CountsBytes() {
        assertEquals("ab", Links.truncateUtf8("abc", 2))
        assertEquals("", Links.truncateUtf8("文", 2))
        assertEquals("文", Links.truncateUtf8("文字", 5))
        assertEquals(8, Links.utf8Length("a文😀"))
        assertEquals(8, "a文😀".toByteArray(Charsets.UTF_8).size)
    }
}
