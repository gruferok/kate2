# Named Storage Layout Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Store each cached track as one real, validated, human-named audio file inside Russian-named category folders (home + symlink / marked hard-link), drop the numbered `_audio/` pool and `.m3u8` pointers, make `isCached` honest, and auto-migrate existing installs.

**Architecture:** A pure-Kotlin `LibraryLayout` object encodes all naming / home / collision rules (unit-tested on the JVM). `ExternalStorageManager` gains FS primitives: named home paths, a `linkOrFallback` that tries symlink → marked hard-link → marked copy, and Russian folder constants. `StorageMigration` gets a new source-of-truth `rebuildCategoryTree()` plus a one-shot `migrateToNamedLayoutOnce()`. `DownloadManager` writes validated named files; `MusicViewModel` validates before play and fixes the metadata/audio desync.

**Tech Stack:** Kotlin, Android (minSdk 24, compileSdk 34, JVM target 21), Media3 1.2.1, Room 2.6.1, Hilt 2.51.1, OkHttp 4.12.0, JUnit 4.13.2 (JVM unit tests).

## Global Constraints

- Russian copy in user-facing strings; folder names in the visible tree are Russian (`Моя музыка` / `Лайки` / `Плейлисты`). Verbatim.
- No emojis in code/comments. EXCEPTION (user-requested functional marker): the `↗ ` prefix in hard-link/copy fallback FILE NAMES only — never in code comments or UI text.
- Room migrations are additive only; never drop tables; never `fallbackToDestructiveMigration` (CLAUDE.md inv. 6). Current schema version is v10 in `AppDatabase.kt`.
- `SimpleCache` is `NoOpCacheEvictor`; remove cached bytes only via `cache.removeResource(key)` / `cache.removeSpan(span)`, never `release()` / `deleteRecursively()` (inv. 7).
- `local:`-prefixed track ids short-circuit all VK API; they are already real on-disk files (inv. 3).
- All one-shot routines are guarded by a `KEY_*_DONE` SharedPreferences flag in the `storage_migration` prefs file (inv. 8).
- Never run a destructive HLS re-port over a live on-disk file (inv. 9 + `migrateHlsOnce` notes): only port when no usable on-disk file exists; write to a staging path and atomically rename into place.
- `Application.onCreate` runs before any Activity — all migration calls stay wrapped in `runCatching` (CLAUDE.md pitfalls).
- Compile-only check: `./gradlew :app:compileDebugKotlin`. Unit tests: `./gradlew :app:testDebugUnitTest`. Full APK: `./gradlew :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`.
- Device (Windows) adb path: `C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe`. Package: `com.vkontakte.music`.

---

### Task 1: Pure layout core (`LibraryLayout`) + JVM unit tests

The naming / home / collision rules are pure functions with no Android dependency. Extracting them into one object makes the subtle parts (collision suffixing, home priority) unit-testable and keeps `ExternalStorageManager` focused on FS I/O.

**Files:**
- Create: `app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt`
- Test: `app/src/test/java/com/katplus/app/data/storage/LibraryLayoutTest.kt`

**Interfaces:**
- Produces:
  - `enum class LibraryLayout.Category { LIBRARY, LIKED, PLAYLIST }`
  - `LibraryLayout.sanitize(s: String): String`
  - `LibraryLayout.baseName(artist: String, title: String): String`
  - `LibraryLayout.fileName(artist: String, title: String, ext: String): String`
  - `LibraryLayout.markedName(fileName: String): String`  // prefixes "↗ "
  - `LibraryLayout.homeCategory(inLibrary: Boolean, isLiked: Boolean, inAnyPlaylist: Boolean): Category?`
  - `data class LibraryLayout.Item(val id: String, val base: String, val ext: String)`
  - `LibraryLayout.resolveNames(items: List<Item>): Map<String, String>`  // id -> final "Name.ext", collisions disambiguated

- [ ] **Step 1: Write the failing test**

`app/src/test/java/com/katplus/app/data/storage/LibraryLayoutTest.kt`:

```kotlin
package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryLayoutTest {

    @Test fun sanitize_replaces_forbidden_chars_and_trims() {
        assertEquals("AC_DC - T.N.T", LibraryLayout.sanitize("AC/DC - T.N.T"))
        assertEquals("a_b_c", LibraryLayout.sanitize("a:b*c"))
        assertEquals("untitled", LibraryLayout.sanitize("   "))
    }

    @Test fun fileName_builds_artist_dash_title_dot_ext() {
        assertEquals("Земфира - Искала.mp3", LibraryLayout.fileName("Земфира", "Искала", "mp3"))
    }

    @Test fun markedName_prefixes_arrow() {
        assertEquals("↗ Земфира - Искала.mp3", LibraryLayout.markedName("Земфира - Искала.mp3"))
    }

    @Test fun homeCategory_priority_library_then_liked_then_playlist() {
        assertEquals(LibraryLayout.Category.LIBRARY,
            LibraryLayout.homeCategory(inLibrary = true, isLiked = true, inAnyPlaylist = true))
        assertEquals(LibraryLayout.Category.LIKED,
            LibraryLayout.homeCategory(inLibrary = false, isLiked = true, inAnyPlaylist = true))
        assertEquals(LibraryLayout.Category.PLAYLIST,
            LibraryLayout.homeCategory(inLibrary = false, isLiked = false, inAnyPlaylist = true))
        assertNull(
            LibraryLayout.homeCategory(inLibrary = false, isLiked = false, inAnyPlaylist = false))
    }

    @Test fun resolveNames_disambiguates_same_base_by_sorted_id() {
        val items = listOf(
            LibraryLayout.Item(id = "10_2", base = "A - B", ext = "mp3"),
            LibraryLayout.Item(id = "10_1", base = "A - B", ext = "mp3"),
            LibraryLayout.Item(id = "10_3", base = "C - D", ext = "m4a"),
        )
        val names = LibraryLayout.resolveNames(items)
        // Lowest id keeps the clean name; next gets " (2)".
        assertEquals("A - B.mp3", names["10_1"])
        assertEquals("A - B (2).mp3", names["10_2"])
        assertEquals("C - D.m4a", names["10_3"])
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.katplus.app.data.storage.LibraryLayoutTest"`
Expected: FAIL — `LibraryLayout` unresolved reference.

- [ ] **Step 3: Write minimal implementation**

`app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt`:

