package com.katplus.app.data.storage

/**
 * Which files of the legacy numbered `_audio` pool may be deleted once the named
 * layout has been built (K-08).
 *
 * The migration used to end with an unconditional `audioPoolDir.listFiles().forEach {
 * it.delete() }`. That assumed every byte in the pool had been copied into the new
 * named tree — an assumption the *rebuild* does not guarantee, because it only homes
 * tracks that belong to a collection (`LibraryLayout.homeCategory` returns null for a
 * cached track that is in no library/liked/playlist). Two concrete ways that loses
 * data:
 *
 *  * a track that was cached by playback or prefetch but never added to anything is
 *    skipped by the rebuild, so its only copy is the pool file — which step 4 then
 *    deletes, while the row keeps `isCached=1` and a path to a file that no longer
 *    exists;
 *  * a row demoted in step 1 for a transient reason (unreadable metadata this launch)
 *    is not rebuilt either, and its pool file goes the same way.
 *
 * So the sweep is no longer "delete the pool", it is "delete the pool files whose
 * bytes are provably also in the named tree". Proof requires the same track id, the
 * same extension and the same byte length — size alone is not proof, and neither is
 * the id alone. Anything that cannot be proven stays on disk; a leftover pool file
 * costs space, a deleted live file costs a re-download at best.
 *
 * Pure Kotlin, no Android types: it is unit-tested on the JVM (PoolSweepTest) and in CI.
 */
object PoolSweep {

    /** A file in the pool directory: pool names are `<sanitized track id>.<ext>`. */
    data class PoolFile(val name: String, val size: Long)

    /**
     * A cached track row that currently points at a real file, with that file's size.
     * [path] is absolute; rows whose file is missing must not be passed in.
     */
    data class HomedFile(val trackId: String, val path: String, val size: Long)

    data class Plan(
        /** Duplicates: safe to delete. */
        val deletable: List<String>,
        /** The row still points INTO the pool — that file is the live copy. */
        val keepLive: List<String>,
        /** A row exists, but extension or length differs: not provably the same bytes. */
        val keepDifferent: List<String>,
        /** No cached row refers to this name at all. */
        val keepOrphan: List<String>,
    ) {
        val keep: List<String> get() = keepLive + keepDifferent + keepOrphan
        val total: Int get() = deletable.size + keep.size
    }

    /**
     * The pool filename stem for a track id. Mirrors what the downloader writes
     * (`StorageMigration.placeDownloadedTrack` / `audioPoolProbe`): `/` and `:` are
     * the only characters that appear in ids and are not valid in a file name.
     */
    fun poolBaseName(trackId: String): String = trackId.replace('/', '_').replace(':', '_')

    /**
     * @param poolDirPath absolute path of the pool directory (no trailing separator)
     */
    fun plan(pool: List<PoolFile>, homed: List<HomedFile>, poolDirPath: String): Plan {
        val poolPrefix = normalize(poolDirPath).trimEnd('/') + "/"
        // One row per id; localFilePath is per-row, so duplicates only appear if callers
        // pass the same id twice.
        val byBase = HashMap<String, HomedFile>(homed.size)
        for (h in homed) byBase[poolBaseName(h.trackId)] = h

        val deletable = ArrayList<String>()
        val keepLive = ArrayList<String>()
        val keepDifferent = ArrayList<String>()
        val keepOrphan = ArrayList<String>()

        for (file in pool.sortedBy { it.name }) {
            val dot = file.name.lastIndexOf('.')
            val base = if (dot > 0) file.name.substring(0, dot) else file.name
            val ext = if (dot > 0) file.name.substring(dot + 1).lowercase() else ""

            val home = byBase[base]
            when {
                home == null -> keepOrphan.add(file.name)
                normalize(home.path).startsWith(poolPrefix) -> keepLive.add(file.name)
                extensionOf(home.path) != ext -> keepDifferent.add(file.name)
                home.size != file.size -> keepDifferent.add(file.name)
                else -> deletable.add(file.name)
            }
        }
        return Plan(deletable, keepLive, keepDifferent, keepOrphan)
    }

    private fun normalize(path: String): String = path.replace('\\', '/')

    private fun extensionOf(path: String): String {
        val name = normalize(path).substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(dot + 1).lowercase() else ""
    }
}
