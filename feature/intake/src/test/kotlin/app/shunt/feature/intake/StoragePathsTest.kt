package app.shunt.feature.intake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoragePathsTest {
    private val primary = "/storage/emulated/0"

    @Test
    fun `tree document ids map to absolute paths`() {
        assertEquals("/storage/emulated/0/Download/Shunt", StoragePaths.documentIdToPath("primary:Download/Shunt", primary))
        assertEquals("/storage/emulated/0", StoragePaths.documentIdToPath("primary:", "$primary/"))
        assertEquals("/storage/emulated/0/Documents/Books", StoragePaths.documentIdToPath("home:Books", primary))
        assertEquals("/storage/1A2B-3C4D/Movies", StoragePaths.documentIdToPath("1a2b-3c4d:Movies/", primary))
    }

    @Test
    fun `ids without a file system location are rejected`() {
        assertNull(StoragePaths.documentIdToPath("raw:/storage/emulated/0/x", primary))
        assertNull(StoragePaths.documentIdToPath("downloads", primary))
        assertNull(StoragePaths.documentIdToPath(":Download", primary))
    }

    @Test
    fun `normalize collapses and trims slashes`() {
        assertEquals("/storage/emulated/0/Download", StoragePaths.normalize(" /storage//emulated/0/Download/ "))
        assertEquals("/", StoragePaths.normalize("//"))
    }

    @Test
    fun `issues are reported for unusable paths`() {
        assertNull(StoragePaths.issueOf("/storage/emulated/0/Download/Shunt"))
        assertEquals(PathIssue.EMPTY, StoragePaths.issueOf("   "))
        assertEquals(PathIssue.NOT_ABSOLUTE, StoragePaths.issueOf("Download/Shunt"))
        assertEquals(PathIssue.INVALID_CHARACTERS, StoragePaths.issueOf("/storage/emulated/0/a:b"))
        assertEquals(PathIssue.INVALID_CHARACTERS, StoragePaths.issueOf("/storage/emulated/0/../../system"))
        assertEquals(PathIssue.SYSTEM_DIRECTORY, StoragePaths.issueOf("/"))
        assertEquals(PathIssue.SYSTEM_DIRECTORY, StoragePaths.issueOf("/system/app"))
        assertNull(StoragePaths.issueOf("/systematic"))
    }
}