```kotlin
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
    fun sanitize(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
            .ifBlank { "untitled" }

    /** "Artist - Title", sanitized (no extension). */
    fun baseName(artist: String, title: String): String = sanitize("$artist - $title")

    /** "Artist - Title.ext", sanitized. */
    fun fileName(artist: String, title: String, ext: String): String =
        "${baseName(artist, title)}.$ext"

    /** Visible "this is a link, not the original" marker for fallback links. */
    fun markedName(fileName: String): String = "↗ $fileName"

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
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests "com.katplus.app.data.storage.LibraryLayoutTest"`
Expected: PASS (4 tests).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/LibraryLayout.kt app/src/test/java/com/katplus/app/data/storage/LibraryLayoutTest.kt
git commit -m "feat: pure LibraryLayout rules (naming, home, collisions) + unit tests"
```

---

### Task 2: `ExternalStorageManager` — Russian folders, named home paths, link-with-fallback

Replace the numbered-pool + `.m3u8` primitives with: Russian category dirs, a `.staging` work dir, a named home-file path helper, and `linkOrFallback` (symlink → marked hard-link → marked copy). Keep `audioPoolDir` for now — Task 6's migration still reads old `_audio/` files.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/storage/ExternalStorageManager.kt`

**Interfaces:**
- Consumes: `LibraryLayout` (Task 1).
- Produces:
  - `ExternalStorageManager.myMusicDir / likedDir / playlistsDir` (now Russian-named on disk)
  - `ExternalStorageManager.stagingDir: File`
  - `ExternalStorageManager.categoryDir(category: LibraryLayout.Category, playlistName: String?): File`
  - `ExternalStorageManager.linkOrFallback(realFile: File, linkDir: File, linkFileName: String): File?`
  - `ExternalStorageManager.sanitizeName(s: String)` delegates to `LibraryLayout.sanitize`

- [ ] **Step 1: Repoint folder constants to Russian names and add staging dir**

In `ExternalStorageManager.kt`, replace the dir vals (lines ~47-54) with:

```kotlin
    /** Mirror of the user's VK music library. Home for most real files. */
    val myMusicDir: File get() = File(rootDir, "Моя музыка")

    /** Mirror of liked-tracks set. */
    val likedDir: File get() = File(rootDir, "Лайки")

    /** Per-playlist subdirectories live here. */
    val playlistsDir: File get() = File(rootDir, "Плейлисты")

    /** User-supplied custom cover art, one `<id>-<ts>.jpg` per track. */
    val coversDir: File get() = File(rootDir, "_covers")

    /** Transient work area for downloads/remux before atomic rename into a home. */
    val stagingDir: File get() = File(rootDir, ".staging")
```

- [ ] **Step 2: Add staging to `ensureLayout` and add `categoryDir`**

In `ensureLayout()` (line ~110) add `stagingDir` to the `dirs` list:

```kotlin
            val dirs = listOf(rootDir, audioPoolDir, myMusicDir, likedDir, playlistsDir, coversDir, stagingDir)
```

Add this helper after `playlistDir(...)` (line ~134):

```kotlin
    /** The directory that hosts the real file (or a link) for a category. */
    fun categoryDir(category: LibraryLayout.Category, playlistName: String?): File =
        when (category) {
            LibraryLayout.Category.LIBRARY -> myMusicDir
            LibraryLayout.Category.LIKED -> likedDir
            LibraryLayout.Category.PLAYLIST -> playlistDir(playlistName ?: "Без названия")
        }
```

- [ ] **Step 3: Replace `createCategoryLink` with `linkOrFallback` (symlink → marked hard-link → marked copy)**

Replace the whole `createCategoryLink(...)` body (lines ~211-243) with:

```kotlin
    /**
     * Make [linkFileName] inside [linkDir] resolve to [realFile]'s bytes.
     * Tries a real symlink first (file explorers show it as a shortcut, which
     * is how the user tells links from originals). If the FS rejects symlinks
     * (FUSE on many /sdcard configs), falls back to a hard link, and finally
     * to a plain copy — both fallbacks get the "↗ " name marker so the user
     * can still tell them from the original in a name search.
     *
     * Returns the created File, or null if [realFile] is missing / all attempts
     * failed.
     */
    fun linkOrFallback(realFile: File, linkDir: File, linkFileName: String): File? {
        if (!realFile.exists()) {
            appLogger.w(TAG, "linkOrFallback: source missing: ${realFile.absolutePath}")
            return null
        }
        if (!linkDir.exists() && !linkDir.mkdirs()) {
            appLogger.w(TAG, "linkOrFallback: cannot create $linkDir")
            return null
        }
        val symlinkTarget = File(linkDir, linkFileName)
        val markedTarget = File(linkDir, LibraryLayout.markedName(linkFileName))
        // Clear any stale entry under either name so renames/markers update.
        runCatching { if (symlinkTarget.exists()) symlinkTarget.delete() }
        runCatching { if (markedTarget.exists()) markedTarget.delete() }
        // 1) symlink (preferred — visibly a shortcut)
        try {
            java.nio.file.Files.createSymbolicLink(symlinkTarget.toPath(), realFile.toPath())
            return symlinkTarget
        } catch (e: Exception) {
            appLogger.w(TAG, "linkOrFallback: symlink failed (${e.javaClass.simpleName}); trying hard link")
        }
        // 2) hard link, marked
        try {
            java.nio.file.Files.createLink(markedTarget.toPath(), realFile.toPath())
            return markedTarget
        } catch (e: Exception) {
            appLogger.w(TAG, "linkOrFallback: hard link failed (${e.javaClass.simpleName}); copying")
        }
        // 3) marked copy (last resort)
        return try {
            realFile.copyTo(markedTarget, overwrite = true)
            markedTarget
        } catch (e: Exception) {
            appLogger.e(TAG, "linkOrFallback: copy fallback failed", e)
            null
        }
    }
```

- [ ] **Step 4: Repoint `removeCategoryLink` to also clear the marked name, and delegate `sanitizeName`**

Replace `removeCategoryLink` (lines ~250-256) so it removes both the clean and marked variants:

```kotlin
    fun removeCategoryLink(categoryDir: File, displayBaseName: String) {
        if (!categoryDir.isDirectory) return
        val base = sanitizeName(displayBaseName)
        categoryDir.listFiles { f ->
            val n = f.nameWithoutExtension
            n == base || n == LibraryLayout.markedName(base)
        }?.forEach { f -> runCatching { f.delete() } }
    }
```

Replace `sanitizeName` (lines ~263-268) body with a delegate so there is one source of truth:

```kotlin
    fun sanitizeName(s: String): String = LibraryLayout.sanitize(s)
```

- [ ] **Step 5: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL. (Callers of the removed `createCategoryLink` in `DownloadManager`, `StorageMigration`, `LocalTrackImporter` are updated in Tasks 3/4/7 — if compiling now fails ONLY on those call sites, that is expected; do Step 6 to keep the tree compiling.)

