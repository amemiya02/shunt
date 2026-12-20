package app.shunt.feature.intake.sniffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnifferClassifierTest {
    @Test
    fun `media, streams and files are classified by extension`() {
        assertEquals(ResourceKind.VIDEO, SnifferClassifier.classify("https://cdn.example.com/v/clip.MP4?token=1"))
        assertEquals(ResourceKind.AUDIO, SnifferClassifier.classify("https://cdn.example.com/a/track.flac"))
        assertEquals(ResourceKind.HLS, SnifferClassifier.classify("https://cdn.example.com/live/master.m3u8"))
        assertEquals(ResourceKind.DASH, SnifferClassifier.classify("https://cdn.example.com/vod/manifest.mpd#t=1"))
        assertEquals(ResourceKind.ARCHIVE, SnifferClassifier.classify("https://dl.example.com/src/project.tar.gz"))
        assertEquals(ResourceKind.APP, SnifferClassifier.classify("https://dl.example.com/app-release.apk"))
        assertEquals(ResourceKind.DOCUMENT, SnifferClassifier.classify("https://example.com/paper.pdf"))
        assertEquals(ResourceKind.TORRENT, SnifferClassifier.classify("https://example.com/linux.iso.torrent"))
        assertEquals(ResourceKind.VIDEO, SnifferClassifier.classify("https://example.com/%E8%A7%86%E9%A2%91.mkv"))
    }

    @Test
    fun `page assets and stream segments are ignored`() {
        assertNull(SnifferClassifier.classify("https://example.com/index.html"))
        assertNull(SnifferClassifier.classify("https://example.com/app.js"))
        assertNull(SnifferClassifier.classify("https://example.com/logo.png"))
        assertNull(SnifferClassifier.classify("https://cdn.example.com/live/seg-00042.ts"))
        assertNull(SnifferClassifier.classify("https://cdn.example.com/dash/chunk-3.m4s", mimeType = "video/iso.segment"))
        assertNull(SnifferClassifier.classify("https://cdn.example.com/subs/en.vtt"))
    }

    @Test
    fun `non http schemes are ignored`() {
        assertNull(SnifferClassifier.classify("blob:https://example.com/0c6f"))
        assertNull(SnifferClassifier.classify("data:video/mp4;base64,AAAA"))
        assertNull(SnifferClassifier.classify("file:///sdcard/movie.mp4"))
    }

    @Test
    fun `mime type and fetch destination classify extension-less urls`() {
        assertEquals(ResourceKind.HLS, SnifferClassifier.classify("https://example.com/play?id=1", mimeType = "application/vnd.apple.mpegurl"))
        assertEquals(ResourceKind.DASH, SnifferClassifier.classify("https://example.com/manifest", mimeType = "application/dash+xml; charset=utf-8"))
        assertEquals(ResourceKind.VIDEO, SnifferClassifier.classify("https://example.com/stream/42", headers = mapOf("sec-fetch-dest" to "video")))
        assertEquals(ResourceKind.AUDIO, SnifferClassifier.classify("https://example.com/stream/43", headers = mapOf("Sec-Fetch-Dest" to "audio")))
        assertNull(SnifferClassifier.classify("https://example.com/api/data", headers = mapOf("Sec-Fetch-Dest" to "empty")))
    }

    @Test
    fun `signed attachment links are offered as files`() {
        val s3 = "https://bucket.s3.amazonaws.com/obj?X-Amz-Signature=abc&response-content-disposition=attachment%3B%20filename%3D%22report%22"
        assertEquals(ResourceKind.FILE, SnifferClassifier.classify(s3))
        assertEquals(ResourceKind.FILE, SnifferClassifier.classify("https://acct.blob.core.windows.net/c/o?sig=x&rscd=attachment"))
        assertNull(SnifferClassifier.classify("https://bucket.s3.amazonaws.com/obj?response-content-disposition=inline"))
    }

    @Test
    fun `download listener hits are always downloads`() {
        assertEquals(ResourceKind.APP, SnifferClassifier.classifyDownload("https://example.com/get?id=7", null, "tool.apk"))
        assertEquals(ResourceKind.ARCHIVE, SnifferClassifier.classifyDownload("https://example.com/get?id=7", "application/zip", "download"))
        assertEquals(ResourceKind.FILE, SnifferClassifier.classifyDownload("https://example.com/get?id=7", "application/octet-stream", null))
        assertEquals(ResourceKind.VIDEO, SnifferClassifier.classifyDownload("https://example.com/a.mp4", null, null))
    }

    @Test
    fun `file names come from the decoded last path segment or the host`() {
        assertEquals("my file.zip", SnifferClassifier.fileNameFromUrl("https://example.com/dl/my%20file.zip?x=1#y"))
        assertEquals("example.com", SnifferClassifier.fileNameFromUrl("https://Example.com/"))
        assertEquals("example.com", SnifferClassifier.fileNameFromUrl("https://example.com"))
    }

    @Test
    fun `host drops user info, port and case but keeps ipv6 brackets`() {
        assertEquals("example.com", SnifferClassifier.hostOf("https://user:pw@EXAMPLE.com:8443/path"))
        assertEquals("[::1]", SnifferClassifier.hostOf("http://[::1]:8080/x"))
        assertEquals("cdn.example.com", SnifferClassifier.hostOf("https://cdn.example.com?x=1"))
    }

    @Test
    fun `percent decoding handles multi-byte sequences and stray percent signs`() {
        assertEquals("电影 100%", SnifferClassifier.percentDecode("%E7%94%B5%E5%BD%B1%20100%"))
        assertEquals("50%off", SnifferClassifier.percentDecode("50%off"))
        assertEquals("plain", SnifferClassifier.percentDecode("plain"))
    }

    @Test
    fun `http detection is case-insensitive`() {
        assertTrue(SnifferClassifier.isHttp("HTTPS://example.com"))
        assertFalse(SnifferClassifier.isHttp("ftp://example.com"))
    }
}
