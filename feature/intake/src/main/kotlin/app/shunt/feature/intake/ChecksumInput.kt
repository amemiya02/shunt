package app.shunt.feature.intake

/** The optional "expected checksum" field: `sha256:<hex>`, `md5:<hex>`, bare hex or a `sha256sum` output line. */
internal sealed interface ChecksumInput {
    data object Empty : ChecksumInput

    data class Valid(val algorithm: Algorithm, val hex: String) : ChecksumInput {
        /** The form [app.shunt.model.NewTaskSpec.expectedChecksum] expects. */
        val normalized: String get() = "${algorithm.prefix}:$hex"
    }

    data class Invalid(val reason: Reason) : ChecksumInput

    enum class Algorithm(val prefix: String, val hexLength: Int, val label: String) {
        SHA256("sha256", 64, "SHA-256"),
        MD5("md5", 32, "MD5"),
    }

    enum class Reason { NOT_HEX, WRONG_LENGTH, UNSUPPORTED_ALGORITHM }

    companion object {
        fun parse(text: String): ChecksumInput {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return Empty
            // `sha256sum` prints "<hex>  <file name>"; only the digest matters.
            val token = trimmed.split(Regex("\\s+")).first()
            val colon = token.indexOf(':')
            if (colon >= 0) {
                val name = token.substring(0, colon).lowercase().replace("-", "").replace("_", "")
                val hex = token.substring(colon + 1).lowercase()
                val algorithm = Algorithm.entries.firstOrNull { it.prefix == name }
                    ?: return Invalid(Reason.UNSUPPORTED_ALGORITHM)
                return when {
                    !hex.isHex() -> Invalid(Reason.NOT_HEX)
                    hex.length != algorithm.hexLength -> Invalid(Reason.WRONG_LENGTH)
                    else -> Valid(algorithm, hex)
                }
            }
            val hex = token.lowercase()
            if (!hex.isHex()) return Invalid(Reason.NOT_HEX)
            return when (hex.length) {
                Algorithm.SHA256.hexLength -> Valid(Algorithm.SHA256, hex)
                Algorithm.MD5.hexLength -> Valid(Algorithm.MD5, hex)
                SHA1_HEX, SHA512_HEX -> Invalid(Reason.UNSUPPORTED_ALGORITHM)
                else -> Invalid(Reason.WRONG_LENGTH)
            }
        }

        private const val SHA1_HEX = 40
        private const val SHA512_HEX = 128

        private fun String.isHex() = isNotEmpty() && all { it in '0'..'9' || it in 'a'..'f' }
    }
}