- [ ] **Step 6: Temporary compatibility shim so the tree keeps compiling**

To keep each task independently compilable, add a thin deprecated shim that old callers use until their task rewrites them. Add after `linkOrFallback`:

```kotlin
    // TEMPORARY shim — removed once DownloadManager/StorageMigration/LocalTrackImporter
    // move to linkOrFallback (Tasks 3, 4, 7). Keeps intermediate commits buildable.
    @Deprecated("use linkOrFallback with a resolved file name")
    fun createCategoryLink(audioFile: File, categoryDir: File, displayName: String): File? =
        linkOrFallback(audioFile, categoryDir, "${sanitizeName(displayName)}.${audioFile.extension.ifBlank { "m4a" }}")
```

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 7: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/ExternalStorageManager.kt
git commit -m "feat: ESM Russian folders, staging dir, linkOrFallback (symlink->marked hardlink->copy)"
```

---

### Task 3: `rebuildCategoryTree()` — the new source of truth

Replace `rebuildCategoryLinks()` with a routine that, for every cached track: computes its home category, guarantees the real file sits at the named home path (atomic rename if it is elsewhere), then creates marked links in every other category it belongs to — with collision-safe names from `LibraryLayout.resolveNames`.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt`

**Interfaces:**
- Consumes: `LibraryLayout`, `ExternalStorageManager.categoryDir/linkOrFallback/stagingDir` (Tasks 1-2), DAOs already injected.
- Produces:
  - `suspend fun StorageMigration.rebuildCategoryTree()`
  - `private suspend fun ensureRealFileAtHome(track, homeDir, fileName): File?`
  - keeps `rebuildCategoryLinks()` as a thin alias calling `rebuildCategoryTree()` so existing call sites still compile.

- [ ] **Step 1: Add the home-placement helper**

Add to `StorageMigration` (near `linkFromEntity`, ~line 582):

```kotlin
    /**
     * Ensure the track's single real file sits at homeDir/fileName. The byte
     * source may currently be: the named home file already (no-op), the row's
     * localFilePath, the old numbered pool file, or a link/copy already in a
     * category folder. We pick the first existing real file and atomically
     * rename it into place. Returns the home File, or null if no real bytes
     * exist anywhere (caller should markUncached).
     */
    private suspend fun ensureRealFileAtHome(
        track: com.katplus.app.data.local.entity.TrackEntity,
        homeDir: File,
        fileName: String
    ): File? = withContext(Dispatchers.IO) {
        if (!homeDir.exists()) homeDir.mkdirs()
        val home = File(homeDir, fileName)
        if (home.exists() && home.length() > 0) return@withContext home

        // Candidate real-byte sources, most authoritative first.
        val candidates = buildList {
            track.localFilePath
                ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
                ?.let { add(File(it)) }
            // old numbered pool, any known extension
            val safeId = track.id.replace('/', '_').replace(':', '_').replace('\\', '_')
            listOf("m4a", "mp3", "ts", "m4b", "ogg", "flac", "wav")
                .forEach { add(File(esm.audioPoolDir, "$safeId.$it")) }
        }
        val source = candidates.firstOrNull { it.exists() && it.length() > 0 && !isSymlink(it) }
            ?: return@withContext null
        // renameTo within the same /sdcard volume is atomic and cheap.
        return@withContext if (source.renameTo(home)) {
            home
        } else {
            // cross-dir rename refused (rare) → copy then drop source
            runCatching { source.copyTo(home, overwrite = true) }
            if (home.exists() && home.length() > 0) { runCatching { source.delete() }; home } else null
        }
    }

    private fun isSymlink(f: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
```

- [ ] **Step 2: Add `rebuildCategoryTree()` and alias the old name to it**

Replace the entire `rebuildCategoryLinks()` function (lines ~454-513) with:

