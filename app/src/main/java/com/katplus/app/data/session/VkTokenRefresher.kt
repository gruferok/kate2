package com.katplus.app.data.session

import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pulls a VK access token from:
 *  1. An older local comit / KatPlus / EMO installation (`com.katplus.app` or
 *     legacy `com.vkontakte.music` shared_prefs) via root (`su -mm`), including
 *     `vk_exchange_token` and the paired `device_id`.
 *  2. The official `com.vkontakte.android` app (`single_file_pref.xml`) via root.
 *
 * Startup auto-import never launches the VK app (`forceVkLaunch = false`).
 */
@Singleton
class VkTokenRefresher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userSession: UserSession,
    private val deviceIdProvider: VkDeviceIdProvider
) {
    private val mutex = Mutex()

    /**
     * Passive startup import from legacy builds or installed official VK app.
     * Returns null quietly when nothing is found or su isn't available.
     */
    suspend fun tryAutoImportLegacySession(): TokenSnapshot? = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!userSession.getToken().isNullOrBlank()) return@withContext null

            val packages = buildList {
                add(LEGACY_KATPLUS_PACKAGE)
                if (context.packageName != CURRENT_DEFAULT_PACKAGE) {
                    add(CURRENT_DEFAULT_PACKAGE)
                }
            }

            for (pkg in packages) {
                if (pkg == context.packageName) continue
                val sessionXml = readFileAsRoot("/data/data/$pkg/shared_prefs/user_session.xml")
                val legacySnap = LegacyPrefsParser.parseSessionPrefsXml(sessionXml) ?: continue
                val devXml = readFileAsRoot("/data/data/$pkg/shared_prefs/vk_device_id.xml")
                val legacyDeviceId = LegacyPrefsParser.parseDeviceIdXml(devXml)
                deviceIdProvider.adoptLegacyDeviceId(legacyDeviceId)

                val normalizedId = SessionTokens.normalizeUserId(legacySnap.userId)
                val created = if (legacySnap.createdMs > 0L) legacySnap.createdMs else System.currentTimeMillis()
                userSession.setTokens(
                    accessToken = legacySnap.accessToken,
                    userId = normalizedId,
                    createdAtMs = created,
                    exchangeToken = legacySnap.exchangeToken,
                    replaceSession = true
                )
                Log.i(TAG, "tryAutoImportLegacySession: imported session from $pkg")
                return@withContext TokenSnapshot(
                    accessToken = legacySnap.accessToken,
                    userId = normalizedId?.toLongOrNull() ?: 0L,
                    createdMs = created
                )
            }

            val officialXml = readFileAsRoot(VK_PREFS_PATH) ?: return@withContext null
            val parsed = LegacyPrefsParser.parseOfficialVkPrefsXml(officialXml) ?: return@withContext null
            val officialSnap = TokenSnapshot(parsed.accessToken, parsed.userId, parsed.createdMs)
            val normalizedId = SessionTokens.normalizeUserId(officialSnap.userId)
            val created = if (officialSnap.createdMs > 0L) officialSnap.createdMs else System.currentTimeMillis()
            userSession.setTokens(
                accessToken = officialSnap.accessToken,
                userId = normalizedId,
                createdAtMs = created,
                replaceSession = true
            )
            Log.i(TAG, "tryAutoImportLegacySession: imported session from $VK_PACKAGE")
            officialSnap
        }
    }

    suspend fun refreshFromOfficialApp(forceVkLaunch: Boolean = false): Result<TokenSnapshot> = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                if (forceVkLaunch) {
                    launchVkAppForRefresh()
                    delay(VK_REFRESH_WAIT_MS)
                }

                val prefsXml = readFileAsRoot(VK_PREFS_PATH)
                    ?: return@withContext Result.failure<TokenSnapshot>(
                        IllegalStateException("Не удалось прочитать prefs com.vkontakte.android (нет root?)")
                    )

                val parsed = LegacyPrefsParser.parseOfficialVkPrefsXml(prefsXml)
                    ?: return@withContext Result.failure<TokenSnapshot>(
                        IllegalStateException("Не нашёл токен в session_management_unencrypted__authorized")
                    )
                val snapshot = TokenSnapshot(parsed.accessToken, parsed.userId, parsed.createdMs)

                val created = if (snapshot.createdMs > 0L) snapshot.createdMs else System.currentTimeMillis()
                userSession.setTokens(
                    accessToken = snapshot.accessToken,
                    userId = SessionTokens.normalizeUserId(snapshot.userId),
                    createdAtMs = created
                )
                if (com.vkontakte.music.BuildConfig.DEBUG) {
                    Log.d(TAG, "refreshFromOfficialApp: ok user=${snapshot.userId} createdMs=$created")
                } else {
                    Log.d(TAG, "refreshFromOfficialApp: ok")
                }
                Result.success(snapshot)
            } catch (e: CancellationException) {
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

    private fun readFileAsRoot(path: String): String? {
        return try {
            val proc = ProcessBuilder("su", "-mm", "-c", "cat $path")
                .redirectErrorStream(false)
                .start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            synchronized(sb) { sb.append(line).append("\n") }
                        }
                    }
                } catch (_: Exception) { }
            }
            reader.start()
            if (!proc.waitFor(SU_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                reader.join(1_000)
                Log.w(TAG, "readFileAsRoot: su timed out for $path")
                return null
            }
            reader.join(2_000)
            val finished = proc.exitValue()
            val out = synchronized(sb) { sb.toString() }
            if (finished != 0 || out.isBlank()) null else out
        } catch (e: Exception) {
            Log.w(TAG, "readFileAsRoot: su unavailable: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "VkTokenRefresher"
        private const val VK_PACKAGE = "com.vkontakte.android"
        private const val LEGACY_KATPLUS_PACKAGE = "com.katplus.app"
        private const val CURRENT_DEFAULT_PACKAGE = "com.vkontakte.music"
        private const val VK_PREFS_PATH = "/data/data/com.vkontakte.android/shared_prefs/single_file_pref.xml"
        private const val VK_REFRESH_WAIT_MS = 6_000L
        private const val SU_TIMEOUT_SEC = 10L
    }
}

data class TokenSnapshot(
    val accessToken: String,
    val userId: Long,
    val createdMs: Long
)
