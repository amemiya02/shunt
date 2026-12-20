package app.shunt.system.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChecksumsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val sha256Abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val md5Abc = "900150983cd24fb0d6963f7d28e17f72"

    @Test
    fun parsesPrefixedForms() {
        assertEquals(ExpectedChecksum(ChecksumAlgorithm.SHA256, sha256Abc), Checksums.parse("sha256:$sha256Abc"))
        assertEquals(ExpectedChecksum(ChecksumAlgorithm.SHA256, sha256Abc), Checksums.parse("SHA-256=${sha256Abc.uppercase()}"))
        assertEquals(ExpectedChecksum(ChecksumAlgorithm.MD5, md5Abc), Checksums.parse("  md5: $md5Abc "))
    }

    @Test
    fun infersAlgorithmFromBareHexLength() {
        assertEquals(ChecksumAlgorithm.SHA256, Checksums.parse(sha256Abc)?.algorithm)
        assertEquals(ChecksumAlgorithm.MD5, Checksums.parse(md5Abc)?.algorithm)
    }

    @Test
    fun rejectsMalformedValues() {
        assertNull(Checksums.parse(""))
        assertNull(Checksums.parse("sha256:abc"))
        assertNull(Checksums.parse("md5:$sha256Abc"))
        assertNull(Checksums.parse("sha1:$md5Abc"))
        assertNull(Checksums.parse("zz" + sha256Abc.drop(2)))
    }

    @Test
    fun canonicalFormRoundTrips() {
        assertEquals("sha256:$sha256Abc", Checksums.parse(sha256Abc.uppercase()).toString())
        assertEquals("sha256:$sha256Abc", Checksums.normalizeSha256(sha256Abc))
        assertNull(Checksums.normalizeSha256(md5Abc))
    }

    @Test
    fun computesKnownDigests() = runTest {
        val file = temp.newFile("abc.txt").apply { writeText("abc") }
        assertEquals(sha256Abc, Checksums.compute(file, ChecksumAlgorithm.SHA256))
        assertEquals(md5Abc, Checksums.compute(file, ChecksumAlgorithm.MD5))
    }

    @Test
    fun matchingIsCaseInsensitive() {
        val expected = Checksums.parse("md5:$md5Abc")!!
        assertTrue(expected.matches(md5Abc.uppercase()))
        assertFalse(expected.matches("0".repeat(32)))
    }
}