```kotlin
    /**
     * Source of truth for the visible library tree. For every cached track:
     * place the one real file at its home (Моя музыка > Лайки > первый
     * плейлист), then link it (marked) into every other category it is in.
     * Names are collision-resolved per folder. Safe to re-run any time.
     */
    suspend fun rebuildCategoryTree() = withContext(Dispatchers.IO) {
      categoryLinkMutex.withLock {
        if (!esm.hasPermission()) return@withLock
        esm.ensureLayout()

        val cached = trackDao.getCachedTracksSync()
            .filter { !it.id.startsWith("local:") || run {
                val lp = it.localFilePath; !lp.isNullOrBlank() && File(lp).exists()
            } }
        if (cached.isEmpty()) {
            // Still clear stale links if the library emptied.
            listOf(esm.myMusicDir, esm.likedDir, esm.playlistsDir).forEach { dir ->
                dir.listFiles()?.forEach { f -> if (isSymlink(f) || f.name.startsWith("↗ ")) runCatching { f.delete() } }
            }
            return@withLock
        }

        // Membership snapshots (one query each, not per-track).
        val libIds = runCatching { libraryTrackDao.getLibrarySync().map { it.id }.toHashSet() }.getOrDefault(hashSetOf())
        val playlists = runCatching { playlistDao.getAll() }.getOrDefault(emptyList())
        val playlistMembers: Map<String, List<String>> = playlists.associate { p ->
            p.id to runCatching { playlistTrackDao.getTracksForPlaylistSync(p.id).map { it.id } }.getOrDefault(emptyList())
        }
        val playlistNameById = playlists.associate { it.id to it.name }
        fun isLiked(id: String) = runCatching { likedTrackDao.isLiked(id) }.getOrDefault(false)

        // 1) Decide home + ensure the real file is there. Track home File per id.
        data class Placed(val track: com.katplus.app.data.local.entity.TrackEntity, val home: File, val homeCat: LibraryLayout.Category, val homePlaylistName: String?)
        val placed = ArrayList<Placed>()
        for (t in cached) {
            val inLib = libIds.contains(t.id)
            val liked = isLiked(t.id)
            val memberPlaylists = playlistMembers.filterValues { it.contains(t.id) }.keys
            val inAnyPlaylist = memberPlaylists.isNotEmpty()
            val homeCat = LibraryLayout.homeCategory(inLib, liked, inAnyPlaylist) ?: continue
            // For a playlist home pick a deterministic playlist (by name, then id).
            val homePlaylistName = if (homeCat == LibraryLayout.Category.PLAYLIST)
                memberPlaylists.map { playlistNameById[it] ?: "" to it }.minByOrNull { it.first + it.second }?.first
            else null
            val ext = inferExt(t)
            val base = LibraryLayout.baseName(t.artist, t.title)
            // Home file name is resolved against home-folder collisions below; for
            // now use base+ext, disambiguation handled in the per-folder pass.
            val homeDir = esm.categoryDir(homeCat, homePlaylistName)
            placed.add(Placed(t, File(homeDir, "$base.$ext"), homeCat, homePlaylistName))
        }

        // Resolve home-folder name collisions, then move bytes into final homes.
        val homeFinalName = resolvePerFolder(placed.map { Triple(it.home.parentFile!!, it.track, inferExt(it.track)) })
        val homeFileById = HashMap<String, File>()
        for (p in placed) {
            val finalName = homeFinalName[p.track.id] ?: "${LibraryLayout.baseName(p.track.artist, p.track.title)}.${inferExt(p.track)}"
            val home = ensureRealFileAtHome(p.track, p.home.parentFile!!, finalName)
            if (home == null) { trackDao.markUncached(p.track.id); continue }
            if (home.absolutePath != p.track.localFilePath) {
                trackDao.updateTrack(p.track.copy(localFilePath = home.absolutePath, isCached = true))
            }
            homeFileById[p.track.id] = home
        }

        // 2) Wipe stale link entries (symlinks + ↗ marked) everywhere, keep real files.
        (listOf(esm.myMusicDir, esm.likedDir) + (esm.playlistsDir.listFiles()?.filter { it.isDirectory } ?: emptyList())).forEach { dir ->
            dir.listFiles()?.forEach { f -> if (isSymlink(f) || f.name.startsWith("↗ ")) runCatching { f.delete() } }
        }

        // 3) Create marked links into every NON-home category, collision-resolved per folder.
        // Build per-folder link sets.
        data class LinkReq(val dir: File, val track: com.katplus.app.data.local.entity.TrackEntity, val real: File)
        val linkReqs = ArrayList<LinkReq>()
        for (p in placed) {
            val real = homeFileById[p.track.id] ?: continue
            val inLib = libIds.contains(p.track.id)
            val liked = isLiked(p.track.id)
            if (inLib && p.homeCat != LibraryLayout.Category.LIBRARY) linkReqs.add(LinkReq(esm.myMusicDir, p.track, real))
            if (liked && p.homeCat != LibraryLayout.Category.LIKED) linkReqs.add(LinkReq(esm.likedDir, p.track, real))
            for ((plId, ids) in playlistMembers) if (ids.contains(p.track.id)) {
                val pdir = esm.playlistDir(playlistNameById[plId] ?: continue)
                val isHome = p.homeCat == LibraryLayout.Category.PLAYLIST && pdir.absolutePath == real.parentFile?.absolutePath
                if (!isHome) linkReqs.add(LinkReq(pdir, p.track, real))
            }
        }
        val linkFinalName = resolvePerFolder(linkReqs.map { Triple(it.dir, it.track, it.real.extension.ifBlank { "m4a" }) })
        for (lr in linkReqs) {
            val name = linkFinalName[lr.track.id + "@" + lr.dir.absolutePath]
                ?: "${LibraryLayout.baseName(lr.track.artist, lr.track.title)}.${lr.real.extension.ifBlank { "m4a" }}"
            esm.linkOrFallback(lr.real, lr.dir, name)
        }
      }
    }

    /** Backwards-compatible alias — callers still reference rebuildCategoryLinks(). */
    suspend fun rebuildCategoryLinks() = rebuildCategoryTree()

    /** Pick a playable extension for a track from its current on-disk file/path. */
    private fun inferExt(t: com.katplus.app.data.local.entity.TrackEntity): String {
        t.localFilePath?.takeIf { it.isNotBlank() && !it.startsWith("http") }?.let {
            val e = File(it).extension; if (e.isNotBlank()) return e
        }
        return "m4a"
    }

    /**
     * Resolve collision-free names for a batch of (folder, track, ext). Returns
     * a map keyed by "id@folderAbsolutePath" (so the same track in two folders
     * gets independent resolution). Single-folder callers can also look up by id.
     */
    private fun resolvePerFolder(
        reqs: List<Triple<File, com.katplus.app.data.local.entity.TrackEntity, String>>
    ): Map<String, String> {
        val out = HashMap<String, String>()
        reqs.groupBy { it.first.absolutePath }.forEach { (dirPath, group) ->
            val items = group.map { (_, t, ext) -> LibraryLayout.Item(t.id, LibraryLayout.baseName(t.artist, t.title), ext) }
            val resolved = LibraryLayout.resolveNames(items)
            group.forEach { (_, t, _) ->
                out[t.id] = resolved[t.id] ?: out[t.id] ?: ""
                out[t.id + "@" + dirPath] = resolved[t.id] ?: ""
            }
        }
        return out
    }
```

- [ ] **Step 3: Repoint `linkSingleTrackEverywhere` to the new linker**

`linkSingleTrackEverywhere` (lines ~807-834) currently calls `esm.createCategoryLink(...)`. Replace each of its three `esm.createCategoryLink(source, <dir>, displayName)` calls with a `linkOrFallback` using a resolved name. Replace the body's three `runCatching` blocks with:

```kotlin
        categoryLinkMutex.withLock {
            val base = LibraryLayout.baseName(t.artist, t.title)
            val ext = source.extension.ifBlank { "m4a" }
            val name = "$base.$ext"
            runCatching {
                if (libraryTrackDao.getLibrarySync().any { it.id == t.id })
                    esm.linkOrFallback(source, esm.myMusicDir, name)
            }
            runCatching {
                if (likedTrackDao.isLiked(t.id)) esm.linkOrFallback(source, esm.likedDir, name)
            }
            runCatching {
                for (p in playlistDao.getAll()) {
                    if (playlistTrackDao.getTracksForPlaylistSync(p.id).any { it.id == t.id })
                        esm.linkOrFallback(source, esm.playlistDir(p.name), name)
                }
            }
        }
```

