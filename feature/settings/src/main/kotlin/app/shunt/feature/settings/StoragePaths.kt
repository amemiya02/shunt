package app.shunt.feature.settings

internal enum class PathIssue { EMPTY, NOT_ABSOLUTE, INVALID_CHARACTERS, SYSTEM_DIRECTORY }

/** Pure helpers for the "save to" directory: SAF tree ids to paths, and syntax checks for typed paths. */
internal object StoragePaths {
    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    private val volumeId = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")
    private val forbidden = Regex("""[\u0000-\u001f:*?"<>|\\]""")
    private val systemRoots = listOf("/proc", "/sys", "/dev", "/system", "/vendor", "/apex", "/product", "/odm", "/etc", "/bin")

    /**
     * Maps an external-storage tree document id (`primary:Download/Shunt`, `1A2B-3C4D:Movies`, `home:Books`)
     * to an absolute path. Returns null for ids that do not name a real file-system location.
     */
    fun documentIdToPath(documentId: String, primaryRoot: String): String? {
        val colon = documentId.indexOf(':')
        if (colon <= 0) return null
        val volume = documentId.substring(0, colon)
        val relative = documentId.substring(colon + 1).trim('/')
        val base = when {
            volume.equals("primary", ignoreCase = true) -> primaryRoot.trimEnd('/')
            volume.equals("home", ignoreCase = true) -> primaryRoot.trimEnd('/') + "/Documents"
            volume.matches(volumeId) -> "/storage/${volume.uppercase()}"
            else -> return null
        }
        return if (relative.isEmpty()) base else "$base/$relative"
    }

    /** Collapses repeated and trailing slashes. */
    fun normalize(path: String): String {
        val collapsed = path.trim().replace(Regex("/{2,}"), "/")
        return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
    }

    fun issueOf(path: String): PathIssue? {
        val normalized = normalize(path)
        return when {
            normalized.isEmpty() -> PathIssue.EMPTY
            !normalized.startsWith('/') -> PathIssue.NOT_ABSOLUTE
            normalized.contains(forbidden) -> PathIssue.INVALID_CHARACTERS
            normalized.split('/').any { it == ".." || it == "." } -> PathIssue.INVALID_CHARACTERS
            normalized == "/" || systemRoots.any { normalized == it || normalized.startsWith("$it/") } -> PathIssue.SYSTEM_DIRECTORY
            else -> null
        }
    }
}
