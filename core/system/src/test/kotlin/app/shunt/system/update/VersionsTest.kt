package app.shunt.system.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionsTest {
    @Test
    fun newerNumbersWin() {
        assertTrue(Versions.isNewer("v1.2.4", "1.2.3"))
        assertTrue(Versions.isNewer("v1.10.0", "1.9.9"))
        assertTrue(Versions.isNewer("v2.0.0", "1.99.99"))
        assertFalse(Versions.isNewer("v1.2.3", "1.2.3"))
        assertFalse(Versions.isNewer("v1.2.2", "1.2.3"))
    }

    @Test
    fun missingComponentsCountAsZero() {
        assertFalse(Versions.isNewer("v1.2", "1.2.0"))
        assertTrue(Versions.isNewer("v1.2.0.1", "1.2"))
    }

    @Test
    fun releaseRanksAbovePreRelease() {
        assertTrue(Versions.isNewer("v1.0.0", "1.0.0-beta.2"))
        assertFalse(Versions.isNewer("v1.0.0-rc.1", "1.0.0"))
        assertTrue(Versions.isNewer("v1.0.0-beta.11", "1.0.0-beta.2"))
        assertTrue(Versions.isNewer("v1.0.0-rc.1", "1.0.0-beta.9"))
    }

    @Test
    fun buildMetadataIsIgnored() {
        assertFalse(Versions.isNewer("v1.0.0+build.7", "1.0.0"))
    }

    @Test
    fun unparsableVersionsNeverOfferAnUpdate() {
        assertNull(Versions.parse("nightly"))
        assertFalse(Versions.isNewer("nightly", "1.0.0"))
        assertFalse(Versions.isNewer("v9.0.0", "dev"))
    }

    @Test
    fun displayStripsThePrefix() {
        assertEquals("1.4.0", Versions.display("v1.4.0"))
    }
}

class ReleaseAssetsTest {
    private val assets = listOf(
        ReleaseAsset("shunt-1.2.0-arm64-v8a.apk", "u/arm64", 10),
        ReleaseAsset("shunt-1.2.0-armeabi-v7a.apk", "u/v7a", 9),
        ReleaseAsset("shunt-1.2.0-x86_64.apk", "u/x86_64", 11),
        ReleaseAsset("shunt-1.2.0-universal.apk", "u/universal", 30),
        ReleaseAsset("checksums.txt", "u/sums", 1),
    )

    @Test
    fun picksThePrimaryAbi() {
        assertEquals("u/arm64", ReleaseAssets.select(assets, listOf("arm64-v8a", "armeabi-v7a"))?.url)
        assertEquals("u/x86_64", ReleaseAssets.select(assets, listOf("x86_64", "arm64-v8a"))?.url)
    }

    @Test
    fun fallsBackToUniversal() {
        assertEquals("u/universal", ReleaseAssets.select(assets, listOf("riscv64"))?.url)
        assertEquals("u/universal", ReleaseAssets.select(assets, emptyList())?.url)
    }

    @Test
    fun noApkMeansNoUpdate() {
        assertNull(ReleaseAssets.select(listOf(ReleaseAsset("notes.md", "u", 1)), listOf("arm64-v8a")))
        assertNull(ReleaseAssets.select(assets.filter { "universal" !in it.name }, listOf("riscv64")))
    }
}