(This is a fast incremental path; full collision resolution is the periodic `rebuildCategoryTree`'s job.)

- [ ] **Step 4: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt
git commit -m "feat: rebuildCategoryTree as layout source of truth (home + marked links)"
```

---

### Task 4: Download path writes validated named files

Make `DownloadManager` write the real file straight to its home (via staging + atomic rename), validate it before `isCached=true`, and route HLS through a port-to-staging + remux that ends in a home `.m4a`. A track is cached only when a decodable file with duration > 0 exists.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt`
- Modify: `app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt` (expose a `portHlsToFile` that targets a caller-chosen path)

**Interfaces:**
- Consumes: `ExternalStorageManager.stagingDir/linkOrFallback`, `StorageMigration.rebuildCategoryTree`, `LibraryLayout`.
- Produces:
  - `fun StorageMigration.validatePlayable(file: File): Boolean`
  - `suspend fun StorageMigration.portHlsToFile(trackId, manifestUrl, dest: File): Boolean`
  - `suspend fun StorageMigration.placeDownloadedTrack(trackId: String, stagedFile: File)` (moves staged → home, validates, marks cached or uncached, links)

- [ ] **Step 1: Add validation + placement helpers to StorageMigration**

Add public helpers to `StorageMigration`:

```kotlin
    /** A file is playable if a metadata reader can open it and report duration > 0. */
    fun validatePlayable(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_BYTES) return false
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val dur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            dur > 0L
        } catch (e: Exception) {
            appLogger.w(TAG, "validatePlayable: ${file.name} unreadable: ${e.message}")
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * Move a freshly-staged real file into the track's home folder under its
     * named filename, validate it, set isCached accordingly, and link it into
     * the other categories. On invalid file: delete staged, markUncached, false.
     */
    suspend fun placeDownloadedTrack(trackId: String, stagedFile: File): Boolean = withContext(Dispatchers.IO) {
        val track = trackDao.getTrackById(trackId) ?: return@withContext false
        if (!validatePlayable(stagedFile)) {
            runCatching { stagedFile.delete() }
            trackDao.markUncached(trackId)
            return@withContext false
        }
        // Drive placement through the single source of truth so home + links are
        // consistent. First point the row at the staged file so rebuild can move it.
        trackDao.updateTrack(track.copy(localFilePath = stagedFile.absolutePath, isCached = true))
        rebuildCategoryTree()
        true
    }
```

- [ ] **Step 2: Add `portHlsToFile` (targeted, non-destructive) to StorageMigration**

Add a wrapper that ports HLS bytes to a caller-chosen destination (staging) instead of the fixed `_audio/<id>.ts`, reusing the existing segment/remux internals. Add:

```kotlin
    /**
     * Port a cached HLS track into a single decodable .m4a at [dest]. Writes to
     * a temp file beside dest and renames on success so a failure never leaves a
     * half-written dest (inv. 9 — no clobbering a live file). Returns true on
     * success. Reuses the existing portHlsTrack/remux internals which currently
     * target _audio/<id>; here we copy their output into dest then clean up.
     */
    suspend fun portHlsToFile(trackId: String, manifestUrl: String, dest: File): Boolean = withContext(Dispatchers.IO) {
        val cache = MusicCacheManager.getCache(context)
        val ported = portHlsTrack(trackId, manifestUrl, cache) ?: return@withContext false
        // portHlsTrack already produced a single file under _audio/. Move it to dest.
        return@withContext try {
            dest.parentFile?.mkdirs()
            if (ported.renameTo(dest)) true
            else { ported.copyTo(dest, overwrite = true); ported.delete(); dest.exists() }
        } catch (e: Exception) {
            appLogger.w(TAG, "portHlsToFile: $trackId move failed: ${e.message}")
            false
        }
    }
```

- [ ] **Step 3: Rewrite the external download branch in `DownloadManager.processOne`**

In `processOne` (lines ~602-672) replace the placement logic. Replace the block from `val useExternal = ...` through the `when { externalPath != null -> ... }` verification with a staging-based flow:

```kotlin
            val isHls = freshUrl.contains(".m3u8", ignoreCase = true)
            val useExternal = externalStorage.hasPermission() && externalStorage.ensureLayout()
            appLogger.i(TAG, "download in-progress: $trackId type=${if (isHls) "HLS" else "progressive"} external=$useExternal")

            if (!useExternal) {
                // No storage permission: keep the legacy SimpleCache path so
                // playback still works; honesty validation happens at play time.
                if (isHls) downloadHls(trackId, freshUrl) else downloadProgressive(trackId, freshUrl)
                val n = withContext(Dispatchers.IO) {
                    if (isHls) -1L else MusicCacheManager.getCache(context).getCachedSpans(trackId).sumOf { it.length }
                }
                if (!isHls && n < MIN_FILE_SIZE_BYTES) throw IOException("Download incomplete for $trackId: ${n}B")
                markTrackCached(trackId, localPath = freshUrl)
            } else {
                // External: produce ONE validated real file in .staging, then hand
                // to StorageMigration.placeDownloadedTrack (moves to home + links).
                val ext = if (isHls) "m4a" else if (freshUrl.contains(".m4a", true)) "m4a" else "mp3"
                val staged = File(externalStorage.stagingDir, "${trackId.replace('/', '_').replace(':', '_')}.$ext")
                runCatching { staged.parentFile?.mkdirs() }
                runCatching { if (staged.exists()) staged.delete() }
                val ok = if (isHls) {
                    downloadHls(trackId, freshUrl)               // pull segments into SimpleCache
                    storageMigration.portHlsToFile(trackId, freshUrl, staged)
                } else {
                    downloadProgressiveToStaging(trackId, freshUrl, staged)
                }
                if (!ok) throw IOException("Staging produced no file for $trackId")
                val placed = storageMigration.placeDownloadedTrack(trackId, staged)
                if (!placed) throw IOException("Track $trackId failed validation after download")
            }

            downloadQueueDao.update(
                queueEntry.copy(
                    status = DownloadStatus.COMPLETED,
                    lastAttemptAt = System.currentTimeMillis(),
                    nextAttemptAt = null,
                    errorMessage = null
                )
            )
            appLogger.i(TAG, "download completed: $trackId hls=$isHls")
```

Delete the now-dead `var externalPath`, the old `when { externalPath != null ... }` verification block, and the trailing `markTrackCached(trackId, localPath = finalLocalPath)` for the external path (it is handled inside the branch now).

- [ ] **Step 4: Replace `downloadProgressiveToExternal` with `downloadProgressiveToStaging`**

Rename/retarget the helper (lines ~751-801) to write to the provided staging file:

```kotlin
    private suspend fun downloadProgressiveToStaging(
        trackId: String,
        url: String,
        staged: File
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching { staged.parentFile?.mkdirs() }
        val tmp = File(staged.parentFile, "${staged.name}.part")
        runCatching { if (tmp.exists()) tmp.delete() }
        val request = Request.Builder().url(url).build()
        val call = okHttpClient.newCall(request)
        activeCalls.add(call)
        try {
            if (stopping) { call.cancel(); throw CancellationException("stopping") }
            ensureActive()
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $trackId")
                val body = resp.body ?: throw IOException("Empty body for $trackId")
                tmp.outputStream().use { out -> body.byteStream().use { it.copyTo(out) } }
            }
        } finally {
            activeCalls.remove(call)
        }
        if (tmp.length() < MIN_FILE_SIZE_BYTES) { runCatching { tmp.delete() }; return@withContext false }
        if (!tmp.renameTo(staged)) throw IOException("Atomic rename failed for $trackId staging")
        true
    }
```

Delete the now-unused `mirrorCategories(...)` (lines ~808-835) — placement + linking is the job of `placeDownloadedTrack` → `rebuildCategoryTree`.

- [ ] **Step 5: Simplify `markTrackCached`**

`markTrackCached` (lines ~867-899) is now only used by the no-permission legacy path. Strip the `migrateOneTrack` hand-off (placement is explicit now). Replace its body with:

```kotlin
    private suspend fun markTrackCached(trackId: String, localPath: String) {
        val trackEntity = trackDao.getTrackById(trackId) ?: run {
            appLogger.w(TAG, "markTrackCached: TrackEntity missing for $trackId"); return
        }
        trackDao.updateTrack(trackEntity.copy(isCached = true, localFilePath = localPath))
        appLogger.i(TAG, "isCached=true committed for $trackId (legacy cache path)")
    }
```

- [ ] **Step 6: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 7: Device smoke test — download produces one named valid file**

```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1
```
In the app, download one track. Then:
```powershell
& $adb logcat -d | Select-String "download completed|failed validation"
& $adb shell ls "/sdcard/EMO/Моя музыка/"
```
Expected: a `download completed` line, no `failed validation`, and a real `Artist - Title.mp3`/`.m4a` listed (NOT a numbered name). No fresh `FATAL` in `& $adb logcat -d -b crash`.

- [ ] **Step 8: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/cache/DownloadManager.kt app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt
git commit -m "feat: downloads write one validated named file to home; honest isCached"
```

---

### Task 5: Playback validates before play + fixes metadata/audio desync

Stop probing `_audio/<id>.<ext>` for any >0 file. Resolve the on-disk source from `localFilePath`, validate it, and only treat the track as cached when valid; otherwise fall through to a fresh stream URL and queue a re-download. Commit `_currentTrack` and the media item together so a slow/failed resolve can never leave old audio under new art/title.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt`

**Interfaces:**
- Consumes: `trackDao`, `repository.getStreamUrl`, `downloadManager.enqueueTrack` (verify the field name in the VM; it is injected), `StorageMigration.validatePlayable` is NOT used here (keep VM Android-light — use a cheap inline check).

- [ ] **Step 1: Replace `onDiskByConvention` probe + URI resolution in `playTrack`**

In `playTrack` replace the block defining `onDiskByConvention` and `playbackUri` (lines ~994-1034) with:

```kotlin
                // Resolve the on-disk file ONLY from the row's recorded path, and
                // require it to be a real, non-trivial file. The old "probe any
                // _audio/<id>.<ext> with size>0" rule played half-downloaded .ts
                // and broken remux files — the root of the "битый трек / играет
                // предыдущий" reports. No path or invalid file → treat as not
                // cached and resolve a fresh stream URL.
                val onDiskFile: java.io.File? = cachedFile
                    ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
                    ?.let { java.io.File(it.removePrefix("file://")) }
                    ?.takeIf { it.exists() && it.length() >= 16 * 1024L }

                val playbackUri = when {
                    onDiskFile != null -> "file://${onDiskFile.absolutePath}"
                    else -> {
                        if (!networkAvailability.isOnline()) {
                            _errorMessage.value = "Нет сети — этот трек не закэширован"
                            _isLoading.value = false
                            return@launch
                        }
                        // If the row CLAIMED cached but the file is gone/broken,
                        // fix the lie and queue a re-download in the background.
                        if (cachedEntity?.isCached == true) {
                            runCatching { trackDao.markUncached(trackId) }
                            launch { runCatching { downloadManager.enqueueTrack(track) } }
                        }
                        try {
                            repository.getStreamUrl(trackId)
                        } catch (e: Exception) {
                            logger.w("MusicViewModel", "playTrack: getStreamUrl failed, using stored URL", e)
                            cachedEntity?.streamUrl?.takeIf { it.isNotBlank() }
                                ?: track.streamUrl
                                ?: throw e
                        }
                    }
                }
```

If `downloadManager` is not already an injected field of `MusicViewModel`, add it to the constructor (Hilt-injected) — check the existing constructor parameter list first; if a download manager is injected under another name, use that name instead.

- [ ] **Step 2: Commit `_currentTrack` together with `setMediaItem`**

In `playTrack`, the early `_currentTrack.value = track` at line ~975 causes the desync. Remove that early assignment (the `_isLoading=true` line already gives UI feedback), and keep ONLY the assignment right before playback at line ~1061 (`_currentTrack.value = updatedTrack`), which already sits immediately before `mediaController.setMediaItem(...)`. Delete line ~975:

```kotlin
            _isLoading.value = true
            // (removed early `_currentTrack.value = track` — caused new art/title
            //  to show over still-playing previous audio if resolve was slow/failed)
            try {
```

Ensure the failure path stops stale audio: in the `catch (e: Exception)` of `playTrack` (line ~1075), add a stop before showing the error:

```kotlin
            } catch (e: Exception) {
                runCatching { mediaController?.stop() }
                _errorMessage.value = "Ошибка воспроизведения: ${e.localizedMessage}"
            } finally {
```

- [ ] **Step 3: Apply the same validation to `prepareTrackPaused`**

In `prepareTrackPaused` (lines ~1693-1703) tighten the cached branch to require a real existing file, mirroring Step 1:

```kotlin
        val onDiskFile = cachedFile
            ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
            ?.let { File(it.removePrefix("file://")) }
            ?.takeIf { it.exists() && it.length() >= 16 * 1024L }
        val playbackUri = when {
            onDiskFile != null -> "file://${onDiskFile.absolutePath}"
            storedStreamUrl != null -> storedStreamUrl
            else -> return // No usable source — bail; user can re-tap to refetch.
        }
```

- [ ] **Step 4: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Device smoke test — switching is clean, no stale audio**

```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1
```
Play a cached track, then rapidly switch to several others (including any previously "битый"). Confirm audio always matches the shown title/cover; a broken-but-cached track now re-resolves and re-downloads instead of playing the previous track. Check:
```powershell
& $adb logcat -d | Select-String "playTrack|markUncached|enqueueTrack"
& $adb logcat -d -b crash | Select-String "FATAL"
```
Expected: no FATAL; broken tracks log a markUncached + enqueue.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt
git commit -m "fix: validate on-disk file before play; remove stale-audio/new-metadata desync"
```

---

### Task 6: One-shot auto-migration + auto-verify, wired into App startup

Add `migrateToNamedLayoutOnce()` that converts an existing `_audio/`-pool install into the named layout, re-validates every "cached" track (re-queueing broken/HLS-in-cache ones), and — only after verifying the new tree — deletes the old pool and `.m3u8` stragglers. Wire it into the `App.onCreate` chain and the `onStart` retry.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt`
- Modify: `app/src/main/java/com/katplus/app/App.kt`

**Interfaces:**
- Consumes: `rebuildCategoryTree`, `validatePlayable`, `portHlsToFile`, DAOs, `downloadQueueDao`? (re-download is via marking uncached + existing enqueue paths; simplest is `markUncached` then let the user/recache flow re-queue — but to be proactive, enqueue here).
- Produces: `suspend fun StorageMigration.migrateToNamedLayoutOnce(): String`

- [ ] **Step 1: Add the migration constant**

In the `StorageMigration` companion (line ~57) add:

```kotlin
        const val KEY_NAMED_LAYOUT_DONE = "named_layout_v1_done"
```

- [ ] **Step 2: Implement `migrateToNamedLayoutOnce()`**

Add to `StorageMigration`:

```kotlin
    /**
     * One-shot: convert the old numbered _audio/ pool + .m3u8 pointer tree into
     * the named home/link layout. Re-validates every cached track; broken or
     * HLS-only-in-cache rows are reset to uncached and (if a stream url exists)
     * left for the normal recache flow. Old _audio/ and .m3u8 files are removed
     * only AFTER the new tree is verified. Guarded by KEY_NAMED_LAYOUT_DONE.
     */
    suspend fun migrateToNamedLayoutOnce(): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NAMED_LAYOUT_DONE, false)) return@withContext "already done"
        if (!esm.hasPermission() || !esm.ensureLayout()) return@withContext "skipped — no permission"
        appLogger.i(TAG, "migrateToNamedLayoutOnce: starting")

        // 1) Validate every cached track's bytes; demote the broken ones so the
        //    rebuild does not try to home a corrupt file.
        var demoted = 0
        for (t in trackDao.getCachedTracksSync()) {
            if (t.id.startsWith("local:")) continue
            val lp = t.localFilePath
            val onDisk = if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://"))
                File(lp).takeIf { it.exists() } else null
            // Fall back to the numbered pool file if the row points at http.
            val poolFile = onDisk ?: run {
                val safeId = t.id.replace('/', '_').replace(':', '_')
                listOf("m4a", "mp3", "ts", "m4b", "ogg", "flac", "wav")
                    .map { File(esm.audioPoolDir, "$safeId.$it") }.firstOrNull { it.exists() }
            }
            if (poolFile == null || !validatePlayable(poolFile)) {
                trackDao.markUncached(t.id)
                demoted++
            } else if (onDisk == null) {
                // Point the row at the pool file so rebuild can home it.
                trackDao.updateTrack(t.copy(localFilePath = poolFile.absolutePath, isCached = true))
            }
        }

        // 2) Build the new named tree from the surviving cached rows.
        rebuildCategoryTree()

        // 3) Verify: every still-cached track must now have a real home file.
        var ok = 0; var bad = 0
        for (t in trackDao.getCachedTracksSync()) {
            if (t.id.startsWith("local:")) { ok++; continue }
            val lp = t.localFilePath
            val good = !lp.isNullOrBlank() && !lp.startsWith("http") && File(lp).let { it.exists() && it.length() > 0 }
            if (good) ok++ else { trackDao.markUncached(t.id); bad++ }
        }

        // 4) Only now remove old artifacts: numbered pool files and any .m3u8.
        runCatching {
            esm.audioPoolDir.listFiles()?.forEach { f -> runCatching { f.delete() } }
            // .m3u8 stragglers may still sit in category dirs from the old fallback.
            (listOf(esm.myMusicDir, esm.likedDir) + (esm.playlistsDir.listFiles()?.toList() ?: emptyList())).forEach { dir ->
                if (dir.isDirectory) dir.listFiles { f -> f.extension.equals("m3u8", true) }?.forEach { runCatching { it.delete() } }
            }
        }

        prefs.edit().putBoolean(KEY_NAMED_LAYOUT_DONE, true).apply()
        val msg = "homed=$ok demoted=$demoted unverified=$bad"
        appLogger.i(TAG, "migrateToNamedLayoutOnce: done — $msg")
        msg
    }
```

- [ ] **Step 3: Wire into `App.onCreate` migration chain**

In `App.kt` `onCreate`, inside the `appScope.launch { ... }` block (after `reconcileCacheWithDisk` at line ~219, before the `try { if (externalStorage.ensureLayout()) ... }`), add:

```kotlin
            runCatching { storageMigration.migrateToNamedLayoutOnce() }
                .onFailure { logger.w("App", "migrateToNamedLayoutOnce failed", it) }
                .onSuccess { logger.i("App", "named layout: $it") }
```

And in `tryStorageMigration()` (line ~259, after the `migrateHlsOnce` retry) add the same call so a late permission grant still migrates:

```kotlin
                    runCatching { storageMigration.migrateToNamedLayoutOnce() }
                        .onFailure { logger.w("App", "migrateToNamedLayoutOnce failed", it) }
```

- [ ] **Step 4: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Device smoke test — migration converts an old install**

Use a device/emulator that already has `/sdcard/EMO/_audio/` numbered files (or stage some by installing the pre-change build, caching 2-3 tracks, then installing this build).
```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1
Start-Sleep -Seconds 8
& $adb logcat -d | Select-String "migrateToNamedLayoutOnce"
& $adb shell ls "/sdcard/EMO/"
& $adb shell ls "/sdcard/EMO/Моя музыка/"
& $adb shell ls "/sdcard/EMO/_audio/"
```
Expected: a `named layout: homed=N ...` line; `Моя музыка/` holds real `Artist - Title.*` files; `_audio/` is empty/absent; no `.m3u8` files remain; no FATAL in `-b crash`. Play a migrated track — audio matches metadata.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/StorageMigration.kt app/src/main/java/com/katplus/app/App.kt
git commit -m "feat: one-shot auto-migration to named layout + verify + old-pool cleanup"
```

---

### Task 7: `LocalTrackImporter` writes named home files

Imported `local:` files currently land in `_audio/<id>` + an `esm.createCategoryLink` to My Music. Move them to the named home scheme so imports match VK tracks and survive the pool removal.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/storage/LocalTrackImporter.kt`

**Interfaces:**
- Consumes: `ExternalStorageManager.myMusicDir/playlistsDir/stagingDir/linkOrFallback`, `StorageMigration.rebuildCategoryTree` OR a direct home write, `LibraryLayout`.

- [ ] **Step 1: Write the imported bytes to a named home file**

In `importOne` (lines ~103-124) replace the `destFile` computation and copy target so bytes go to `Моя музыка/<base>.<ext>` instead of `_audio/<id>`:

```kotlin
        val uuid = UUID.randomUUID().toString()
        val trackId = "local:$uuid"
        // Provisional base from the SAF name; refined after metadata read below.
        // We write to staging first, then rename into the named home once we
        // know the real title/artist (metadata can override the filename).
        val stagingFile = File(esm.stagingDir, "${trackId.replace(':', '_')}.$extFromName")
        runCatching { stagingFile.parentFile?.mkdirs() }
```

Change the copy target (line ~114) from `destFile.outputStream()` to `stagingFile.outputStream()`, and the zero-length guard (lines ~121-124) and metadata `setDataSource` (line ~133) and cover write to reference `stagingFile`.

- [ ] **Step 2: Rename staging → named home after metadata is known**

After `finalTitle`/`finalArtist` are computed (line ~152), before building the entity, place the file:

```kotlin
        val homeName = LibraryLayout.fileName(finalArtist, finalTitle, extFromName)
        val destFile = File(esm.myMusicDir, homeName)
        runCatching { esm.myMusicDir.mkdirs() }
        if (!stagingFile.renameTo(destFile)) {
            runCatching { stagingFile.copyTo(destFile, overwrite = true) }
            runCatching { stagingFile.delete() }
        }
        val streamUrl = "file://${destFile.absolutePath}"
```

Update the `TrackEntity` `localFilePath = destFile.absolutePath` (already references `destFile`, now the home file).

- [ ] **Step 3: Replace the My Music + playlist link calls**

Replace `esm.createCategoryLink(destFile, esm.myMusicDir, ...)` (line ~176) — the real file is ALREADY in My Music, so no self-link. Remove that call. For the optional target playlist (line ~193) replace with a link:

```kotlin
            if (targetPlaylistName != null) {
                esm.linkOrFallback(destFile, esm.playlistDir(targetPlaylistName),
                    LibraryLayout.fileName(finalArtist, finalTitle, extFromName))
            }
```

- [ ] **Step 4: Verify it compiles**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Device smoke test — import lands as a named file**

Import a local audio file via the app's import picker. Then:
```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb shell ls "/sdcard/EMO/Моя музыка/"
& $adb logcat -d | Select-String "importOne"
```
Expected: the imported file appears under its real `Artist - Title.ext` name; it plays; no FATAL.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/LocalTrackImporter.kt
git commit -m "feat: local imports write named home files (no numbered pool)"
```

---

### Task 8: Remove the deprecated shim + full build + regression smoke

Now that every caller uses `linkOrFallback` / the named layout, delete the temporary `createCategoryLink` shim and do a full assemble + end-to-end smoke.

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/storage/ExternalStorageManager.kt`

- [ ] **Step 1: Delete the deprecated shim**

Remove the `@Deprecated("use linkOrFallback ...") fun createCategoryLink(...)` added in Task 2 Step 6.

- [ ] **Step 2: Verify nothing still references it**

Run: `./gradlew :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL. If a reference remains, repoint it to `linkOrFallback` with a resolved name.

- [ ] **Step 3: Full unit tests + assemble**

Run:
```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```
Expected: all unit tests PASS; APK at `app/build/outputs/apk/debug/app-debug.apk`.

- [ ] **Step 4: End-to-end device smoke**

```powershell
$adb = "C:\Users\Miia\AppData\Local\Android\Sdk\platform-tools\adb.exe"
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.vkontakte.music
& $adb shell monkey -p com.vkontakte.music -c android.intent.category.LAUNCHER 1
```
Verify, in one session: (a) download a progressive track and an HLS track → both appear as named files in `Моя музыка`; (b) like one → a link (symlink or `↗ ...`) appears in `Лайки`; (c) add one to a playlist → link appears in `Плейлисты/<name>`; (d) switch rapidly across tracks → audio always matches title/cover; (e) toggle airplane mode and play a cached track → plays offline. Finally:
```powershell
& $adb shell ls -R "/sdcard/EMO/" | Select-String "_audio|\.m3u8"
& $adb logcat -d -b crash | Select-String "FATAL"
```
Expected: no `_audio` files, no `.m3u8`, no FATAL.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/storage/ExternalStorageManager.kt
git commit -m "chore: drop createCategoryLink shim; named layout fully in place"
```

---

## Self-Review

**Spec coverage:**
- One copy + links → Tasks 2 (`linkOrFallback`), 3 (`rebuildCategoryTree` homes once, links elsewhere). ✓
- Symlink → marked hard-link → copy fallback → Task 2 Step 3. ✓
- Real named files in Russian category folders → Tasks 2 (dirs), 3 (placement), 7 (imports). ✓
- Home priority Моя музыка > Лайки > плейлист → Task 1 `homeCategory` + Task 3 use. ✓
- Collision suffix " (2)" → Task 1 `resolveNames` + Task 3 `resolvePerFolder`. ✓
- Honest `isCached` (one valid file) → Task 4 (`validatePlayable`, placement), Task 5 (play-time validation), Task 6 (migration re-validate). ✓
- HLS → single .m4a or not-cached → Task 4 (`portHlsToFile` to staging → validate). ✓
- Auto-migration, delete old after verify → Task 6. ✓
- Auto-verify existing cached → Task 6 Step 2/3. ✓
- Playback "битый/предыдущий" + desync fixes → Task 5. ✓
- No `_audio`/`.m3u8` in visible tree → Tasks 4, 6 (cleanup), 8 (verify). ✓

**Placeholder scan:** No TBD/TODO; every code step shows real code. The "investigate non-switching via logs" item from the spec is addressed structurally (Task 5) with a device smoke test that exercises rapid switching; if a residual non-switch is observed there, apply superpowers:systematic-debugging at that point.

**Type consistency:** `LibraryLayout.Category`, `homeCategory`, `resolveNames`, `Item` used identically across Tasks 1/3. `linkOrFallback(realFile, linkDir, linkFileName)` signature consistent across Tasks 2/3/7. `validatePlayable`/`placeDownloadedTrack`/`portHlsToFile` defined in Task 4, consumed in Tasks 4/6. `rebuildCategoryTree` defined Task 3, consumed Tasks 4/6.

**Open risk to watch during execution:** Task 4 reuses `portHlsTrack`, which writes to `_audio/<id>.ts` then we move it to staging — confirm `_audio` still exists at that point (it does until Task 6 cleanup, and Task 6 runs at startup not during a live download). Keep `audioPoolDir` defined through Task 8.
