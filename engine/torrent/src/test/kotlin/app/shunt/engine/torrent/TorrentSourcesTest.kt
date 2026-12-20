package app.shunt.engine.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class TorrentSourcesTest {

    @Test
    fun magnetLinks() {
        assertEquals(SourceKind.MAGNET, TorrentSources.classify("magnet:?xt=urn:btih:dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c"))
        assertEquals(SourceKind.MAGNET, TorrentSources.classify("  MAGNET:?xt=urn:btmh:1220abc&dn=x "))
        assertNull(TorrentSources.classify("magnet:"))
    }

    @Test
    fun localTorrentFiles() {
        assertEquals(SourceKind.LOCAL_FILE, TorrentSources.classify("/storage/emulated/0/Download/ubuntu.torrent"))
        assertEquals(SourceKind.LOCAL_FILE, TorrentSources.classify("file:///sdcard/Download/a%20b.TORRENT"))
        assertNull(TorrentSources.classify("/storage/emulated/0/Download/ubuntu.iso"))
        assertNull(TorrentSources.classify("relative/ubuntu.torrent"))
        assertNull(TorrentSources.classify("content://media/external/file/12"))
    }

    @Test
    fun remoteTorrentFilesAreRecognisedByPath() {
        assertEquals(SourceKind.REMOTE_FILE, TorrentSources.classify("https://releases.example.org/ubuntu.torrent"))
        assertEquals(SourceKind.REMOTE_FILE, TorrentSources.classify("http://example.org/dl/x.torrent?token=1#frag"))
        assertNull(TorrentSources.classify("https://example.org/download?file=x.torrent"))
        assertNull(TorrentSources.classify("https://example.org/video.mp4"))
        assertNull(TorrentSources.classify("ftp://example.org/x.torrent"))
    }

    @Test
    fun localFileDecodesFileUrls() {
        assertEquals(File("/sdcard/Download/a b.torrent"), TorrentSources.localFile("file:///sdcard/Download/a%20b.torrent"))
        assertEquals(File("/sdcard/x.torrent"), TorrentSources.localFile("/sdcard/x.torrent"))
        assertEquals(File("/sdcard/a b [1].torrent"), TorrentSources.localFile("file:///sdcard/a b [1].torrent"))
    }
}
