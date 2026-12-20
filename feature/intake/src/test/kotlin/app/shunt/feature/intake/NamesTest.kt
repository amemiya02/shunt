package app.shunt.feature.intake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NamesTest {
    @Test
    fun `magnet display name is decoded`() {
        assertEquals(
            "Big Buck Bunny (2008)",
            magnetDisplayName("magnet:?xt=urn:btih:abc&dn=Big+Buck%20Bunny+%282008%29&tr=udp%3A%2F%2Ftracker"),
        )
        assertEquals("电影", magnetDisplayName("magnet:?dn=%E7%94%B5%E5%BD%B1&xt=urn:btih:abc"))
    }

    @Test
    fun `missing or blank names give null`() {
        assertNull(magnetDisplayName("magnet:?xt=urn:btih:abc"))
        assertNull(magnetDisplayName("magnet:?xt=urn:btih:abc&dn=+"))
        assertNull(magnetDisplayName("https://example.com/?dn=file"))
    }

    @Test
    fun `type label is the upper-case extension`() {
        assertEquals("MKV", typeLabel("movie.final.mkv"))
        assertEquals("", typeLabel("README"))
    }
}
