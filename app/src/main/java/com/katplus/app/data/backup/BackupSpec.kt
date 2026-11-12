package com.katplus.app.data.backup

/**
 * K-24 / docs/v2/01-architecture.md §9: the v1 → v2 transfer package and the
 * post-reinstall restore file live at `/sdcard/EMO/.emo/export/v1-export.json`.
 *
 * Two hard security rules (the Android-Keystore trap):
 *  1. The export file must NEVER be encrypted with an Android Keystore key —
 *     such a key dies with the app's UID/signature and is unreadable from the
 *     v2 applicationId, so the backup would be a brick exactly when needed.
 *  2. Secrets (VK tokens in `user_session`, `vk_auth_cache`, LAN-sync keys in
 *     `lan_sync`) are NEVER written to the file. Only media-library tables and
 *     non-secret preferences cross over; the user logs into VK once after a
 *     reinstall and keeps 100% of their library. If secret portability is
 *     ever added it must be a password-based block (PBKDF2-HMAC-SHA256 200k +
 *     AES-256-GCM) — opt-in, never the default, never Keystore.
 *
 * Pure Kotlin + Gson so serialization is unit-testable (including the
 * no-token-leak guarantee below).
 */
object BackupSpec {
    const val EXPORT_FORMAT_VERSION = 1
    const val DB_SCHEMA_VERSION = 14
    const val ROOM_IDENTITY_HASH = "53c3532fd3c9659691ee054b77c846cc"
    const val FILE_NAME = "v1-export.json"
    const val PART_SUFFIX = ".part"

    /**
     * Room tables that carry user data. Transient `download_queue` and
     * `pending_upload` are deliberately excluded: a restored DOWNLOADING row
     * would hang forever and the queue is rebuildable from the UI.
     */
    val EXPORTED_TABLES = listOf(
        "tracks",
        "library_tracks",
        "liked_tracks",
        "playlists",
        "playlist_tracks",
        "sync_playlists",
        "eq_profiles",
        "track_eq_overrides",
        "search_history",
        "pending_playlist_ops"
    )

    /**
     * Preference files whose (filtered) contents may cross into the export.
     * `user_session`, `vk_auth_cache`, `vk_device_id` and `lan_sync` are NOT
     * here — they hold tokens/keys and must never leave the private storage.
     */
    val NON_SECRET_PREF_FILES = listOf(
        "app_settings",
        "playback_state",
        "storage_migration",
        "eq_prefs"
    )

    /**
     * Last line of defence inside the allowed files: any key that LOOKS like
     * a credential is dropped even if its file is on the whitelist.
     * `storage_migration`'s `*_done` flags don't match these words.
     */
    private val SECRET_NAME = Regex(
        ".*(token|secret|password|passwd|credential|auth|private_?key).*",
        RegexOption.IGNORE_CASE
    )

    fun isSecretKeyName(key: String): Boolean = SECRET_NAME.matches(key)
}

/**
 * One dumped table: the rows as column → value maps (values are Long, Double,
 * String, null, or a `{"$b64": ...}` marker object for BLOBs).
 */
data class TableDump(val name: String, val rows: List<Map<String, Any?>>)

/** The full package written to /sdcard/EMO/.emo/export/v1-export.json. */
data class ExportPackage(
    val exportFormatVersion: Int,
    val dbSchemaVersion: Int,
    val roomIdentityHash: String,
    val exportedAtMs: Long,
    val appVersion: String,
    val tables: List<TableDump>,
    /** prefs file name → (key → value). Already secret-filtered on build. */
    val prefs: Map<String, Map<String, Any?>>
)
