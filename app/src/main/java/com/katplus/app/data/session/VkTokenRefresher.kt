package com.katplus.app.data.session

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pulls a fresh VK access token directly from the official `com.vkontakte.android`
 * app's preferences via root (Magisk `su`). Workflow:
 *
 * 1. Optionally launches the VK app so its background JWT-refresh writes the
 *    latest token to `single_file_pref.xml`.
 * 2. Reads that file via `su -c cat`.
 * 3. Parses the `session_management_unencrypted__authorized` JSON blob.
 * 4. Persists the extracted (token, userId, createdMs) triple into [UserSession].
 *
 * Requires:
 *  - rooted device with a working `su` binary (Magisk)
 *  - `com.vkontakte.android` installed and previously logged in
 *
 * The launch step is suppressed during the silent auto-retry path to keep
 * recovery from `error_code: 5` invisible whenever the on-disk token is already
 * fresh enough.
 */
@Singleton
class VkTokenRefresher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userSession: UserSession
) {
    private val mutex = Mutex()

    /**
     * @param forceVkLaunch if true, briefly opens VK to nudge it into refreshing
     *  its own token before we read the prefs file. The user sees a flash of VK.
     *  If false, we skip that step and read whatever is currently on disk.
     */
    suspend fun refreshFromOfficialApp(forceVkLaunch: Boolean = false): Result<TokenSnapshot> = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                if (forceVkLaunch) {
                    launchVkAppForRefresh()
                    delay(VK_REFRESH_WAIT_MS)
                }

                val prefsXml = readPrefsAsRoot()
                    ?: return@withContext Result.failure<TokenSnapshot>(
                        IllegalStateException("Не удалось прочитать prefs com.vkontakte.android (нет root?)")
                    )

                val snapshot = parseTokenFromPrefs(prefsXml)
                    ?: return@withContext Result.failure<TokenSnapshot>(
                        IllegalStateException("Не нашёл токен в session_management_unencrypted__authorized")
                    )

                userSession.setTokens(
                    accessToken = snapshot.accessToken,
                    // F-A2 (review 1_V14): a parse that yields 0 must stay
                    // "unknown" (null), not "0" — see F-A1/SessionTokens.
                    userId = SessionTokens.normalizeUserId(snapshot.userId),
                    createdAtMs = snapshot.createdMs
                )
                // Don't log createdMs in release — combined with the userId
                // it leaks token age, useful only for an attacker triaging
                // stolen credentials.
                if (com.vkontakte.music.BuildConfig.DEBUG) {
                    Log.d(TAG, "refreshFromOfficialApp: ok user=${snapshot.userId} createdMs=${snapshot.createdMs}")
                } else {
                    Log.d(TAG, "refreshFromOfficialApp: ok")
                }
                Result.success(snapshot)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "refreshFromOfficialApp failed", e)
                Result.failure(e)
            }
        }
    }

    private fun launchVkAppForRefresh() {
        val intent = context.packageManager.getLaunchIntentForPackage(VK_PACKAGE) ?: return
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
        )
        runCatching { context.startActivity(intent) }
    }

    /**
     * Run `su -mm -c cat <vk_prefs>` and return the file content, or null if su fails.
     *
     * `-mm` (mount-master) is required because Android gives each app its own mount
     * namespace where other apps' /data/data dirs are invisible. Without it, even the
     * spawned root process sees `/data/data/com.vkontakte.android: No such file or directory`.
     */
    private fun readPrefsAsRoot(): String? {
        return try {
            val proc = ProcessBuilder("su", "-mm", "-c", "cat $VK_PREFS_PATH")
                .redirectErrorStream(false)
                .start()
            // Drain on a side thread so a hung su prompt can't block us before
            // the waitFor deadline below (K-29).
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            synchronized(sb) { sb.append(line).append("\n") }
                        }
                    }
                } catch (_: Exception) { /* closed by destroyForcibly */ }
            }
            reader.start()
            if (!proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                reader.join(1_000)
                Log.w(TAG, "readPrefsAsRoot: su timed out")
                return null
            }
            reader.join(2_000)
            val finished = proc.exitValue()
            val out = synchronized(sb) { sb.toString() }
            if (finished != 0 || out.isBlank()) null else out
        } catch (e: Exception) {
            Log.w(TAG, "readPrefsAsRoot: su unavailable: ${e.message}")
            null
        }
    }

    private fun parseTokenFromPrefs(xml: String): TokenSnapshot? {
        // Locate the <string name="session_management_unencrypted__authorized">…</string> entry.
        val match = SESSION_REGEX.find(xml) ?: return null
        val rawJson = match.groupValues[1]
            .replace("&quot;", "\"")
            .replace("&#10;", "")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .trim()

        return try {
            val arr = Gson().fromJson(rawJson, JsonArray::class.java) ?: return null
            if (arr.size() == 0) return null
            val first = arr[0].asJsonObject
            val tokenObj = first.getAsJsonObject("token") ?: return null
            val token = tokenObj["value"]?.asString ?: return null
            val createdMs = tokenObj["createdMs"]?.asLong ?: System.currentTimeMillis()
            val userId = first.getAsJsonObject("userData")?.get("userId")?.asLong ?: 0L
            TokenSnapshot(accessToken = token, userId = userId, createdMs = createdMs)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "parseTokenFromPrefs failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "VkTokenRefresher"
        private const val VK_PACKAGE = "com.vkontakte.android"
        private const val VK_PREFS_PATH = "/data/data/com.vkontakte.android/shared_prefs/single_file_pref.xml"
        private const val VK_REFRESH_WAIT_MS = 6_000L

        private val SESSION_REGEX = Regex(
            """session_management_unencrypted__authorized">\s*([^<]+)</string>"""
        )
    }
}

data class TokenSnapshot(
    val accessToken: String,
    val userId: Long,
    val createdMs: Long
)
