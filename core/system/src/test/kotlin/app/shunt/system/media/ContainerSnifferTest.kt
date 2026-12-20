package app.shunt.system.media

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ContainerSnifferTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(vararg head: Int): File =
        temp.newFile().apply { writeBytes(ByteArray(head.size) { head[it].toByte() } + ByteArray(32)) }

    @Test
    fun webmIsRecognisedByItsEbmlHeader() {
        assertEquals(ContainerSniffer.Kind.WEBM, ContainerSniffer.sniff(file(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x86, 0x81)))
        assertEquals("webm", ContainerSniffer.Kind.WEBM.extension)
    }

    @Test
    fun otherContainersStillSniff() {
        assertEquals(ContainerSniffer.Kind.MP4, ContainerSniffer.sniff(file(0, 0, 0, 0x18, 'f'.code, 't'.code, 'y'.code, 'p'.code)))
        assertEquals(ContainerSniffer.Kind.ADTS, ContainerSniffer.sniff(file(0xFF, 0xF1, 0x50, 0x80)))
        assertEquals(ContainerSniffer.Kind.UNKNOWN, ContainerSniffer.sniff(file(1, 2, 3, 4, 5, 6, 7, 8)))
    }

    @Test
    fun fallbackExtensionsAreTruthful() {
        assertEquals("webm", ContainerSniffer.extensionFor(ContainerSniffer.Kind.WEBM, "webm", audio = false))
        assertEquals("webm", ContainerSniffer.extensionFor(ContainerSniffer.Kind.WEBM, "webm", audio = true))
        // Unrecognised bytes fall back to what the engine downloaded, not to `.bin` / `.m4a`.
        assertEquals("webm", ContainerSniffer.extensionFor(ContainerSniffer.Kind.UNKNOWN, "webm", audio = false))
        assertEquals("webm", ContainerSniffer.extensionFor(ContainerSniffer.Kind.UNKNOWN, "webm", audio = true))
        assertEquals("m4a", ContainerSniffer.extensionFor(ContainerSniffer.Kind.MP4, "fmp4", audio = true))
        assertEquals("mp4", ContainerSniffer.extensionFor(ContainerSniffer.Kind.MP4, "fmp4", audio = false))
        assertEquals("aac", ContainerSniffer.extensionFor(ContainerSniffer.Kind.ADTS, "ts", audio = true))
        assertEquals("ts", ContainerSniffer.extensionFor(ContainerSniffer.Kind.MPEG_TS, "ts", audio = true))
        assertEquals("bin", ContainerSniffer.extensionFor(ContainerSniffer.Kind.UNKNOWN, "file", audio = false))
    }
}
