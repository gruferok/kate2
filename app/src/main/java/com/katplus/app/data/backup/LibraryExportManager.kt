package com.katplus.app.data.backup

import android.content.ContentValues
import android.content.Context
import androidx.room.withTransaction
import com.katplus.app.data.local.AppDatabase
import com.katplus.app.data.storage.ExternalStorageManager
import com.katplus.app.data.storage.StorageMigration
import com.katplus.app.data.log.AppLogger
import com.vkontakte.music.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Result of a restore run. */
data class ImportReport(
    val tablesRestored: Int,
    val rowsRestored: Int,
    val prefsRestored: Int
)

/**
 * K-24: export / restore of the media library and non-secret settings via
 * `/sdcard/EMO/.emo/export/v1-export.json` (docs/v2/01-architecture.md §9).
 *
 * Security model (the Android-Keystore trap, see [BackupSpec]):
 *  - the file is plain JSON, deliberately NOT encrypted with Android Keystore;
 *  - VK tokens / LAN-sync keys never leave the private storage — only the
 *    whitelisted tables and secret-filtered preference files are dumped;
 *  - restore validates format version + Room identity hash before touching
 *    the database and swaps all tables in a single transaction.
 */
@Singleton
class LibraryExportManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: AppDatabase,
    private val esm: ExternalStorageManager,
    private val storageMigration: StorageMigration,
    private val appLogger: AppLogger
) {

    /** The one export file. ExportedAt lives inside; file mtime is the fallback. */
    val exportFile: File get() = File(esm.exportDir, BackupSpec.FILE_NAME)

    /** Epoch-ms timestamp of the existing export, or 0 when absent. */
    fun existingExportAtMs(): Long = if (exportFile.isFile) exportFile.lastModified() else 0L

    suspend fun exportBackup(): Result<ExportPackage> = withContext(Dispatchers.IO) {
        runCatching {
            if (!esm.hasPermission()) throw IOException("Нет доступа к хранилищу")

            val tables = BackupSpec.EXPORTED_TABLES.map { name -> TableDump(name, dumpTable(name)) }
            val prefs = readNonSecretPrefs()
            val pkg = ExportPackage(
                exportFormatVersion = BackupSpec.EXPORT_FORMAT_VERSION,
                dbSchemaVersion = BackupSpec.DB_SCHEMA_VERSION,
                roomIdentityHash = BackupSpec.ROOM_IDENTITY_HASH,
                exportedAtMs = System.currentTimeMillis(),
                appVersion = BuildConfig.VERSION_NAME,
                tables = tables,
                prefs = prefs
            )
            val json = LibraryExportSerializer.toJson(pkg)

            // Atomic write: .part → fsync → rename (K-24). The sweep in
            // StorageMigration removes stale .part files from this directory.
            esm.exportDir.mkdirs()
            val part = File(esm.exportDir, BackupSpec.FILE_NAME + BackupSpec.PART_SUFFIX)
            FileOutputStream(part).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!part.renameTo(exportFile)) {
                part.delete()
                throw IOException("Не удалось сохранить файл экспорта")
            }
            val rows = tables.sumOf { it.rows.size }
            appLogger.i(TAG, "exportBackup: ${tables.size} tables, $rows rows, ${prefs.size} pref files")
            pkg
        }
    }

    suspend fun importBackup(): Result<ImportReport> = withContext(Dispatchers.IO) {
        runCatching {
            if (!exportFile.isFile) throw IOException("Файл резервной копии не найден")
            val json = exportFile.readText(Charsets.UTF_8)
            val pkg = LibraryExportSerializer.fromJson(json)
                ?: throw IOException("Файл несовместим с текущей версией схемы")

            // One transaction: wipe + refill every restored table. FK checks are
            // parked around it (PRAGMA is a no-op inside a transaction).
            val wdb = db.openHelper.writableDatabase
            var rows = 0
            wdb.execSQL("PRAGMA foreign_keys=OFF")
            try {
                db.withTransaction {
                    // Children first when deleting, parents first when inserting.
                    for (t in pkg.tables.reversed()) {
                        wdb.delete(t.name, null, null)
                    }
                    for (t in pkg.tables) {
                        for (row in t.rows) {
                            val cv = ContentValues()
                            for ((k, v) in row) putContentValue(cv, k, v)
                            wdb.insert(t.name, 5 /* CONFLICT_REPLACE */, cv)
                            rows++
                        }
                    }
                }
            } finally {
                wdb.execSQL("PRAGMA foreign_keys=ON")
            }

            // Non-secret prefs (already filtered both on build and parse).
            var prefFiles = 0
            for ((file, kv) in pkg.prefs) {
                val editor = context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear()
                for ((k, v) in kv) {
                    when (v) {
                        is Boolean -> editor.putBoolean(k, v)
                        is Int -> editor.putInt(k, v)
                        is Long -> editor.putLong(k, v)
                        is Float -> editor.putFloat(k, v)
                        is Double -> editor.putFloat(k, v.toFloat())
                        is String -> editor.putString(k, v)
                        is Set<*> -> editor.putStringSet(k, v.map { it.toString() }.toSet())
                        null -> Unit
                        else -> editor.putString(k, v.toString())
                    }
                }
                editor.commit()
                prefFiles++
            }

            // Reconcile on-disk cache with the freshly restored rows, then fix
            // category links so the UI matches reality immediately.
            storageMigration.reconcileCacheWithDisk()
            storageMigration.rebuildCategoryLinks()
            appLogger.i(TAG, "importBackup: ${pkg.tables.size} tables, $rows rows, $prefFiles pref files")
            ImportReport(pkg.tables.size, rows, prefFiles)
        }
    }

    private fun dumpTable(name: String): List<Map<String, Any?>> {
        val rows = mutableListOf<Map<String, Any?>>()
        db.openHelper.readableDatabase.query("SELECT * FROM $name").use { c ->
            val cols = c.columnNames
            while (c.moveToNext()) {
                val row = LinkedHashMap<String, Any?>(cols.size)
                for (i in cols.indices) {
                    row[cols[i]] = when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        android.database.Cursor.FIELD_TYPE_STRING -> c.getString(i)
                        else -> c.getBlob(i)
                    }
                }
                rows.add(row)
            }
        }
        return rows
    }

    private fun readNonSecretPrefs(): Map<String, Map<String, Any?>> {
        val out = LinkedHashMap<String, Map<String, Any?>>()
        for (file in BackupSpec.NON_SECRET_PREF_FILES) {
            val all = context.getSharedPreferences(file, Context.MODE_PRIVATE).all ?: continue
            val kv = LinkedHashMap<String, Any?>()
            for ((k, v) in all) {
                if (BackupSpec.isSecretKeyName(k)) continue
                kv[k] = v
            }
            out[file] = kv
        }
        return out
    }

    private fun putContentValue(cv: ContentValues, key: String, value: Any?) {
        when (value) {
            null -> cv.putNull(key)
            is Boolean -> cv.put(key, value)
            is Int -> cv.put(key, value)
            is Long -> cv.put(key, value)
            is Float -> cv.put(key, value)
            is Double -> cv.put(key, value)
            is String -> cv.put(key, value)
            is ByteArray -> cv.put(key, value)
            else -> cv.put(key, value.toString())
        }
    }

    companion object {
        private const val TAG = "LibraryExport"
    }
}
