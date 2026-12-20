package app.shunt.system.media

import java.io.File
import java.io.RandomAccessFile

/** Identifies a stream artifact by its first bytes, to give it a truthful extension when remuxing is impossible. */
object ContainerSniffer {
    enum class Kind(val extension: String) { MPEG_TS("ts"), MP4("mp4"), ADTS("aac"), WEBM("webm"), UNKNOWN("bin") }

    /**
     * Extension for an artifact kept as it is: what its bytes say, else what the engine said it downloaded
     * ([container]: "ts", "fmp4" or "webm"). Audio side files get audio extensions (`m4a` for MP4).
     */
    fun extensionFor(kind: Kind, container: String, audio: Boolean): String = when (kind) {
        Kind.MP4 -> if (audio) "m4a" else "mp4"
        Kind.UNKNOWN -> when (container.lowercase()) {
            "webm" -> "webm"
            "ts" -> "ts"
            "fmp4" -> if (audio) "m4a" else "mp4"
            else -> if (audio) "m4a" else Kind.UNKNOWN.extension
        }
        else -> kind.extension
    }

    private val mp4Boxes = setOf("ftyp", "styp", "moof", "moov", "sidx", "free", "mdat", "emsg", "prft")

    fun sniff(file: File): Kind {
        val head = ByteArray(12)
        val probe = ByteArray(1)
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val read = raf.read(head)
                if (read < 4) return Kind.UNKNOWN
                val syncAt188 = raf.length() > 188 && run { raf.seek(188); raf.read(probe) == 1 && probe[0] == TS_SYNC }
                when {
                    head[0] == TS_SYNC && (raf.length() <= 188 || syncAt188) -> Kind.MPEG_TS
                    read >= 8 && String(head, 4, 4, Charsets.US_ASCII) in mp4Boxes -> Kind.MP4
                    head.take(4) == EBML_MAGIC -> Kind.WEBM
                    (head[0].toInt() and 0xff) == 0xff && (head[1].toInt() and 0xf6) == 0xf0 -> Kind.ADTS
                    else -> Kind.UNKNOWN
                }
            }
        } catch (e: java.io.IOException) {
            Kind.UNKNOWN
        }
    }

    private const val TS_SYNC: Byte = 0x47
    private val EBML_MAGIC = listOf<Byte>(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
}
