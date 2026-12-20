package app.shunt.engine.torrent

import app.shunt.engine.EngineConfig
import app.shunt.model.ErrorCode
import app.shunt.model.TorrentFileEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EngineRulesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun proxyParsing() {
        assertNull(ProxySpec.parse(""))
        assertNull(ProxySpec.parse("ftp://host:21"))
        assertNull(ProxySpec.parse("socks5://:1080"))
        assertEquals(ProxySpec(ProxySpec.Type.SOCKS5, "127.0.0.1", 1080), ProxySpec.parse("socks5://127.0.0.1:1080"))
        assertEquals(ProxySpec(ProxySpec.Type.SOCKS5, "proxy", 1080), ProxySpec.parse("socks5h://proxy"))
        assertEquals(ProxySpec(ProxySpec.Type.HTTP, "proxy.lan", 8080), ProxySpec.parse(" http://proxy.lan "))
        assertEquals(ProxySpec(ProxySpec.Type.SOCKS4, "::1", 9050), ProxySpec.parse("socks4://[::1]:9050"))
        assertEquals(
            ProxySpec(ProxySpec.Type.SOCKS5, "h", 1, "user", "p@ss:word"),
            ProxySpec.parse("socks5://user:p%40ss%3Aword@h:1"),
        )
    }

    @Test
    fun connectionLimitsHalveWhenHot() {
        val cool = EngineConfig(torrentMaxConnections = 60)
        assertEquals(60, SessionSettings.perTorrentConnections(cool))
        assertEquals(180, SessionSettings.globalConnections(cool))
        val hot = cool.copy(thermalThrottle = true)
        assertEquals(30, SessionSettings.perTorrentConnections(hot))
        assertEquals(90, SessionSettings.globalConnections(hot))
        assertEquals(4, SessionSettings.perTorrentConnections(EngineConfig(torrentMaxConnections = 0)))
        assertEquals(60_000L, SessionSettings.resumeIntervalMs(hot))
        assertEquals(30_000L, SessionSettings.resumeIntervalMs(cool))
        assertEquals(Int.MAX_VALUE, SessionSettings.rateLimit(Long.MAX_VALUE))
        assertEquals(0, SessionSettings.rateLimit(-5))
    }

    @Test
    fun errorClassification() {
        assertEquals(ErrorCode.DISK_FULL, TorrentErrors.classify(28, "No space left on device", fileError = true))
        assertEquals(ErrorCode.DISK_FULL, TorrentErrors.classify(122, "Disk quota exceeded", fileError = true))
        assertEquals(ErrorCode.DISK_FULL, TorrentErrors.classify(9999, "write: No space left on device", fileError = false))
        assertEquals(ErrorCode.PERMISSION, TorrentErrors.classify(13, "Permission denied", fileError = true))
        assertEquals(ErrorCode.PERMISSION, TorrentErrors.classify(30, "Read-only file system", fileError = true))
        assertEquals(ErrorCode.IO, TorrentErrors.classify(5, "Input/output error", fileError = true))
        // libtorrent's own error numbering overlaps errno values; only file errors trust the number.
        assertEquals(ErrorCode.UNKNOWN, TorrentErrors.classify(28, "invalid piece size", fileError = false))
    }

    private fun meta() = TorrentMeta(
        name = "pack",
        pieceLength = 16,
        numPieces = 8,
        files = listOf(
            MetaFile(0, "pack/a.mkv", 40, 0, pad = false, firstPiece = 0, lastPiece = 2),
            MetaFile(1, "pack/.pad/8", 8, 40, pad = true, firstPiece = 2, lastPiece = 2),
            MetaFile(2, "pack/b.srt", 0, 48, pad = false, firstPiece = 3, lastPiece = 2),
            MetaFile(3, "pack/c/d.bin", 80, 48, pad = false, firstPiece = 3, lastPiece = 7),
        ),
    )

    @Test
    fun metadataSelection() {
        val meta = meta()
        assertEquals(120L, meta.payloadSize)
        assertEquals(
            listOf(TorrentFileEntry(0, "pack/a.mkv", 40), TorrentFileEntry(2, "pack/b.srt", 0), TorrentFileEntry(3, "pack/c/d.bin", 80)),
            meta.entries(),
        )
        assertEquals(120L, meta.selectedBytes(null))
        assertEquals(40L, meta.selectedBytes(listOf(0, 1)))
        assertArrayEquals(byteArrayOf(4, 0, 4, 4), meta.priorities(null))
        assertArrayEquals(byteArrayOf(0, 0, 0, 4), meta.priorities(listOf(3, 42)))
        assertFalse(meta.isSelected(1, null))
        assertFalse(meta.isSelected(9, null))
        assertTrue(meta.isSelected(3, listOf(3)))
        assertEquals(setOf(0, 2, 3, 7), meta.edgePieces(null))
        assertEquals(setOf(3, 7), meta.edgePieces(listOf(2, 3)))
    }

    @Test
    fun rootNameIsTheFirstPathComponentOnDisk() {
        assertEquals("pack", meta().rootName)
        // The info dictionary's name and the paths can disagree; the task must be named after what lands on disk.
        val renamed = TorrentMeta("Show: S01", 16, 1, listOf(MetaFile(0, "Show_ S01/e01.mkv", 10, 0, pad = false, firstPiece = 0, lastPiece = 0)))
        assertEquals("Show_ S01", renamed.rootName)
        val single = TorrentMeta("movie.mkv", 16, 1, listOf(MetaFile(0, "movie.mkv", 10, 0, pad = false, firstPiece = 0, lastPiece = 0)))
        assertEquals("movie.mkv", single.rootName)
        val padFirst = TorrentMeta(
            "pack", 16, 2,
            listOf(
                MetaFile(0, ".pad/6", 6, 0, pad = true, firstPiece = 0, lastPiece = 0),
                MetaFile(1, "pack/a.bin", 10, 6, pad = false, firstPiece = 0, lastPiece = 1),
            ),
        )
        assertEquals("pack", padFirst.rootName)
        assertEquals("empty", TorrentMeta("empty", 16, 0, emptyList()).rootName)
    }

    @Test
    fun payloadDeletionStaysInsideSaveDirectory() {
        val save = tmp.newFolder("Download")
        val meta = meta()
        File(save, "pack/c").mkdirs()
        File(save, "pack/a.mkv").writeText("a")
        File(save, "pack/c/d.bin").writeText("d")
        File(save, "pack/keep.txt").writeText("user file")
        File(save, ".abcd.parts").writeText("p")
        File(save, "other.mp4").writeText("unrelated")
        PayloadFiles.delete(save, meta, listOf("abcd"))
        assertFalse(File(save, "pack/a.mkv").exists())
        assertFalse(File(save, "pack/c").exists())
        assertFalse(File(save, ".abcd.parts").exists())
        assertTrue(File(save, "pack/keep.txt").exists())
        assertTrue(File(save, "other.mp4").exists())
        assertTrue(save.isDirectory)
    }

    @Test
    fun payloadDeletionRemovesEmptyRootFolder() {
        val save = tmp.newFolder("Movies")
        File(save, "pack/c").mkdirs()
        File(save, "pack/a.mkv").writeText("a")
        File(save, "pack/c/d.bin").writeText("d")
        PayloadFiles.delete(save, meta(), emptyList())
        assertFalse(File(save, "pack").exists())
        assertTrue(save.isDirectory)
    }

    @Test
    fun atomicWriteReplacesTarget() {
        val target = File(tmp.root, "state/torrent.fastresume")
        AtomicFiles.write(target, byteArrayOf(1, 2, 3))
        AtomicFiles.write(target, byteArrayOf(4))
        assertArrayEquals(byteArrayOf(4), target.readBytes())
        assertFalse(File(target.parentFile, "torrent.fastresume.tmp").exists())
    }
}
