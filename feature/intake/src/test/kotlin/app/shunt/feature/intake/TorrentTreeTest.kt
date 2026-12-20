package app.shunt.feature.intake

import app.shunt.model.TorrentFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TorrentTreeTest {
    private val files = listOf(
        TorrentFileEntry(0, "Show/Season 1/Ep 10.mkv", 1_000),
        TorrentFileEntry(1, "Show/Season 1/Ep 2.mkv", 900),
        TorrentFileEntry(2, "Show/Season 2/Ep 1.mkv", 1_100),
        TorrentFileEntry(3, "Show/notes.txt", 10),
        TorrentFileEntry(4, "Show/Season 1/subs/en.srt", 5),
    )

    private fun folder(root: TorrentNode.Folder, path: String): TorrentNode.Folder {
        var node: TorrentNode.Folder = root
        for (part in path.split('/')) node = node.children.filterIsInstance<TorrentNode.Folder>().single { it.name == part }
        return node
    }

    @Test
    fun `build nests folders, sorts folders first and orders numbers naturally`() {
        val root = TorrentTree.build(files)
        assertEquals(listOf("Show"), root.children.map { it.name })
        val show = folder(root, "Show")
        assertEquals(listOf("Season 1", "Season 2", "notes.txt"), show.children.map { it.name })
        val season1 = folder(root, "Show/Season 1")
        assertEquals(listOf("subs", "Ep 2.mkv", "Ep 10.mkv"), season1.children.map { it.name })
        assertEquals("Show/Season 1/Ep 10.mkv", season1.children.last().path)
    }

    @Test
    fun `folder sizes, file indices and counts aggregate their subtree`() {
        val root = TorrentTree.build(files)
        assertEquals(3_015L, root.size)
        val season1 = folder(root, "Show/Season 1")
        assertEquals(1_905L, season1.size)
        assertEquals(setOf(0, 1, 4), season1.fileIndices.toSet())
        assertEquals(3, season1.fileCount)
        assertEquals(4, root.folderCount)
    }

    @Test
    fun `backslashes, dot segments and empty paths are tolerated`() {
        val root = TorrentTree.build(
            listOf(
                TorrentFileEntry(0, "Album\\./disc1\\01.flac", 1),
                TorrentFileEntry(1, "", 2),
            ),
        )
        assertEquals(listOf("Album", "#1"), root.children.map { it.name })
        assertEquals("Album/disc1/01.flac", (folder(root, "Album/disc1").children.single()).path)
    }

    @Test
    fun `selection state of a folder reflects its files`() {
        val season1 = folder(TorrentTree.build(files), "Show/Season 1")
        assertEquals(TreeSelection.NONE, TorrentTree.selectionOf(season1, emptySet()))
        assertEquals(TreeSelection.PARTIAL, TorrentTree.selectionOf(season1, setOf(0, 2)))
        assertEquals(TreeSelection.ALL, TorrentTree.selectionOf(season1, setOf(0, 1, 4, 3)))
    }

    @Test
    fun `toggling a folder selects partial folders and clears full ones`() {
        val season1 = folder(TorrentTree.build(files), "Show/Season 1")
        val partial = setOf(0, 3)
        val all = TorrentTree.toggleFolder(season1, partial)
        assertEquals(setOf(0, 1, 3, 4), all)
        assertEquals(setOf(3), TorrentTree.toggleFolder(season1, all))
    }

    @Test
    fun `toggling a file flips only that file`() {
        assertEquals(setOf(1, 2), TorrentTree.toggleFile(3, setOf(1, 2, 3)))
        assertEquals(setOf(1, 3), TorrentTree.toggleFile(3, setOf(1)))
    }

    @Test
    fun `selected bytes ignore unknown sizes`() {
        val withUnknown = files + TorrentFileEntry(5, "Show/extra.bin", -1)
        assertEquals(2_000L, TorrentTree.selectedBytes(withUnknown, setOf(1, 2, 5)))
        assertEquals(0L, TorrentTree.selectedBytes(withUnknown, emptySet()))
    }

    @Test
    fun `spec selection is null when everything is selected, otherwise sorted indices`() {
        assertNull(TorrentTree.toSpecSelection(files, setOf(4, 3, 2, 1, 0)))
        assertEquals(listOf(0, 2, 4), TorrentTree.toSpecSelection(files, setOf(4, 0, 2)))
        assertEquals(emptyList<Int>(), TorrentTree.toSpecSelection(files, emptySet()))
    }

    @Test
    fun `flatten only descends into expanded folders`() {
        val root = TorrentTree.build(files)
        val collapsed = TorrentTree.flatten(root, emptySet())
        assertEquals(listOf("Show" to 0), collapsed.map { it.node.name to it.depth })

        val open = TorrentTree.flatten(root, setOf("Show", "Show/Season 1"))
        assertEquals(
            listOf("Show" to 0, "Season 1" to 1, "subs" to 2, "Ep 2.mkv" to 2, "Ep 10.mkv" to 2, "Season 2" to 1, "notes.txt" to 1),
            open.map { it.node.name to it.depth },
        )
    }

    @Test
    fun `small trees open completely`() {
        val root = TorrentTree.build(files)
        assertEquals(setOf("Show", "Show/Season 1", "Show/Season 1/subs", "Show/Season 2"), TorrentTree.defaultExpanded(root))
    }

    @Test
    fun `large trees open only the chain of lone top folders`() {
        val many = (1..12).map { TorrentFileEntry(it, "Pack/Inner/Folder $it/file.bin", 1) }
        val root = TorrentTree.build(many)
        assertEquals(setOf("Pack", "Pack/Inner"), TorrentTree.defaultExpanded(root))
    }

    @Test
    fun `natural order compares digit runs by value and ignores case`() {
        val sorted = listOf("ep10", "Ep2", "ep1", "EP01a", "ep001", "b", "A").sortedWith(NaturalOrder)
        assertEquals(listOf("A", "b", "ep001", "ep1", "EP01a", "Ep2", "ep10"), sorted)
        assertTrue(NaturalOrder.compare("Ep 2", "Ep 10") < 0)
        assertTrue(NaturalOrder.compare("file9.txt", "file10.txt") < 0)
        assertTrue(NaturalOrder.compare("ABC", "abd") < 0)
        assertEquals(0, NaturalOrder.compare("same", "same"))
        // Equal values with different padding still get a stable, non-zero order.
        assertTrue(NaturalOrder.compare("ep001", "ep1") != 0)
    }
}
