package app.shunt.system.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {
    @Test
    fun freeNameIsKept() {
        assertEquals("a.zip", FileNames.dedupe("a.zip") { false })
    }

    @Test
    fun takenNameGetsCounterBeforeExtension() {
        val taken = setOf("movie.mkv", "movie (1).mkv")
        assertEquals("movie (2).mkv", FileNames.dedupe("movie.mkv") { it in taken })
    }

    @Test
    fun existingCounterIsContinuedNotNested() {
        val taken = setOf("report (2).pdf")
        assertEquals("report (3).pdf", FileNames.dedupe("report (2).pdf") { it in taken })
    }

    @Test
    fun compoundExtensionsStayTogether() {
        assertEquals("src (1).tar.gz", FileNames.dedupe("src.tar.gz") { it == "src.tar.gz" })
    }

    @Test
    fun namesWithoutExtensionOrWithDotfileShape() {
        assertEquals("README (1)", FileNames.dedupe("README") { it == "README" })
        assertEquals(".bashrc (1)", FileNames.dedupe(".bashrc") { it == ".bashrc" })
    }

    @Test
    fun splitHandlesOddNames() {
        assertEquals("archive" to ".tar.xz", FileNames.split("archive.tar.xz"))
        assertEquals("v1.2 final" to "", FileNames.split("v1.2 final"))
        assertEquals("photo" to ".jpeg", FileNames.split("photo.jpeg"))
    }

    @Test
    fun foldersGetPlainCountersThatCanBeRecognisedAgain() {
        assertEquals("Linux ISO", FileNames.dedupeFolder("Linux ISO") { false })
        val taken = setOf("Linux ISO", "Linux ISO (1)")
        assertEquals("Linux ISO (2)", FileNames.dedupeFolder("Linux ISO") { it in taken })
        // A dot is not an extension in a folder name, and an existing counter is part of the name.
        assertEquals("ubuntu.iso (1)", FileNames.dedupeFolder("ubuntu.iso") { it == "ubuntu.iso" })
        assertEquals("Season (2) (1)", FileNames.dedupeFolder("Season (2)") { it == "Season (2)" })
        assertTrue(FileNames.isCounterFolder("Linux ISO (2)", "Linux ISO"))
        assertTrue(FileNames.isCounterFolder("Season (2) (1)", "Season (2)"))
        assertFalse(FileNames.isCounterFolder("Linux ISO", "Linux ISO"))
        assertFalse(FileNames.isCounterFolder("Other", "Linux ISO"))
        assertFalse(FileNames.isCounterFolder("Linux (1)", "Linux ISO"))
    }

    @Test
    fun longFolderNamesStillFitWithACounter() {
        val root = "种".repeat(84)
        val folder = FileNames.dedupeFolder(root) { it == root }
        assertTrue(folder.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(folder.endsWith(" (1)"))
        assertTrue(FileNames.isCounterFolder(folder, root))
    }

    @Test
    fun withExtensionReplacesStreamExtensions() {
        assertEquals("master.mp4", FileNames.withExtension("master.m3u8", "mp4"))
        assertEquals("clip.mp4", FileNames.withExtension("clip.MP4", "mp4").lowercase())
        assertEquals("episode 1.mp4", FileNames.withExtension("episode 1", "mp4"))
    }
}
