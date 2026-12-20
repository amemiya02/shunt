package app.shunt.feature.intake

import app.shunt.feature.intake.ChecksumInput.Algorithm
import app.shunt.feature.intake.ChecksumInput.Reason
import org.junit.Assert.assertEquals
import org.junit.Test

class ChecksumInputTest {
    private val sha256 = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
    private val md5 = "d41d8cd98f00b204e9800998ecf8427e"

    @Test
    fun `blank input is empty`() {
        assertEquals(ChecksumInput.Empty, ChecksumInput.parse(""))
        assertEquals(ChecksumInput.Empty, ChecksumInput.parse("  \n "))
    }

    @Test
    fun `prefixed digests are recognised and normalised`() {
        val valid = ChecksumInput.parse("SHA-256:${sha256.uppercase()}") as ChecksumInput.Valid
        assertEquals(Algorithm.SHA256, valid.algorithm)
        assertEquals("sha256:$sha256", valid.normalized)
        assertEquals("md5:$md5", (ChecksumInput.parse("md5:$md5") as ChecksumInput.Valid).normalized)
        assertEquals(Algorithm.SHA256, (ChecksumInput.parse("sha_256:$sha256") as ChecksumInput.Valid).algorithm)
    }

    @Test
    fun `bare hex is classified by length`() {
        assertEquals(ChecksumInput.Valid(Algorithm.SHA256, sha256), ChecksumInput.parse(sha256))
        assertEquals(ChecksumInput.Valid(Algorithm.MD5, md5), ChecksumInput.parse(" $md5 "))
    }

    @Test
    fun `sha256sum output lines keep only the digest`() {
        assertEquals(ChecksumInput.Valid(Algorithm.SHA256, sha256), ChecksumInput.parse("$sha256  ubuntu-26.04-desktop-amd64.iso"))
    }

    @Test
    fun `invalid input reports why`() {
        assertEquals(ChecksumInput.Invalid(Reason.NOT_HEX), ChecksumInput.parse("xyz"))
        assertEquals(ChecksumInput.Invalid(Reason.NOT_HEX), ChecksumInput.parse("sha256:"))
        assertEquals(ChecksumInput.Invalid(Reason.WRONG_LENGTH), ChecksumInput.parse("abc123"))
        assertEquals(ChecksumInput.Invalid(Reason.WRONG_LENGTH), ChecksumInput.parse("md5:$sha256"))
        assertEquals(ChecksumInput.Invalid(Reason.UNSUPPORTED_ALGORITHM), ChecksumInput.parse("sha1:da39a3ee5e6b4b0d3255bfef95601890afd80709"))
        assertEquals(ChecksumInput.Invalid(Reason.UNSUPPORTED_ALGORITHM), ChecksumInput.parse("da39a3ee5e6b4b0d3255bfef95601890afd80709"))
        assertEquals(ChecksumInput.Invalid(Reason.UNSUPPORTED_ALGORITHM), ChecksumInput.parse("a".repeat(128)))
    }
}
