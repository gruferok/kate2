package com.katplus.app.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.dao.DownloadQueueDao
import com.katplus.app.data.local.dao.SyncPlaylistDao
import com.katplus.app.data.local.dao.PlaylistTrackDao
import com.katplus.app.data.local.dao.LibraryTrackDao
import com.katplus.app.data.local.dao.LikedTrackDao
import com.katplus.app.data.local.dao.EqProfileDao
import com.katplus.app.data.local.dao.PlaylistDao
import com.katplus.app.data.local.dao.PendingUploadDao
import com.katplus.app.data.local.dao.PendingPlaylistOpDao
import com.katplus.app.data.local.dao.SearchHistoryDao
import com.katplus.app.data.local.entity.TrackEntity
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.SyncPlaylistEntity
import com.katplus.app.data.local.entity.PlaylistTrackEntity
import com.katplus.app.data.local.entity.LibraryTrackEntity
import com.katplus.app.data.local.entity.LikedTrackEntity
import com.katplus.app.data.local.entity.PlaylistEntity
import com.katplus.app.data.local.entity.EqProfileEntity
import com.katplus.app.data.local.entity.TrackEqOverrideEntity
import com.katplus.app.data.local.entity.PendingUploadEntity
import com.katplus.app.data.local.entity.PendingPlaylistOpEntity
import com.katplus.app.data.local.entity.SearchHistoryEntity

@Database(
    entities = [
        TrackEntity::class,
        DownloadQueueEntity::class,
        SyncPlaylistEntity::class,
        PlaylistTrackEntity::class,
        LibraryTrackEntity::class,
        LikedTrackEntity::class,
        PlaylistEntity::class,
        EqProfileEntity::class,
        TrackEqOverrideEntity::class,
        PendingUploadEntity::class,
        PendingPlaylistOpEntity::class,
        SearchHistoryEntity::class
    ],
    version = 14,
    // K-30: the schema is exported to app/schemas/.../14.json and committed —
    // CI byte-compares the committed file with what the Room processor emits.
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun trackDao(): TrackDao
    abstract fun downloadQueueDao(): DownloadQueueDao
    abstract fun syncPlaylistDao(): SyncPlaylistDao
    abstract fun playlistTrackDao(): PlaylistTrackDao
    abstract fun libraryTrackDao(): LibraryTrackDao
    abstract fun likedTrackDao(): LikedTrackDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun eqProfileDao(): EqProfileDao
    abstract fun pendingUploadDao(): PendingUploadDao
    abstract fun pendingPlaylistOpDao(): PendingPlaylistOpDao
    abstract fun searchHistoryDao(): SearchHistoryDao

    companion object {
        /**
         * v6 → v7: introduces cached `playlists` table so the Playlists tab can
         * render offline. Pure additive migration — no existing rows touched —
         * so users keep their library, liked tracks, and `isCached` flags.
         *
         * IMPORTANT: this must NOT be replaced by destructive migration. The
         * downloaded MP3 bytes live in Media3 SimpleCache, but we need the
         * Room rows to know the file is ours. Wiping the rows orphans 100s of
         * MB of audio that the user worked hard to download.
         */
        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playlists` (" +
                        "`id` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`ownerId` TEXT NOT NULL, " +
                        "`accessKey` TEXT, " +
                        "`coverUrl` TEXT, " +
                        "`trackCount` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "`position` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`)" +
                        ")"
                )
            }
        }

        /**
         * v7 → v8: `playlist_tracks` joins on `trackId`, but the composite
         * primary key (playlistId, trackId) cannot serve that lookup — SQLite
         * was full-table-scanning the join column. Explicit index brings
         * `observePlaylistTracks` from O(n) to O(log n) per emission.
         */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_tracks_trackId` " +
                        "ON `playlist_tracks`(`trackId`)"
                )
            }
        }

        /** v8 → v9: equalizer profiles + per-track overrides. Pure additive. */
        val MIGRATION_8_9: Migration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `eq_profiles` (" +
                        "`id` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`bandsJson` TEXT NOT NULL, " +
                        "`isActive` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`)" +
                        ")"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `track_eq_overrides` (" +
                        "`trackId` TEXT NOT NULL, " +
                        "`bandsJson` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`trackId`)" +
                        ")"
                )
            }
        }

        /** v9 → v10: durable upload queue for log/report shipping with retry. */
        val MIGRATION_9_10: Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_upload` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`fileName` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`attemptCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastAttemptAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`nextAttemptAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastError` TEXT" +
                        ")"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pending_upload_nextAttemptAt` " +
                        "ON `pending_upload`(`nextAttemptAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pending_upload_createdAt` " +
                        "ON `pending_upload`(`createdAt`)"
                )
            }
        }

        /** v10 → v11: per-track user-set custom cover path. */
        val MIGRATION_10_11: Migration = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `tracks` ADD COLUMN `customCoverPath` TEXT")
            }
        }

        /**
         * v11 → v12: durable queue of playlist mutations (add/remove a track)
         * that were applied locally while offline and still need to be replayed
         * against VK. Pure additive — the local playlist_tracks rows are the
         * source of truth; this table only drives eventual server reconcile.
         */
        val MIGRATION_11_12: Migration = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_playlist_ops` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`op` TEXT NOT NULL, " +
                        "`trackId` TEXT NOT NULL, " +
                        "`playlistId` TEXT NOT NULL, " +
                        "`ownerId` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL" +
                        ")"
                )
            }
        }

        /**
         * v12 → v13: index `tracks.isCached`. It's the hottest WHERE column
         * (cached list/flow, janitor, recovery, reconcile, every migration pass)
         * and `tracks` grows unbounded with search results, so those filters
         * were full-scanning a table far larger than the cached subset.
         * Pure additive — CREATE INDEX only, no data touched.
         */
        val MIGRATION_12_13: Migration = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_isCached` ON `tracks`(`isCached`)")
            }
        }

        /**
         * v13 → v14: per-field search history, ranked by use count, backing the
         * suggestion dropdowns. Pure additive — one new table, nothing else
         * touched.
         */
        val MIGRATION_13_14: Migration = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `search_history` (" +
                        "`scope` TEXT NOT NULL, " +
                        "`normalized` TEXT NOT NULL, " +
                        "`term` TEXT NOT NULL, " +
                        "`useCount` INTEGER NOT NULL, " +
                        "`lastUsedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`scope`, `normalized`)" +
                        ")"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_search_history_scope_useCount` " +
                        "ON `search_history`(`scope`, `useCount`)"
                )
            }
        }
    }
}
