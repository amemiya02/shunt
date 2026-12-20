package app.shunt.engine.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamPathsTest {
    private val token = "0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun builtUrlRoutesBackToTaskAndFile() {
        val url = StreamPaths.build(41234, token, "task 1/ü", 7, "Movie (2024) [1080p].mkv")
        assertTrue(url.startsWith("http://127.0.0.1:41234/$token/"))
        assertTrue(url.endsWith("/7/Movie%20%282024%29%20%5B1080p%5D.mkv"))
        val path = url.removePrefix("http://127.0.0.1:41234")
        assertEquals(StreamRoute("task 1/ü", 7), StreamPaths.parse(path, token))
    }

    @Test
    fun absoluteFormTargetIsAccepted() {
        val url = StreamPaths.build(80, token, "abc", 0, "a.mp4")
        assertEquals(StreamRoute("abc", 0), StreamPaths.parse(url, token))
    }

    @Test
    fun queryAndFragmentAreIgnored() {
        assertEquals(StreamRoute("abc", 2), StreamPaths.parse("/$token/abc/2/a.mp4?x=1#t=10", token))
    }

    @Test
    fun nameSegmentIsOptional() {
        assertEquals(StreamRoute("abc", 2), StreamPaths.parse("/$token/abc/2", token))
    }

    @Test
    fun wrongTokenIsRejected() {
        assertNull(StreamPaths.parse("/${token.reversed()}/abc/0/a.mp4", token))
        assertNull(StreamPaths.parse("/abc/0/a.mp4", token))
        assertNull(StreamPaths.parse("/$token", token))
    }

    @Test
    fun malformedIndexOrTaskIsRejected() {
        assertNull(StreamPaths.parse("/$token/abc/-1/a", token))
        assertNull(StreamPaths.parse("/$token/abc/x/a", token))
        assertNull(StreamPaths.parse("/$token/abc/99999999999/a", token))
        assertNull(StreamPaths.parse("/$token//0/a", token))
        assertNull(StreamPaths.parse("/$token/%zz/0/a", token))
        assertNull(StreamPaths.parse("$token/abc/0/a", token))
    }

    @Test
    fun tokensAreRandomAndLong() {
        val a = StreamPaths.newToken()
        val b = StreamPaths.newToken()
        assertEquals(48, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(a, b)
    }

    @Test
    fun mimeTypeFollowsExtension() {
        assertEquals("video/x-matroska", MimeTypes.forName("Show/S01E01.MKV"))
        assertEquals("video/mp4", MimeTypes.forName("a.mp4"))
        assertEquals("audio/flac", MimeTypes.forName("track.flac"))
        assertEquals("application/x-subrip", MimeTypes.forName("subs.en.srt"))
        assertEquals("application/octet-stream", MimeTypes.forName("README"))
        assertEquals("application/octet-stream", MimeTypes.forName("dir.mp4/file"))
    }
}
