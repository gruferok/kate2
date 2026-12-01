package com.katplus.app.data.gdrive

import com.katplus.app.data.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Low-level Drive v3 API operations: folder find/create, multipart file upload,
 * and file download. All methods require a valid access token passed directly.
 *
 * Folder layout maintained on Drive:
 *   EMO/
 *     <deviceId>/
 *       config.json
 *       info.json
 *       logs/
 *       reports/
 */
@Singleton
class GDriveClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val logger: AppLogger
) {
    private val isoFmt = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    }

    fun nowIso(): String = isoFmt.get()!!.format(Date())

    /**
     * Memoized result of [ensureDeviceFolderTree]. The tree is walked with 4
     * list/create calls, and the poller asks for it twice per 60 s cycle
     * (config + info) — ~8 extra HTTPS requests a minute for an id that never
     * changes. Callers drop it via [invalidateDeviceFolder] when a find/upload
     * in that folder fails (folder trashed, account switched); the TTL bounds
     * staleness for callers that never see such a failure.
     */
    private class DeviceFolder(val deviceId: String, val folderId: String, val atMs: Long)
    @Volatile private var deviceFolder: DeviceFolder? = null

    /** Forget the memoized device folder; the next [ensureDeviceFolderTree] re-walks Drive. */
    fun invalidateDeviceFolder() {
        deviceFolder = null
    }

    /**
     * Finds or creates the folder tree EMO/<deviceId>/logs and EMO/<deviceId>/reports.
     * Returns the <deviceId> folder ID, or null on failure.
     */
    suspend fun ensureDeviceFolderTree(accessToken: String, deviceId: String): String? =
        withContext(Dispatchers.IO) {
            deviceFolder?.let { m ->
                if (m.deviceId == deviceId && System.currentTimeMillis() - m.atMs < DEVICE_FOLDER_TTL_MS) {
                    return@withContext m.folderId
                }
            }
            val emoId = findOrCreateFolder(accessToken, "EMO", null) ?: return@withContext null
            val deviceFolderId = findOrCreateFolder(accessToken, deviceId, emoId) ?: return@withContext null
            val logsOk = findOrCreateFolder(accessToken, "logs", deviceFolderId) != null
            val reportsOk = findOrCreateFolder(accessToken, "reports", deviceFolderId) != null
            // Only a fully-built tree is remembered, so a failed subfolder
            // create is retried on the next call instead of being skipped.
            if (logsOk && reportsOk) {
                deviceFolder = DeviceFolder(deviceId, deviceFolderId, System.currentTimeMillis())
            }
            deviceFolderId
        }

    /**
     * Returns the ID of a subfolder named [name] inside [parentId] (or Drive root if null),
     * creating it if it does not exist.
     */
    suspend fun findOrCreateFolder(
        accessToken: String,
        name: String,
        parentId: String?
    ): String? = withContext(Dispatchers.IO) {
        val parentQuery = if (parentId != null) " and '$parentId' in parents" else ""
        val q = "name='${name.replace("'", "\\'")}' and mimeType='application/vnd.google-apps.folder'" +
            " and trashed=false$parentQuery"

        val listRequest = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=${encode(q)}&fields=files(id,name)&spaces=drive")
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()

        try {
            val existingId = okHttpClient.newCall(listRequest).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val files = JSONObject(response.body?.string() ?: "{}").optJSONArray("files")
                if (files != null && files.length() > 0) {
                    files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() }
                } else null
            }
            if (existingId != null) return@withContext existingId

            val metaJson = buildString {
                append("{\"name\":\"$name\",\"mimeType\":\"application/vnd.google-apps.folder\"")
                if (parentId != null) append(",\"parents\":[\"$parentId\"]")
                append("}")
            }
            val createRequest = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?fields=id")
                .addHeader("Authorization", "Bearer $accessToken")
                .post(metaJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            okHttpClient.newCall(createRequest).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                JSONObject(response.body?.string() ?: "{}").optString("id").takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            logger.w(TAG, "findOrCreateFolder($name) error: ${e.message}")
            null
        }
    }

    /**
     * Uploads [content] as a UTF-8 text file named [fileName] into [parentFolderId].
     * Uses multipart upload. Returns the new file's Drive ID on success.
     */
    suspend fun uploadTextFile(
        accessToken: String,
        fileName: String,
        content: String,
        parentFolderId: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val metadataJson = "{\"name\":\"$fileName\",\"parents\":[\"$parentFolderId\"]}"

        // Content-Type is NOT a valid part-header for OkHttp MultipartBody
        // (OkHttp throws "Unexpected header: Content-Type" if you try). The
        // per-part media type comes from the RequestBody itself.
        val multipart = MultipartBody.Builder("boundary_emo_upload")
            .setType(MultipartBody.MIXED)
            .addPart(metadataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(content.toByteArray(Charsets.UTF_8).toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()

        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
            .addHeader("Authorization", "Bearer $accessToken")
            .post(multipart)
            .build()

        try {
            okHttpClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                when (response.code) {
                    200, 201 -> {
                        val id = JSONObject(body).optString("id")
                        Result.success(id)
                    }
                    401 -> Result.failure(HttpException(401, "Unauthorized"))
                    else -> Result.failure(IllegalStateException("Drive upload ${response.code}: $body"))
                }
            }
        } catch (e: HttpException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Downloads the text content of a file by [fileId]. Returns null on any failure.
     */
    suspend fun downloadTextFile(accessToken: String, fileId: String): String? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
                .addHeader("Authorization", "Bearer $accessToken")
                .get()
                .build()
            try {
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    response.body?.string()
                }
            } catch (e: Exception) {
                logger.w(TAG, "downloadTextFile($fileId) error: ${e.message}")
                null
            }
        }

    /**
     * Returns the Drive file ID of [fileName] in [parentFolderId], or null if not found.
     */
    suspend fun findFile(accessToken: String, fileName: String, parentFolderId: String): String? =
        withContext(Dispatchers.IO) {
            val q = "name='${fileName.replace("'", "\\'")}' and '$parentFolderId' in parents and trashed=false"
            val request = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?q=${encode(q)}&fields=files(id)&spaces=drive")
                .addHeader("Authorization", "Bearer $accessToken")
                .get()
                .build()
            try {
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val files = JSONObject(response.body?.string() ?: "{}").optJSONArray("files")
                    if (files != null && files.length() > 0)
                        files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() }
                    else null
                }
            } catch (e: Exception) {
                null
            }
        }

    class HttpException(val code: Int, message: String) : Exception(message)

    companion object {
        private const val TAG = "GDriveClient"
        private const val DEVICE_FOLDER_TTL_MS = 30 * 60_000L
        private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
    }
}
