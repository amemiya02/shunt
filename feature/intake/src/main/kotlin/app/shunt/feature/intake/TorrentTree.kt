package app.shunt.feature.intake

import app.shunt.model.TorrentFileEntry

/** A torrent's file list arranged as folders, as shown in the Smart Probe sheet. */
internal sealed interface TorrentNode {
    val name: String
    /** Slash-separated path from the torrent root; "" for the root itself. */
    val path: String
    val size: Long

    class File(val entry: TorrentFileEntry, override val name: String, override val path: String) : TorrentNode {
        override val size: Long get() = entry.size
    }

    class Folder(override val name: String, override val path: String, val children: List<TorrentNode>) : TorrentNode {
        override val size: Long = children.sumOf { it.size }
        /** Indices of every file below this folder. */
        val fileIndices: IntArray = buildList { collect(this@Folder, this) }.toIntArray()
        val fileCount: Int get() = fileIndices.size
        val folderCount: Int = children.sumOf { if (it is Folder) 1 + it.folderCount else 0 }

        private companion object {
            fun collect(folder: Folder, into: MutableList<Int>) {
                for (child in folder.children) when (child) {
                    is File -> into += child.entry.index
                    is Folder -> into.addAll(child.fileIndices.asList())
                }
            }
        }
    }
}

internal enum class TreeSelection { ALL, NONE, PARTIAL }

/** One visible line of the flattened tree. */
internal data class TorrentRow(val node: TorrentNode, val depth: Int)

internal object TorrentTree {
    fun build(files: List<TorrentFileEntry>): TorrentNode.Folder {
        val root = MutableFolder("", "")
        for (entry in files) {
            val parts = entry.path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty()) {
                root.files += TorrentNode.File(entry, "#${entry.index}", "#${entry.index}")
                continue
            }
            var folder = root
            for (i in 0 until parts.lastIndex) {
                val name = parts[i]
                folder = folder.folders.getOrPut(name) { MutableFolder(name, join(folder.path, name)) }
            }
            folder.files += TorrentNode.File(entry, parts.last(), join(folder.path, parts.last()))
        }
        return root.freeze()
    }

    fun selectionOf(folder: TorrentNode.Folder, selected: Set<Int>): TreeSelection {
        if (folder.fileIndices.isEmpty()) return TreeSelection.NONE
        val count = folder.fileIndices.count { it in selected }
        return when (count) {
            0 -> TreeSelection.NONE
            folder.fileIndices.size -> TreeSelection.ALL
            else -> TreeSelection.PARTIAL
        }
    }

    /** Fully selected folders get cleared; empty or partial folders get fully selected. */
    fun toggleFolder(folder: TorrentNode.Folder, selected: Set<Int>): Set<Int> =
        if (selectionOf(folder, selected) == TreeSelection.ALL) selected - folder.fileIndices.toSet()
        else selected + folder.fileIndices.toSet()

    fun toggleFile(index: Int, selected: Set<Int>): Set<Int> =
        if (index in selected) selected - index else selected + index

    fun selectedBytes(files: List<TorrentFileEntry>, selected: Set<Int>): Long =
        files.sumOf { if (it.index in selected && it.size > 0) it.size else 0L }

    /** [NewTaskSpec.selectedFiles] form: null when everything is selected. */
    fun toSpecSelection(files: List<TorrentFileEntry>, selected: Set<Int>): List<Int>? =
        if (files.all { it.index in selected }) null else selected.sorted()

    fun flatten(root: TorrentNode.Folder, expanded: Set<String>): List<TorrentRow> {
        val rows = ArrayList<TorrentRow>()
        fun walk(folder: TorrentNode.Folder, depth: Int) {
            for (child in folder.children) {
                rows += TorrentRow(child, depth)
                if (child is TorrentNode.Folder && child.path in expanded) walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return rows
    }

    /** Opens the chain of lone top-level folders, and everything when the tree is small. */
    fun defaultExpanded(root: TorrentNode.Folder): Set<String> {
        if (root.folderCount <= SMALL_TREE_FOLDERS) return allFolders(root)
        val open = LinkedHashSet<String>()
        var folder = root
        while (true) {
            val only = folder.children.singleOrNull() as? TorrentNode.Folder ?: break
            open += only.path
            folder = only
        }
        return open
    }

    private fun allFolders(folder: TorrentNode.Folder): Set<String> = buildSet {
        for (child in folder.children) if (child is TorrentNode.Folder) {
            add(child.path)
            addAll(allFolders(child))
        }
    }

    private const val SMALL_TREE_FOLDERS = 8

    private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    private class MutableFolder(val name: String, val path: String) {
        val folders = LinkedHashMap<String, MutableFolder>()
        val files = ArrayList<TorrentNode.File>()

        fun freeze(): TorrentNode.Folder {
            val children = ArrayList<TorrentNode>(folders.size + files.size)
            folders.values.sortedWith(compareBy(NaturalOrder) { it.name }).mapTo(children) { it.freeze() }
            files.sortedWith(compareBy(NaturalOrder) { it.name }).let(children::addAll)
            return TorrentNode.Folder(name, path, children)
        }
    }
}

/** Case-insensitive ordering that compares digit runs by value, so "Ep 2" sorts before "Ep 10". */
internal object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i
                val sj = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }
}
