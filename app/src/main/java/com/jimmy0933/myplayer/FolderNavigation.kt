package com.jimmy0933.myplayer

/**
 * An Android MediaStore folder browser. It starts at the indexed-media storage
 * root and displays only the *immediate* subfolders, rather than flattening
 * every DCIM/Pictures/Movies descendant into a single list.
 *
 * All paths are RELATIVE_PATH values. This is not a raw filesystem explorer,
 * and inaccessible/non-media directories are intentionally not invented.
 */
object FolderNavigation {
    data class Child(val path: String, val name: String, val mediaCount: Int)

    fun normalize(raw: String): String {
        // Nearly every path is clean already; lists of thousands are normalized at once.
        val plain = raw.trim('/')
        if ('\\' !in plain && "//" !in plain && "/." !in plain && !plain.startsWith(".") &&
            plain.none { it.isWhitespace() }) return plain
        return clean(raw)
    }

    private fun clean(raw: String): String = raw.replace('\\', '/').split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .joinToString("/")

    fun parent(raw: String): String = normalize(raw).substringBeforeLast('/', "")

    fun isDirect(mediaPath: String, currentFolder: String): Boolean =
        normalize(mediaPath) == normalize(currentFolder)

    /** Total bytes per folder path, including everything in its subfolders. */
    fun sizes(entries: List<Pair<String, Long>>): Map<String, Long> {
        val totals = HashMap<String, Long>()
        for ((raw, size) in entries) {
            val parts = normalize(raw).split('/').filter { it.isNotEmpty() }
            var path = ""
            totals[""] = (totals[""] ?: 0L) + size
            for (part in parts) {
                path = if (path.isEmpty()) part else "$path/$part"
                totals[path] = (totals[path] ?: 0L) + size
            }
        }
        return totals
    }

    data class Crumb(val name: String, val path: String)

    /**
     * Root first, then every level down to [currentFolder]; each crumb is clickable.
     * [top]: the folder that comes right after the root, in the 收藏 tab.
     */
    fun breadcrumbs(currentFolder: String, rootName: String = "內部儲存空間", top: String = ""): List<Crumb> {
        val parts = normalize(currentFolder).split('/').filter { it.isNotEmpty() }
        val skipped = if (top.isNotEmpty() && isInside(currentFolder, top)) top.count { it == '/' } else 0
        return listOf(Crumb(rootName, "")) + parts.indices.drop(skipped).map { i ->
            Crumb(parts[i], parts.take(i + 1).joinToString("/"))
        }
    }

    /** One level up in the 收藏 tab: from the favorite itself ([top]) back to the list. */
    fun favoriteParent(folder: String, top: String): String =
        if (folder == top || !isInside(folder, top)) "" else parent(folder)

