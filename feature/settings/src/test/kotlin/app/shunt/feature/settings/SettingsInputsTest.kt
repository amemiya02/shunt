package app.shunt.feature.settings

import app.shunt.model.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsInputsTest {
    @Test
    fun `speed limits format like the rest of the app and treat zero as unlimited`() {
        assertNull(SpeedLimits.format(0))
        assertNull(SpeedLimits.format(-5))
        assertEquals(Format.speed(1024L * 1024), SpeedLimits.format(1024))
        assertEquals(0, SpeedLimits.presets.first())
        assertTrue(SpeedLimits.presets.zipWithNext().all { (a, b) -> a < b })
    }

    @Test
    fun `custom speed limits must be positive whole numbers within range`() {
        assertEquals(1500, SpeedLimits.parseCustom(" 1500 "))
        assertNull(SpeedLimits.parseCustom(""))
        assertNull(SpeedLimits.parseCustom("0"))
        assertNull(SpeedLimits.parseCustom("1.5"))
        assertNull(SpeedLimits.parseCustom((SpeedLimits.MAX_KBPS + 1).toString()))
    }

    @Test
    fun `user agents reject header injection and absurd lengths`() {
        assertNull(UserAgents.issueOf("Mozilla/5.0 (Linux; Android 16) Shunt/1.0"))
        assertNull(UserAgents.issueOf(""))
        assertEquals(UserAgentIssue.CONTROL_CHARACTERS, UserAgents.issueOf("UA\r\nX-Injected: 1"))
        assertEquals(UserAgentIssue.CONTROL_CHARACTERS, UserAgents.issueOf("UA\u007f"))
        assertEquals(UserAgentIssue.TOO_LONG, UserAgents.issueOf("a".repeat(UserAgents.MAX_LENGTH + 1)))
    }

    @Test
    fun `slider values snap to steps from the start of the range`() {
        assertEquals(60, snapToStep(63f, 10..500, 10))
        assertEquals(70, snapToStep(65.1f, 10..500, 10))
        assertEquals(10, snapToStep(-20f, 10..500, 10))
        assertEquals(500, snapToStep(512f, 10..500, 10))
        assertEquals(7, snapToStep(6.6f, 1..32, 1))
    }

    @Test
    fun `vendors are recognised by manufacturer and sub-brand`() {
        assertEquals(Vendor.XIAOMI, Vendor.of("Xiaomi"))
        assertEquals(Vendor.XIAOMI, Vendor.of("POCO"))
        assertEquals(Vendor.OPPO, Vendor.of("OnePlus"))
        assertEquals(Vendor.OPPO, Vendor.of("realme"))
        assertEquals(Vendor.VIVO, Vendor.of("iQOO"))
        assertEquals(Vendor.HUAWEI, Vendor.of("HONOR"))
        assertEquals(Vendor.SAMSUNG, Vendor.of(" samsung "))
        assertEquals(Vendor.OTHER, Vendor.of("Google"))
        assertEquals("https://dontkillmyapp.com/xiaomi", Vendor.XIAOMI.guideUrl())
        assertEquals("https://dontkillmyapp.com/", Vendor.OTHER.guideUrl())
    }

    @Test
    fun `settings storage paths validate like the probe sheet`() {
        assertNull(StoragePaths.issueOf("/storage/emulated/0/Download/Shunt"))
        assertEquals(PathIssue.NOT_ABSOLUTE, StoragePaths.issueOf("Download"))
        assertEquals(PathIssue.SYSTEM_DIRECTORY, StoragePaths.issueOf("/proc/self"))
        assertEquals("/storage/ABCD-1234/Movies", StoragePaths.documentIdToPath("abcd-1234:Movies", "/storage/emulated/0"))
    }
}
