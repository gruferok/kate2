package com.katplus.app.data.storage

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manages the user-visible `/sdcard/EMO/` folder tree that holds the
 * music cache outside of app-private storage. Structure:
 *
 *   /sdcard/EMO/
 *   ├── _audio/                 — actual byte storage (one file per track)
 *   ├── My Music/               — symlinks (or .m3u8 fallback) by display name
 *   ├── Liked/
 *   └── Playlists/<name>/
 *
 * The single source of truth for any track's bytes is `_audio/`. The other
 * directories hold pointers — either real symlinks (Files.createSymbolicLink)
 * when the filesystem accepts them, or .m3u8 playlist files (one line pointing
 * at the audio pool file) as a fallback on FUSE configs that reject symlinks.
 *
 * Requires MANAGE_EXTERNAL_STORAGE (API 30+) or legacy WRITE_EXTERNAL_STORAGE
 * (API 24–29). Callers should always check [hasPermission] before any write.
 */
@Singleton
class ExternalStorageManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appLogger: AppLogger
) {

    /** Root of the user-visible cache tree. */
    val rootDir: File get() = File(Environment.getExternalStorageDirectory(), "EMO")

    /** K-12: tiny private prefs, only the "runtime dialog was shown" flag. */
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /** The single place actual audio bytes live. */
    val audioPoolDir: File get() = File(rootDir, "_audio")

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

    /**
     * K-12 — the two grants the app can be handed, observed separately.
     *
     * `Environment.isExternalStorageManager()` is API 30+ and throws
     * `NoSuchMethodError` below it, so each side is only queried on the API
     * levels where it exists.
     */
    private fun allFilesGranted(): Boolean =
        StorageAccess.usesAllFilesAccess(Build.VERSION.SDK_INT) && Environment.isExternalStorageManager()

    private fun legacyGranted(): Boolean =
        !StorageAccess.usesAllFilesAccess(Build.VERSION.SDK_INT) &&
            context.checkSelfPermission(StorageAccess.LEGACY_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * True if the app currently has the permission needed to write under
     * `/sdcard/EMO/`.
     *
     * **K-12 fix.** Up to V16 this answered `true` on every API < 30 with the
     * comment "Legacy permission, granted at install time" — wrong since API 23:
     * `WRITE_EXTERNAL_STORAGE` is a *dangerous* runtime permission, so on an
     * Android 7–10 device that never showed the dialog every `mkdirs()` under
     * `/sdcard/EMO` failed while this method claimed storage was ready. The
     * whole external tree silently degraded to the invisible internal cache.
     * Now it reports the actual grant; the UI asks for it (see [accessAction]).
     */
    fun hasPermission(): Boolean = StorageAccess.decide(
        sdkInt = Build.VERSION.SDK_INT,
        legacyGranted = legacyGranted(),
        allFilesGranted = allFilesGranted(),
        runtimeAsked = wasRuntimeRequested(),
        showRationale = false
    ) == StorageAccess.Action.GRANTED

    /**
     * What the UI should do to obtain the grant on *this* device: ask the
     * runtime dialog (API 24–29, first attempts) or open the matching settings
     * screen (API 30+, or a "don't ask again" denial).
     *
     * @param showRationale pass `ActivityCompat.shouldShowRequestPermissionRationale`
     *   from the Activity — only meaningful on API 24–29.
     */
    fun accessAction(showRationale: Boolean): StorageAccess.Action = StorageAccess.decide(
        sdkInt = Build.VERSION.SDK_INT,
        legacyGranted = legacyGranted(),
        allFilesGranted = allFilesGranted(),
        runtimeAsked = wasRuntimeRequested(),
        showRationale = showRationale
    )

    /** True when the OS can show a runtime dialog for storage (API 24–29). */
    fun canRequestAtRuntime(): Boolean = StorageAccess.canAskAtRuntime(Build.VERSION.SDK_INT)

    /**
     * Remember that the runtime dialog was shown at least once. Persisted
     * because the *only* way to tell "never asked" from "checked don't ask
     * again" is our own memory — `shouldShowRequestPermissionRationale` returns
     * false in both cases once the request has been consumed by a denial.
     */
    fun markRuntimeRequested() {
        prefs.edit().putBoolean(KEY_RUNTIME_REQUESTED, true).apply()
    }

    private fun wasRuntimeRequested(): Boolean = prefs.getBoolean(KEY_RUNTIME_REQUESTED, false)

    /**
     * Intent that opens the system settings screen where the user can grant
     * "All files access" for our app. Call from an Activity context via
     * `startActivity(...)`. Falls back to the generic All-Files screen if the
     * package-specific one is unavailable.
     */
    fun requestPermissionIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            } catch (_: Exception) {
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            }
        } else {
            // Pre-R: open app details so the user can flip storage permission.
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Idempotently create the full EMO/ directory tree. Returns true on success;
     * returns false if either the permission is missing or one of the mkdir
     * calls failed (typically a permissions issue surfacing at write time).
     */
    fun ensureLayout(): Boolean {
        if (!hasPermission()) {
            appLogger.w(TAG, "ensureLayout: skipped, MANAGE_EXTERNAL_STORAGE not granted")
            return false
        }
        return try {
            val dirs = listOf(rootDir, audioPoolDir, myMusicDir, likedDir, playlistsDir, coversDir, stagingDir)
            val ok = dirs.all { it.exists() || it.mkdirs() }
            if (ok) {
                appLogger.i(TAG, "ensureLayout: ${rootDir.absolutePath} ready")
            } else {
                appLogger.w(TAG, "ensureLayout: failed to create one or more directories under ${rootDir.absolutePath}")
            }
            ok
        } catch (e: Exception) {
            appLogger.e(TAG, "ensureLayout: exception", e)
            false
        }
    }

    /**
     * Canonical audio-pool path for a given track. `:` and `/` in VK ids
     * (e.g. `local:<uuid>`) get sanitised so the on-disk name is filesystem-safe.
     */
    fun audioFile(trackId: String, ext: String): File {
        val safeId = trackId.replace('/', '_').replace(':', '_').replace('\\', '_')
        return File(audioPoolDir, "$safeId.$ext")
    }

    /** Subdir for a specific playlist; name is sanitised to a safe filename. */
    fun playlistDir(playlistName: String): File = File(playlistsDir, sanitizeName(playlistName))

    /** The directory that hosts the real file (or a link) for a category. */
    fun categoryDir(category: LibraryLayout.Category, playlistName: String?): File =
        when (category) {
            LibraryLayout.Category.LIBRARY -> myMusicDir
            LibraryLayout.Category.LIKED -> likedDir
            LibraryLayout.Category.PLAYLIST -> playlistDir(playlistName ?: "Без названия")
        }

    private fun coverSafeId(trackId: String): String =
        trackId.replace('/', '_').replace(':', '_').replace('\\', '_')

    /**
     * All custom-cover files for a track. Filenames are versioned
     * (`<id>-<epochMs>.jpg`) so each new pick produces a NEW path — that way
     * the path stored in Room changes and Coil's path-based cache key
     * invalidates automatically instead of serving the stale old image. The
     * `-` separator before the timestamp disambiguates ids that are prefixes
     * of each other (e.g. `-200_456` vs `-200_4561`).
     */
    private fun customCoverFiles(trackId: String): List<File> {
        if (!coversDir.exists()) return emptyList()
        val prefix = "${coverSafeId(trackId)}-"
        return coversDir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".jpg")
        }?.toList() ?: emptyList()
    }

    /**
     * Copies the picked image (a SAF content:// Uri) into [coversDir] under a
     * fresh versioned filename. Does NOT delete previous versions — the caller
     * must call [pruneOldCoversExcept] only AFTER it has durably recorded the
     * new path (so a failed DB write can't leave a Room row pointing at a
     * just-deleted old file). Suspends on [Dispatchers.IO] — the copy can be a
     * multi-MB gallery image. Returns the absolute path, or null on failure.
     */
    suspend fun saveCustomCover(trackId: String, source: Uri): String? =
        withContext(Dispatchers.IO) {
            if (!hasPermission()) {
                appLogger.w(TAG, "saveCustomCover: skipped, storage permission missing")
                return@withContext null
            }
            try {
                if (!coversDir.exists()) coversDir.mkdirs()
                val dest = File(coversDir, "${coverSafeId(trackId)}-${System.currentTimeMillis()}.jpg")
                val copied = context.contentResolver.openInputStream(source)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                    true
                } ?: false
                if (copied && dest.length() > 0) dest.absolutePath else null
            } catch (e: Exception) {
                appLogger.e(TAG, "saveCustomCover failed for $trackId", e)
                null
            }
        }

    /**
     * Deletes every cover file for the track except [keepPath]. Call this only
     * after the new path is committed to Room so a mid-replace failure can't
     * orphan the row. Safe to pass the new path's own value as keepPath.
     */
    fun pruneOldCoversExcept(trackId: String, keepPath: String?) {
        val keepName = keepPath?.let { File(it).name }
        customCoverFiles(trackId).forEach { f ->
            if (f.name != keepName) runCatching { f.delete() }
        }
    }

    /** Removes all of a track's custom cover files. Returns true if anything was deleted. */
    fun deleteCustomCover(trackId: String): Boolean {
        var any = false
        customCoverFiles(trackId).forEach { f -> runCatching { if (f.delete()) any = true } }
        return any
    }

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
        // Linking a file onto itself (dir == its own home) is a no-op — never
        // delete-and-relink, that would destroy the real file.
        if (symlinkTarget.absolutePath == realFile.absolutePath) return realFile
        // DATA-LOSS GUARD: a REAL (non-symlink) file already at the clean name is
        // another track's HOME file that merely shares this artist+title. We must
        // NEVER delete it. Skip the clean-name symlink entirely and only place a
        // marked link/copy; rebuildCategoryTree later assigns a collision suffix.
        val cleanIsForeignRealFile = symlinkTarget.exists() &&
            !isSymlink(symlinkTarget) &&
            symlinkTarget.absolutePath != realFile.absolutePath
        if (!cleanIsForeignRealFile) {
            runCatching { if (symlinkTarget.exists()) symlinkTarget.delete() }
        }
        runCatching { if (markedTarget.exists()) markedTarget.delete() }
        // 1) symlink (preferred — visibly a shortcut). Skipped when the clean
        //    name is occupied by another track's real file (see guard above).
        if (!cleanIsForeignRealFile) {
            try {
                java.nio.file.Files.createSymbolicLink(symlinkTarget.toPath(), realFile.toPath())
                return symlinkTarget
            } catch (e: Exception) {
                appLogger.w(TAG, "linkOrFallback: symlink failed (${e.javaClass.simpleName}); trying hard link")
            }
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

    /**
     * Removes a category link by display name. Clears both the clean symlink/
     * copy name and the "↗ " marked variant. Safe to call when nothing exists.
     */
    fun removeCategoryLink(categoryDir: File, displayBaseName: String) {
        if (!categoryDir.isDirectory) return
        val base = sanitizeName(displayBaseName)
        categoryDir.listFiles { f ->
            val n = f.nameWithoutExtension
            val nameMatches = n == base || n == LibraryLayout.markedName(base)
            // Only ever delete an actual LINK (symlink or "↗ "-marked copy). A
            // plain real file at the clean name is a HOME file — possibly of a
            // DIFFERENT track that happens to share this artist+title — and must
            // never be deleted by an un-link. Losing it would orphan its bytes.
            nameMatches && (isSymlink(f) || f.name.startsWith("↗ "))
        }?.forEach { f -> runCatching { f.delete() } }
    }

    /**
     * Strip characters that are forbidden (or just troublesome) in FAT/exFAT/
     * ext4 filenames on Android. Single source of truth lives in [LibraryLayout].
     */
    fun sanitizeName(s: String): String = LibraryLayout.sanitize(s)

    private fun isSymlink(f: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)

    private companion object {
        const val TAG = "ExternalStorageManager"

        /** K-12 bookkeeping; deliberately separate from the app's main prefs. */
        const val PREFS_NAME = "storage_access"
        const val KEY_RUNTIME_REQUESTED = "legacy_storage_runtime_requested"
    }
}
