package com.katplus.app.data.storage

/**
 * Pure, Android-free rules for the user-visible audio library layout:
 * how a track maps to a file name, which category folder hosts the real
 * file (the "home"), and how same-named tracks are disambiguated within
 * one folder. Kept dependency-free so it is unit-testable on the JVM.
 */
object LibraryLayout {

    /** Which category folder holds the single real file for a track. */
    enum class Category { LIBRARY, LIKED, PLAYLIST }

    /** One track's contribution to a folder, used by [resolveNames]. */
    data class Item(val id: String, val base: String, val ext: String)

    /**
     * Strip characters forbidden / troublesome in FAT/exFAT/ext4 names on
     * Android, collapse whitespace, cap length so the full path stays under
     * common limits. Mirrors the old ExternalStorageManager.sanitizeName.
     */
    fun sanitize(s: String): String {
        val cleaned = s.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
        // K-43: a name made only of dots is a path segment, not a name.
        // `File(dir, "..")` resolves to the PARENT directory, so a playlist
        // called ".." (the name comes straight from the VK account, see
        // MusicRepositoryImpl.createPlaylist) placed its files in EMO/ instead
        // of EMO/Playlists/<name>. Slashes never survive the replace above, so
        // this is the only way out of the target directory.
        if (cleaned.isNotEmpty() && cleaned.all { it == '.' }) return "_"
        return cleaned.ifBlank { "untitled" }
    }

    /** "Artist - Title", sanitized (no extension). */
    fun baseName(artist: String, title: String): String = sanitize("$artist - $title")

    /** "Artist - Title.ext", sanitized. */
    fun fileName(artist: String, title: String, ext: String): String =
        "${baseName(artist, title)}.$ext"

    /** Visible "this is a link, not the original" marker for fallback links. */
    fun markedName(fileName: String): String = "↗ $fileName"

    /**
     * First name in "base.ext", "base (2).ext", "base (3).ext", ... that
     * [isTaken] rejects — the same suffix scheme placeDownloadedTrack and
     * [resolveNames] use. For writers that must never land on an existing
     * file: two different tracks can share "Artist - Title", and overwriting
     * the other one's home file destroys its bytes.
     */
    fun freeFileName(base: String, ext: String, isTaken: (String) -> Boolean): String {
        var name = "$base.$ext"
        var n = 2
        while (isTaken(name)) {
            name = "$base ($n).$ext"
            n++
        }
        return name
    }

    /**
     * Where the real file lives, by priority. Most tracks are in the library
     * so their home never moves. Null means the track belongs to no category
     * (caller should treat it as not-cached / nothing to place).
     */
    fun homeCategory(inLibrary: Boolean, isLiked: Boolean, inAnyPlaylist: Boolean): Category? =
        when {
            inLibrary -> Category.LIBRARY
            isLiked -> Category.LIKED
            inAnyPlaylist -> Category.PLAYLIST
            else -> null
        }

    /**
     * Final file names for all items destined for ONE folder, resolving
     * collisions deterministically: within a group sharing the same base,
     * items are ordered by id ascending; the first keeps the clean name,
     * later ones get " (2)", " (3)", ... So names are stable across rebuilds.
     */
    fun resolveNames(items: List<Item>): Map<String, String> {
        val out = HashMap<String, String>(items.size)
        items.groupBy { it.base }.forEach { (base, group) ->
            group.sortedBy { it.id }.forEachIndexed { idx, item ->
                val suffix = if (idx == 0) "" else " (${idx + 1})"
                out[item.id] = "$base$suffix.${item.ext}"
            }
        }
        return out
    }
}