    /** [folders] in the [order] the user gave them; ones it does not know follow by name. */
    fun inOrder(folders: Set<String>, order: List<String>): List<String> =
        order.filter { it in folders }.distinct() + (folders - order.toSet())
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it: String -> it.substringAfterLast('/') }.thenBy { it })

    /** The favorite folders, in their order; ones without any file stay, so they can be removed. */
    fun favorites(mediaPaths: List<String>, folders: List<String>): List<Child> {
        val counts = folders.associateWithTo(LinkedHashMap()) { 0 }
        for (raw in mediaPaths) {
            var path = normalize(raw)
            while (path.isNotEmpty()) {
                counts[path]?.let { counts[path] = it + 1 }
                path = parent(path)
            }
        }
        return counts.map { (path, count) -> Child(path, path.substringAfterLast('/'), count) }
    }

    /**
     * Folder paths from a parent-linked tree (Drive): id -> (name, parent id).
     * Only folders that lead up to [rootId] get a path; the root itself is "".
     */
    fun treePaths(folders: Map<String, Pair<String, String?>>, rootId: String): Map<String, String> {
        val paths = hashMapOf(rootId to "")
        for (start in folders.keys) {
            val chain = mutableListOf<String>()
            var id: String? = start
            while (id != null && id !in paths && id !in chain) {
                chain += id
                id = folders[id]?.second
            }
            var path = id?.let { paths[it] } ?: continue
            for (step in chain.asReversed()) {
                val name = folders.getValue(step).first
                path = if (path.isEmpty()) name else "$path/$name"
                paths[step] = path
            }
        }
        return paths
    }

    /** True for [folder] itself and everything below it. */
    fun isInside(path: String, folder: String): Boolean {
        val p = normalize(path)
        val f = normalize(folder)
        return f.isEmpty() || p == f || p.startsWith("$f/")
    }

    /** [path] after its ancestor folder [from] became [to]. */
    fun rebase(path: String, from: String, to: String): String =
        normalize(normalize(to) + "/" + normalize(path).removePrefix(normalize(from)))

    /** Folder path without characters phone storage refuses, so it can be downloaded. */
    fun storable(path: String): String =
        normalize(path.replace(Regex("[<>:\"|?*\\p{Cntrl}]"), "_").split('/')
            .joinToString("/") { it.trim() })

    /** Path of folder [source] after giving it [name]; null if the name cannot be used. */
    fun renamed(source: String, name: String): String? {
        val clean = storable(name.trim().replace('/', '_').replace('\\', '_'))
        if (clean.isEmpty() || clean.all { it == '.' }) return null
        return normalize(parent(source) + "/" + clean)
    }

    /** [path], or "path (1)", "path (2)"… if that folder is already in [taken]. */
    fun freeFolder(path: String, taken: Set<String>): String =
        if (path !in taken) path
        else generateSequence(1) { it + 1 }.map { "$path ($it)" }.first { it !in taken }

    /** "name (1).ext", "name (2).ext"… */
    private fun numbered(name: String): Sequence<String> {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(1) { it + 1 }.map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
    }

    /** [name], or "name (1).ext", "name (2).ext"… if it is already in [taken]. */
    fun freeName(name: String, taken: Set<String>): String =
        if (name !in taken) name else numbered(name).first { it !in taken }

    /**
     * True if [present] (name to size) already holds a copy of this file: under its own
     * name, or as "name (1).ext" where a different file has that name.
     */
    fun hasCopy(name: String, size: Long, present: Set<Pair<String, Long>>): Boolean {
        if (name to size in present) return true
        val names = present.map { it.first }.toSet()
        return name in names && numbered(name).takeWhile { it in names }.any { it to size in present }
    }

    /** [folders] are known folder paths that are listed even when they hold no media. */
    fun children(mediaPaths: List<String>, currentFolder: String,
                 folders: Collection<String> = emptyList()): List<Child> {
        val current = normalize(currentFolder)
        val prefix = if (current.isEmpty()) "" else "$current/"
        val counts = mutableMapOf<String, Int>()
        for (raw in mediaPaths) {
            val path = normalize(raw)
            if (!path.startsWith(prefix)) continue
            val remainder = path.removePrefix(prefix)
            if (remainder.isEmpty()) continue
            val name = remainder.substringBefore('/')
            if (name.isEmpty()) continue
            val childPath = prefix + name
            counts[childPath] = (counts[childPath] ?: 0) + 1
        }
        for (raw in folders) {
            val path = normalize(raw)
            if (!path.startsWith(prefix)) continue
            val name = path.removePrefix(prefix).substringBefore('/')
            if (name.isNotEmpty()) counts.putIfAbsent(prefix + name, 0)
        }
        return counts.map { (path, count) ->
            Child(path, path.substringAfterLast('/'), count)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}

/** Remembers the last video played in each folder (local and cloud kept apart). */
object FolderMemory {
    internal const val PREFIX = "folder_last_video:"

    /** Preference key for [folder]; cloud folders use their own keys. */
    fun key(folder: String, cloud: Boolean): String =
        PREFIX + (if (cloud) "cloud:" else "local:") + FolderNavigation.normalize(folder)

    /** Grid position of [lastKey] among the folder's items, or null if it is not shown. */
    fun gridIndex(lastKey: String?, mediaKeys: List<String>, folderRows: Int): Int? {
        if (lastKey == null) return null
        val index = mediaKeys.indexOf(lastKey)
        return if (index < 0) null else index + folderRows
    }
}

/** The favorite folders in the user's order. Android's string sets have no order of their own. */
object FavoriteFolders {
    const val SET = "favorite_folders"
    const val ORDER = "favorite_folder_order"

    fun read(prefs: android.content.SharedPreferences): List<String> = FolderNavigation.inOrder(
        prefs.getStringSet(SET, emptySet()).orEmpty().toSet(),
        prefs.getString(ORDER, null).orEmpty().split('\n'))

    fun write(prefs: android.content.SharedPreferences, folders: List<String>) =
        prefs.edit().putStringSet(SET, folders.toSet())
            .putString(ORDER, folders.joinToString("\n")).apply()
}
