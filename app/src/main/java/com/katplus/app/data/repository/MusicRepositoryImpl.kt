package com.katplus.app.data.repository

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.google.gson.Gson
import com.katplus.app.data.cache.MusicCacheManager
import com.katplus.app.data.local.dao.LibraryTrackDao
import com.katplus.app.data.local.dao.LikedTrackDao
import com.katplus.app.data.local.dao.PlaylistDao
import com.katplus.app.data.local.dao.PlaylistTrackDao
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.entity.LibraryTrackEntity
import com.katplus.app.data.local.entity.LikedTrackEntity
import com.katplus.app.data.local.entity.PlaylistEntity
import com.katplus.app.data.local.entity.PlaylistTrackEntity
import com.katplus.app.data.local.entity.PendingPlaylistOpEntity
import com.katplus.app.data.local.entity.TrackEntity
import com.katplus.app.data.remote.NativeVkClient
import com.katplus.app.data.remote.model.Friend
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.session.LivenessProbeGate
import com.katplus.app.data.session.RefreshOutcome
import com.katplus.app.data.session.SessionTokens
import com.katplus.app.data.session.SilentRefreshCoordinator
import com.katplus.app.data.session.TokenInputParser
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

@UnstableApi
class MusicRepositoryImpl @Inject constructor(
    private val context: Context,
    // Lazy: NativeVkClient's init does System.loadLibrary on a ~10 MB Go .so,
    // and this repository is injected from App.onCreate on the main thread.
    // Nothing calls it today, so the library is never loaded unless get() is.
    @Suppress("unused") private val nativeClient: dagger.Lazy<NativeVkClient>,
    private val userSession: com.katplus.app.data.session.UserSession,
    private val tokenRefresher: com.katplus.app.data.session.VkTokenRefresher,
    private val authRefreshClient: com.katplus.app.data.session.VkAuthRefreshClient,
    private val appSettings: com.katplus.app.data.session.AppSettings,
    private val trackDao: TrackDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val libraryTrackDao: LibraryTrackDao,
    private val likedTrackDao: LikedTrackDao,
    private val okHttpClient: OkHttpClient,
    private val appLogger: com.katplus.app.data.log.AppLogger,
    private val playlistDao: PlaylistDao,
    private val deviceIdProvider: com.katplus.app.data.session.VkDeviceIdProvider,
    private val userAgentProvider: com.katplus.app.data.session.VkUserAgentProvider,
    private val esm: com.katplus.app.data.storage.ExternalStorageManager,
    private val pendingPlaylistOpDao: com.katplus.app.data.local.dao.PendingPlaylistOpDao
) : MusicRepository {

    private val gson = Gson()
    private val API_BASE_URL = "https://api.vk.com/method/"
    private val API_VERSION = "5.131"

    private val VK_OFFICIAL_CLIENT_ID = "2274003"
    private val VK_OFFICIAL_CLIENT_SECRET = "hHbZxrka2uZ6jB1inYsH"

    // Hotfix: single-flight silent refresh with verdict memory. When parallel
    // startup requests all die with code 5 on the same stale access token,
    // exactly one refresh round runs; the rest reuse the rotated token. Only a
    // FATAL auth rejection is allowed to end the session ("user must re-auth");
    // a network timeout mid-refresh keeps the user logged in (see
    // [SilentRefreshCoordinator] / [RefreshOutcome]).
    private val refreshCoordinator = SilentRefreshCoordinator(
        currentToken = { userSession.getToken() },
        doRefresh = { usedToken -> silentRefresh(usedToken) }
    )

    private val livenessProbeGate = LivenessProbeGate(
        currentToken = { userSession.getToken() },
        probeDead = { probeToken -> probeTokenIsDead(probeToken) }
    )

    private suspend fun probeTokenIsDead(probeToken: String): Boolean {
        return try {
            doNativeRequestWithRetry("users.get", emptyMap(), overrideToken = probeToken)
            appLogger.w(TAG, "users.get answered for token — error 5 was method-scoped, keeping session")
            false
        } catch (e: VkApiError.TokenInvalid) {
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "users.get liveness probe failed (${e.javaClass.simpleName}); keeping session")
            false
        }
    }

    private suspend fun handleConfirmedRefreshRejection(usedToken: String, reason: String) {
        val current = userSession.getToken()
        if (!current.isNullOrBlank() && current != usedToken) {
            return
        }
        val probeToken = current?.takeIf { it.isNotBlank() } ?: usedToken
        if (livenessProbeGate.isTokenReallyDead(probeToken)) {
            appLogger.e(TAG, "Token refresh failed and users.get rejected token; user must re-auth ($reason)")
            userSession.notifyAuthRequired(probeToken)
        }
    }

    /**
     * One full refresh chain: `auth.refreshTokens`/`auth.refreshToken` inside
     * [VkAuthRefreshClient], then the optional root fallback. Classifies the
     * combined failure so the coordinator can tell a dead session from a dead
     * network.
     */
    private suspend fun silentRefresh(usedToken: String): com.katplus.app.data.session.RefreshOutcome {
        val errors = mutableListOf<Throwable?>()
        // PRIMARY path inside `authRefreshClient.refresh()`:
        //   0. If the session already holds a different token than the one
        //      that failed, a concurrent refresh won — reuse it, no network.
        //   1. auth.refreshTokens (plural) with stored exchange_token — VK
        //      official app's flow, no Google services needed.
        //   2. Falls back to auth.refreshToken (singular) + FCM receipt
        //      if the exchange_token is missing or has been rejected.
        var refreshed: com.katplus.app.data.session.TokenSnapshot? = null
        val currentToken = userSession.getToken()
        if (!currentToken.isNullOrBlank()) {
            val result = authRefreshClient.refresh(usedToken)
            refreshed = result.getOrNull()
            errors.add(result.exceptionOrNull())
        } else {
            errors.add(null)
        }
        // FALLBACK: root-only paths that read VK app's prefs. Skipped
        // entirely when the user disables root fallback in settings — in
        // that case a dead token means manual re-auth is needed.
        //
        // F-A6 (review 1_V14): ALSO skipped when the session holds no token at
        // all. With an empty session the primary path never ran, and the root
        // path's setTokens would RESURRECT/CREATE a session with no user action
        // (desktop equivalent is closed by TryStoreRefreshed's guard). Root may
        // only recover a session that still exists.
        if (refreshed == null && appSettings.useRootFallback.value && !currentToken.isNullOrBlank()) {
            appLogger.w(TAG, "in-app refresh paths failed, trying VK prefs (root)")
            val previousCreatedMs = userSession.getTokenCreatedAt()
            val first = tokenRefresher.refreshFromOfficialApp(forceVkLaunch = false)
            errors.add(first.exceptionOrNull())
            refreshed = first.getOrNull()
            // FALLBACK 2: bring VK to foreground to nudge it into refreshing.
            if (refreshed == null || refreshed.createdMs <= previousCreatedMs) {
                val second = tokenRefresher.refreshFromOfficialApp(forceVkLaunch = true)
                errors.add(second.exceptionOrNull())
                val snap = second.getOrNull()
                if (snap != null) refreshed = snap
            }
        }
        return if (refreshed != null) {
            com.katplus.app.data.session.RefreshOutcome.Success
        } else {
            com.katplus.app.data.session.classifyRefreshFailures(errors)
        }
    }

    // K-04: request assembly and the VK `sig` live in [VkApiRequest] —
    // pure Kotlin, unit-tested (VkApiRequestTest). The signature formula is
    // unchanged: md5("/method/<m>?<sorted raw k=v><secret>"), same bytes the
    // desktop client signs (VkSigner.cs).

    private suspend fun performNativeRequest(
        method: String,
        params: Map<String, String>,
        overrideToken: String? = null
    ): String? {
        // Captured BEFORE the attempt: this is the token that dies if the call
        // fails with TokenInvalid. Re-reading the session after the failure
        // could already see a token a parallel refresh just installed, and
        // refreshing THAT again rotates the exchange token once per waiter.
        val usedToken = userSession.getToken()
        // First attempt with whatever token is currently in session.
        return try {
            doNativeRequestWithRetry(method, params, overrideToken)
        } catch (e: VkApiError.TokenInvalid) {
            // overrideToken comes from explicit verifyToken — don't try to refresh
            // a token the user just typed in.
            if (overrideToken != null) {
                appLogger.w(TAG, "Override token invalid: ${e.message}")
                return null
            }
            // F-A6 (review 1_V14): an EMPTY session must not trigger a refresh
            // at all — silentRefresh's root fallback used to resurrect/build a
            // session without any user action. Same guard in
            // performNativeRequestOrThrow.
            if (usedToken.isNullOrBlank()) {
                appLogger.w(TAG, "Token invalid for $method with empty session token — no refresh without a session")
                return null
            }
            appLogger.w(TAG, "Token invalid for $method, attempting silent refresh")
            when (val outcome = refreshCoordinator.refreshOnce(usedToken.orEmpty())) {
                is com.katplus.app.data.session.RefreshOutcome.Success -> {
                    appLogger.i(TAG, "Token refresh ok (path resolved by VkAuthRefreshClient)")
                    try {
                        doNativeRequestWithRetry(method, params, overrideToken = null)
                    } catch (e2: VkApiError.TokenInvalid) {
                        handleConfirmedRefreshRejection(usedToken.orEmpty(), "token invalid after refresh")
                        null
                    } catch (e2: VkApiError) {
                        appLogger.e(TAG, "VK API $method failed after refresh", e2)
                        null
                    } catch (e2: kotlinx.coroutines.CancellationException) {
                        throw e2
                    } catch (e2: Exception) {
                        appLogger.e(TAG, "VK API $method I/O failure after refresh", e2)
                        null
                    }
                }
                is com.katplus.app.data.session.RefreshOutcome.Transient -> {
                    // Network trouble mid-refresh: the session is still alive.
                    // Fail THIS request quietly — the user must NOT be sent to
                    // the login screen over a timeout.
                    appLogger.w(
                        TAG,
                        "Token refresh hit a network failure for $method; keeping session",
                        outcome.cause
                    )
                    null
                }
                is com.katplus.app.data.session.RefreshOutcome.AuthRejected -> {
                    val current = userSession.getToken()
                    if (!current.isNullOrBlank() && current != usedToken) {
                        try {
                            doNativeRequestWithRetry(method, params, overrideToken = null)
                        } catch (e2: VkApiError) {
                            appLogger.e(TAG, "VK API $method failed after concurrent token change", e2)
                            null
                        } catch (e2: kotlinx.coroutines.CancellationException) {
                            throw e2
                        } catch (e2: Exception) {
                            appLogger.e(TAG, "VK API $method I/O failure after concurrent token change", e2)
                            null
                        }
                    } else {
                        handleConfirmedRefreshRejection(usedToken.orEmpty(), outcome.reason)
                        null
                    }
                }
            }
        } catch (e: VkApiError) {
            appLogger.e(TAG, "VK API $method failed", e)
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            // CancellationException is an IllegalStateException: swallowing it
            // here turned a cancelled caller (e.g. a superseded search) into a
            // "failed request" that still ran its follow-up writes.
            throw e
        } catch (e: Exception) {
            appLogger.e(TAG, "VK API $method I/O failure", e)
            null
        }
    }

    /**
     * Like [performNativeRequest] but lets [VkApiError.Other] propagate to the
     * caller so it can inspect the error code (e.g. 15 = access denied).
     * Token refresh logic is identical to [performNativeRequest].
     */
    private suspend fun performNativeRequestOrThrow(
        method: String,
        params: Map<String, String>
    ): String? {
        // See performNativeRequest: the token that dies is the one sent, not
        // whatever the session holds after the failure.
        val usedToken = userSession.getToken()
        return try {
            doNativeRequestWithRetry(method, params, overrideToken = null)
        } catch (e: VkApiError.TokenInvalid) {
            // F-A6 (review 1_V14): see performNativeRequest — an empty session
            // must not trigger a refresh (root fallback could resurrect it).
            if (usedToken.isNullOrBlank()) {
                appLogger.w(TAG, "Token invalid for $method with empty session token — no refresh without a session")
                return null
            }
            appLogger.w(TAG, "Token invalid for $method, attempting silent refresh")
            when (val outcome = refreshCoordinator.refreshOnce(usedToken.orEmpty())) {
                is com.katplus.app.data.session.RefreshOutcome.Success -> {
                    appLogger.i(TAG, "Token refresh ok ($method retry)")
                    // Let VkApiError.Other propagate from the retry attempt
                    try {
                        doNativeRequestWithRetry(method, params, overrideToken = null)
                    } catch (e2: VkApiError.TokenInvalid) {
                        handleConfirmedRefreshRejection(usedToken.orEmpty(), "token invalid after refresh")
                        null
                    }
                }
                is com.katplus.app.data.session.RefreshOutcome.Transient -> {
                    appLogger.w(
                        TAG,
                        "Token refresh hit a network failure for $method; keeping session",
                        outcome.cause
                    )
                    null
                }
                is com.katplus.app.data.session.RefreshOutcome.AuthRejected -> {
                    val current = userSession.getToken()
                    if (!current.isNullOrBlank() && current != usedToken) {
                        try {
                            doNativeRequestWithRetry(method, params, overrideToken = null)
                        } catch (e2: VkApiError.TokenInvalid) {
                            handleConfirmedRefreshRejection(current, "token invalid after concurrent token change")
                            null
                        }
                    } else {
                        handleConfirmedRefreshRejection(usedToken.orEmpty(), outcome.reason)
                        null
                    }
                }
            }
        }
        // VkApiError.Other propagates to caller; I/O exceptions propagate too.
    }

    private companion object {
        private const val TAG = "MusicRepository"
    }

    /**
     * Wraps [doNativeRequest] with bounded retry on transient I/O failures
     * (no DNS, socket timeout, generic I/O). VK-level errors short-circuit
     * the loop — they are not transient.
     */
    private suspend fun doNativeRequestWithRetry(
        method: String,
        params: Map<String, String>,
        overrideToken: String?,
        maxAttempts: Int = 3
    ): String? {
        var attempt = 0
        var lastIo: Exception? = null
        while (attempt < maxAttempts) {
            attempt++
            try {
                return doNativeRequest(method, params, overrideToken)
            } catch (e: VkApiError) {
                // K-19/K-20: business errors (auth 5, captcha 14, denied 15,
                // bad params 100, …) are typed and propagate to the caller —
                // performNativeRequestOrThrow exposes the code, and a retry
                // could only double-execute the mutation.
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // K-20: retry only transient transport failures, and only when
                // re-sending is safe — unknown host (never sent) for anything,
                // timeouts/IO only for idempotent gets. No blind retry x3 on
                // audio.add & friends.
                if (!VkRetryPolicy.shouldRetry(method, e, attempt, maxAttempts)) throw e
                lastIo = e
            }
            // Backoff before retry (F-A7: comment now matches the math):
            // attempt=1 → 400 + 200*2 = 800ms; attempt=2 → 400 + 200*4 = 1.2s.
            if (attempt < maxAttempts) {
                delay(400L + 200L * (1 shl attempt))
            }
        }
        Log.w("MusicRepositoryImpl", "VK API $method gave up after $maxAttempts attempts (${lastIo?.javaClass?.simpleName})")
        throw lastIo ?: java.io.IOException("$method failed")
    }

    /**
     * Single network attempt. Throws [VkApiError] subtypes for VK-level errors and
     * propagates I/O exceptions; returns the raw response body on success.
     */
    private suspend fun doNativeRequest(
        method: String,
        params: Map<String, String>,
        overrideToken: String?
    ): String? = withContext(Dispatchers.IO) {
        val token = overrideToken ?: userSession.getToken()
        // K-04 / invariant 5: the request travels as POST + FormBody and the
        // URL carries NO query string — `access_token`/`sig` can never leak
        // through a logged or echoed URL. The signed bytes are unchanged:
        // `sig` is computed over the raw params (sorted by key) before it is
        // added, exactly as when they rode in the query string.
        // Same device_id provider feeds the OAuth login, the refresh path,
        // and every API call — VK's anti-bot fingerprints the triple and
        // invalidates tokens that don't keep them consistent.
        val formPairs = VkApiRequest.formParams(
            method = method,
            params = params,
            token = token,
            apiVersion = API_VERSION,
            deviceId = deviceIdProvider.get(),
            clientId = VK_OFFICIAL_CLIENT_ID,
            clientSecret = VK_OFFICIAL_CLIENT_SECRET
        )
        val formBuilder = FormBody.Builder()
        for ((k, v) in formPairs) formBuilder.add(k, v)

        val request = Request.Builder()
            .url(VkApiRequest.endpoint(API_BASE_URL, method))
            .post(formBuilder.build())
            .header("User-Agent", userAgentProvider.userAgent())
            .header("Accept", "application/json")
            .header("X-VK-Android-Client", "new")
            // The official app's global interceptor (`xsna/tx50.java`) adds
            // this on every API call. Missing it makes responses noticeably
            // slower and contributes to the "looks-like-a-bot" score.
            .header("X-Get-Processing-Time", "1")
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w("MusicRepositoryImpl", "VK API $method returned HTTP ${response.code}")
                // 5xx and 429 are transient — surface as IOException so the
                // outer retry wrapper actually retries instead of swallowing
                // the failure into a silent null.
                if (response.code in 500..599 || response.code == 429) {
                    throw java.io.IOException("VK API transient HTTP ${response.code} for $method")
                }
                return@withContext null
            }
            val body = response.body?.string() ?: return@withContext null

            val errorPeek = try { gson.fromJson(body, VkErrorEnvelope::class.java) } catch (_: Exception) { null }
            val err = errorPeek?.error
            if (err != null) {
                when (err.error_code) {
                    14 -> throw VkApiError.Captcha(err.captcha_img.orEmpty(), err.captcha_sid.orEmpty())
                    5  -> throw VkApiError.TokenInvalid(err.error_msg.orEmpty())
                    else -> throw VkApiError.Other(err.error_code, err.error_msg.orEmpty())
                }
            }
            body
        }
    }

    /**
     * K-05 / FIX-07: `users.get` already tells us WHO the token belongs to; the
     * old `Boolean` threw that away and the caller fell back to the previous
     * session's id. Parsing reuses [UsersGetResponse] — the same shape the
     * library path reads — so no second request and no new model.
     */
    override suspend fun verifyToken(token: String): String? {
        val cleanToken = TokenInputParser.parse(token).accessToken
        if (cleanToken.isBlank()) return null
        return try {
            val response = performNativeRequest(
                "users.get",
                emptyMap(),
                overrideToken = cleanToken
            ) ?: return null
            val envelope = gson.fromJson(response, VkApiEnvelope::class.java)
            if (envelope?.error != null || envelope?.response == null) return null
            val rawId = gson.fromJson(response, UsersGetResponse::class.java)
                ?.response?.firstOrNull()?.id
            val owner = SessionTokens.normalizeUserId(rawId ?: 0L)
            if (owner.isNullOrBlank()) {
                appLogger.w(TAG, "verifyToken: users.get answered without an owner id")
                return null
            }
            owner
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "verifyToken failed: ${e.message}")
            null
        }
    }

    override suspend fun getRecommendations(count: Int): List<TrackObject> {
        val responseBody = performNativeRequest("audio.getRecommendations", mapOf(
            "count" to count.toString(),
            "shuffle" to "1"
        )) ?: return emptyList()

        return try {
            val response = gson.fromJson(responseBody, VkAudioApiResponse::class.java)
            val items = response?.response?.items
                ?.filter { it.url.isNullOrBlank().not() }
                .orEmpty()
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            if (entities.isNotEmpty()) trackDao.upsertAllFromNetwork(entities)
            enrichWithCustomCovers(items.map { it.toTrackObject() })
        } catch (e: Exception) {
            Log.e("MusicRepositoryImpl", "getRecommendations parse error", e)
            emptyList()
        }
    }

    override suspend fun searchTracks(query: String): List<TrackObject> {
        val responseBody = performNativeRequest("audio.search", mapOf(
            "q" to query,
            "count" to "50"
        )) ?: return emptyList()

        return try {
            val response = gson.fromJson(responseBody, VkAudioApiResponse::class.java)
            val items = response?.response?.items
                ?.filter { it.url.isNullOrBlank().not() }
                .orEmpty()
            // Persist so playback can find streamUrl/coverUrl later if user navigates away.
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            if (entities.isNotEmpty()) trackDao.upsertAllFromNetwork(entities)
            enrichWithCustomCovers(items.map { it.toTrackObject() })
        } catch (e: Exception) {
            Log.e("MusicRepositoryImpl", "searchTracks parse error", e)
            emptyList()
        }
    }

    override suspend fun getTrackById(trackId: String): TrackObject? {
        return trackDao.getTrackById(trackId)?.toTrackObject()
    }

    override suspend fun getStreamUrl(trackId: String): String {
        // INVARIANT 3: local: tracks never touch the VK API. Return the stored
        // file:// path from Room instead of calling audio.getById with a
        // local-id (which would error, then the caller would treat it as
        // unavailable). Their bytes are on disk; their streamUrl is the path.
        if (trackId.startsWith("local:")) {
            return trackDao.getTrackById(trackId)?.streamUrl.orEmpty()
        }
        val responseBody = performNativeRequest("audio.getById", mapOf(
            "audios" to trackId
        )) ?: throw Exception("Failed to fetch stream URL")

        val response = gson.fromJson(responseBody, VkAudioByIdResponse::class.java)
        return response?.response?.firstOrNull()?.url
            ?: throw Exception("Stream URL not found")
    }

    override fun getSavedTracks(): Flow<List<TrackObject>> {
        // "Saved" === liked. Reads from the liked_tracks junction joined with
        // tracks metadata. Liking/unliking does NOT touch tracks (so cached
        // files survive an accidental tap on the heart).
        // flowOn: entity→domain mapping happens in the collector's context —
        // without it, viewModelScope.stateIn runs these loops on Main for
        // every table invalidation. Same reasoning on the observe* flows below.
        return likedTrackDao.observeLiked().map { entities ->
            entities.map { it.toTrackObject() }
        }.flowOn(Dispatchers.Default)
    }

    override suspend fun saveTrack(track: TrackObject) {
        // Write metadata to tracks (so the liked join can find name/artist),
        // then add to liked junction. Both writes preserve cache state on
        // upsert because [TrackDao.upsertFromNetwork] only touches network
        // fields.
        val id = track.id ?: return
        track.toTrackEntity()?.let { trackDao.upsertFromNetwork(it) }
        // Prepend, not append: a freshly-liked track belongs at the TOP of the
        // liked list. Writing min-1 touches one row instead of renumbering the
        // whole table the way a "shift everyone down by 1" would.
        val topPos = (likedTrackDao.minPosition() ?: 0) - 1
        likedTrackDao.insert(LikedTrackEntity(trackId = id, position = topPos))
    }

    override suspend fun deleteTrack(trackId: String) {
        // Unlike: remove ONLY the liked junction row.
        // Don't delete metadata, don't delete cached file. The track may still
        // exist in the user's library/playlist, and the user might re-like it
        // later. Cache deletion has its own button.
        likedTrackDao.remove(trackId)
    }

    override suspend fun isLiked(trackId: String): Boolean = likedTrackDao.isLiked(trackId)

    override suspend fun removeFromCache(trackId: String) {
        // Explicitly drops the cached data and clears isCached flag,
        // but keeps the track row + liked status untouched.
        val entity = trackDao.getTrackById(trackId) ?: return
        val path = entity.localFilePath

        // Evict from SimpleCache — this handles both HLS segment data and
        // progressive bytes written by DownloadManager. Without this step the
        // bytes stay on disk indefinitely even after the user taps "remove".
        withContext(Dispatchers.IO) {
            runCatching {
                val cache = MusicCacheManager.getCache(context)
                // Snapshot the spans before iterating — removeSpan modifies the
                // underlying set and iterating a live set would throw CME.
                val spans = cache.getCachedSpans(trackId).toList()
                for (span in spans) {
                    cache.removeSpan(span)
                }
            }
        }

        // Legacy flat-file path (pre-SimpleCache downloads stored in audio_cache/)
        // or new external-storage path (/sdcard/EMO/_audio/<id>.<ext>).
        if (!path.isNullOrBlank() && !path.startsWith("http") && !path.startsWith("cache://")) {
            runCatching { java.io.File(path).delete() }
        }
        trackDao.markUncached(trackId)
        appLogger.i(TAG, "removeFromCache: evicted $trackId from SimpleCache and cleared DB flag")
    }

    @Volatile
    private var cachedUserId: Pair<String, String>? = null
    private val userIdMutex = kotlinx.coroutines.sync.Mutex()

    override suspend fun getTracksByIds(ids: List<String>): List<TrackObject> {
        if (ids.isEmpty()) return emptyList()
        val byId = trackDao.getTracksByIds(ids).associateBy { it.id }
        return ids.mapNotNull { byId[it]?.toTrackObject() }
    }

    override suspend fun resetAuthState() {
        cachedUserId = null
        refreshCoordinator.reset()
        livenessProbeGate.reset()
    }

    override suspend fun clearAccountState() {
        resetAuthState()
        pendingPlaylistOpDao.deleteAll()
        libraryTrackDao.clearVkTracks()
        playlistTrackDao.deleteAll()
        playlistDao.deleteAll()
        synchronized(trackArtistsCache) { trackArtistsCache.clear() }
    }

    private suspend fun resolveUserId(): String? {
        val currentToken = userSession.getToken() ?: return null
        userSession.getUserId()?.let { stored ->
            cachedUserId = currentToken to stored
            return stored
        }
        cachedUserId?.takeIf { it.first == currentToken }?.let { return it.second }
        return userIdMutex.withLock {
            val lockedToken = userSession.getToken() ?: return@withLock null
            userSession.getUserId()?.let { stored ->
                cachedUserId = lockedToken to stored
                return@withLock stored
            }
            cachedUserId?.takeIf { it.first == lockedToken }?.let { return@withLock it.second }
            val body = performNativeRequest("users.get", emptyMap()) ?: return@withLock null
            try {
                val parsed = gson.fromJson(body, UsersGetResponse::class.java)
                val id = SessionTokens.normalizeUserId(parsed?.response?.firstOrNull()?.id ?: 0L)
                id?.also {
                    cachedUserId = lockedToken to it
                    userSession.updateUserIdIfTokenMatches(lockedToken, it)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MusicRepositoryImpl", "users.get parse error", e)
                null
            }
        }
    }

    override suspend fun getPlaylists(): List<Playlist> {
        val ownerId = resolveUserId()
        // No user id (e.g. token already dead): fall back to whatever's cached.
        // The Playlists tab still renders something instead of going blank.
        if (ownerId == null) {
            appLogger.w(TAG, "getPlaylists: no userId, returning cached snapshot")
            return getCachedPlaylists()
        }

        // Paged. A single `count=100` with no offset capped the tab at the 100
        // most recent playlists, and because the write below is a replaceAll,
        // every refresh then DELETED the tail from Room again — "плейлисты с
        // конца не догружаются даже при обновлении".
        val fetched = fetchPlaylistsPaged(mapOf("owner_id" to ownerId)) { params ->
            performNativeRequest("audio.getPlaylists", params)
        }
        if (fetched == null) {
            appLogger.w(TAG, "getPlaylists: network failed, returning cached snapshot")
            return getCachedPlaylists()
        }

        return try {
            val parsed = fetched.items.mapNotNull { item ->
                val title = item.title ?: return@mapNotNull null
                val itemId = item.id ?: return@mapNotNull null
                val itemOwnerId = item.owner_id ?: return@mapNotNull null
                // For OWN-list view we store the LOCAL ids (the user's copy):
                //   - `audio.get` and `audio.deletePlaylist` both work on the
                //     user's own (owner_id, playlist_id) pair, including for
                //     followed playlists where VK has given us a local copy.
                // The friend-list view uses a separate parser that DOES
                // resolve to original.owner_id (we have no local copy there).
                val cover = item.photo?.let { it.photo_300 ?: it.photo_135 }
                Playlist(
                    id = itemId.toString(),
                    name = title,
                    ownerId = itemOwnerId.toString(),
                    accessKey = item.access_key,
                    coverUrl = cover,
                    trackCount = item.count ?: 0
                )
            }

            if (parsed.isEmpty()) return parsed

            val now = System.currentTimeMillis()
            val rows = parsed.mapIndexed { index, p ->
                PlaylistEntity(
                    id = p.id,
                    name = p.name,
                    ownerId = p.ownerId,
                    accessKey = p.accessKey,
                    coverUrl = p.coverUrl,
                    trackCount = p.trackCount,
                    updatedAt = now,
                    position = index
                )
            }

            if (!fetched.complete) {
                // Paging died partway (network blip on page 2+). replaceAll here
                // would delete every playlist past the point we got to, which is
                // the exact damage we're fixing — so merge instead: new rows land,
                // nothing disappears. The next full refresh re-pins the order.
                playlistDao.upsertAll(rows)
                appLogger.w(TAG, "getPlaylists: partial snapshot (${rows.size}), merged without delete")
                return getCachedPlaylists()
            }

            // Skip the write when VK returned the exact snapshot we already
            // hold. The Playlists tab now refreshes on every open, and an
            // unconditional replaceAll would invalidate the `playlists`
            // table each time — re-emitting observePlaylists and recomposing
            // every TrackCard that holds the list — for no visible change.
            val cached = playlistDao.getAll()
            val unchanged = cached.size == parsed.size && cached.withIndex().all { (i, c) ->
                val p = parsed[i]
                c.id == p.id && c.name == p.name && c.ownerId == p.ownerId &&
                    c.accessKey == p.accessKey && c.coverUrl == p.coverUrl &&
                    c.trackCount == p.trackCount && c.position == i
            }
            if (!unchanged) {
                playlistDao.replaceAll(rows)
                appLogger.i(TAG, "getPlaylists: cached ${rows.size} playlists")
            }
            parsed
        } catch (e: Exception) {
            appLogger.e(TAG, "getPlaylists parse error", e)
            getCachedPlaylists()
        }
    }

    override fun observePlaylists(): Flow<List<Playlist>> {
        return playlistDao.observeAll().map { rows ->
            rows.map { it.toPlaylist() }
        }.flowOn(Dispatchers.Default)
    }

    override suspend fun getCachedPlaylists(): List<Playlist> {
        return playlistDao.getAll().map { it.toPlaylist() }
    }

    private fun PlaylistEntity.toPlaylist() = Playlist(
        id = id,
        name = name,
        ownerId = ownerId,
        accessKey = accessKey,
        coverUrl = coverUrl,
        trackCount = trackCount
    )

    override fun observeLibrary(): Flow<List<TrackObject>> {
        return libraryTrackDao.observeLibrary().map { entities ->
            entities.map { it.toTrackObject() }
        }.flowOn(Dispatchers.Default)
    }

    override suspend fun getCachedLibrary(): List<TrackObject> {
        return libraryTrackDao.getLibrarySync().map { it.toTrackObject() }
    }

    /**
     * Fetch an `audio.get` list across ALL pages.
     *
     * VK caps one response at [pageSize] items. The previous code sent a single
     * `count=200` with NO `offset`, so any library/playlist longer than that was
     * silently truncated — the "плейлисты не догружаются до конца" bug. Here we
     * loop on offset until VK's reported total is reached (or a short page tells
     * us it's the last), pausing briefly between pages so a big fetch doesn't
     * look like a burst to VK's anti-bot heuristics.
     *
     * The offset advances by the number of items VK actually RETURNED, not by
     * [pageSize]: VK clamps `count` per endpoint and drops filtered items, so
     * the two differ, and assuming they don't either skips items or (via the
     * old short-page break) cut the tail off entirely. See [PageCursor].
     *
     * Returns null ONLY when the FIRST page fails (network/auth) so callers can
     * keep their cached set. A failure on a later page returns what we already
     * have flagged `complete = false` — callers must then merge, never replace,
     * or the unfetched tail gets deleted from Room.
     */
    private suspend fun fetchAudioPaged(
        baseParams: Map<String, String>,
        pageSize: Int = 200,
        hardCap: Int = 10_000
    ): AudioFetch? {
        val all = mutableListOf<VkAudioItem>()
        var consumed = 0
        var total: Int? = null
        while (true) {
            val params = baseParams + mapOf(
                "count" to pageSize.toString(),
                "offset" to consumed.toString()
            )
            val body = performNativeRequest("audio.get", params)
                ?: return if (all.isEmpty()) null else AudioFetch(all, complete = false)
            val page = try {
                gson.fromJson(body, VkAudioApiResponse::class.java)?.response
            } catch (e: Exception) {
                Log.w("MusicRepositoryImpl", "fetchAudioPaged: parse error at offset=$consumed", e)
                return if (all.isEmpty()) null else AudioFetch(all, complete = false)
            }
            val items = page?.items.orEmpty()
            if (total == null) total = page?.count
            all += items
            consumed += items.size
            val more = PageCursor.shouldContinue(
                consumed = consumed,
                received = items.size,
                // Duplicates are legal inside a VK playlist, so every returned
                // item counts as progress here — an empty page is the stop.
                added = items.size,
                pageSize = pageSize,
                reportedTotal = total,
                hardCap = hardCap
            )
            if (!more) break
            delay(120)
        }
        val complete = PageCursor.sweepComplete(consumed, total, hardCap)
        if (!complete) {
            Log.w("MusicRepositoryImpl", "fetchAudioPaged: got ${all.size} of $total (capped at $hardCap)")
        }
        return AudioFetch(all, complete)
    }

    /** Result of a paged `audio.get` sweep. */
    private data class AudioFetch(
        val items: List<VkAudioItem>,
        /** False when a page failed midway or the cap hit — NOT authoritative for deletes. */
        val complete: Boolean
    )

    /** Result of a paged `audio.getPlaylists` sweep. */
    private data class PlaylistFetch(
        val items: List<VkPlaylistItem>,
        /** False when a page failed midway — callers must NOT treat it as authoritative. */
        val complete: Boolean
    )

    /**
     * Fetch `audio.getPlaylists` across ALL pages.
     *
     * The official client bounds this endpoint's `count` to 200 (see the
     * decompiled builder in `vk_decompiled/sources/xsna/cq4.java`) and offers
     * `offset`, so a single unpaged request can never see more than one page
     * of playlists. We page at 100 — the size this call has always used and
     * therefore the one we know the server accepts.
     *
     * [request] is injected so the friends-list variant can keep its own error
     * handling (VK error 15 = "audio hidden") instead of collapsing everything
     * into a null.
     *
     * Returns null only when the FIRST page fails, so callers can fall back to
     * their cached snapshot.
     */
    private suspend fun fetchPlaylistsPaged(
        baseParams: Map<String, String>,
        pageSize: Int = 100,
        hardCap: Int = 2_000,
        request: suspend (Map<String, String>) -> String?
    ): PlaylistFetch? {
        val all = mutableListOf<VkPlaylistItem>()
        val seen = HashSet<String>()
        var consumed = 0
        var total: Int? = null
        while (true) {
            val params = baseParams + mapOf(
                "count" to pageSize.toString(),
                "offset" to consumed.toString()
            )
            val body = request(params)
                ?: return if (all.isEmpty()) null else PlaylistFetch(all, complete = false)
            val page = try {
                gson.fromJson(body, VkPlaylistsResponse::class.java)?.response
            } catch (e: Exception) {
                appLogger.e(TAG, "fetchPlaylistsPaged: parse error at offset=$consumed", e)
                return if (all.isEmpty()) null else PlaylistFetch(all, complete = false)
            }
            val items = page?.items.orEmpty()
            if (total == null) total = page?.count
            // De-dupe by identity: a playlist can't legitimately repeat, so a
            // repeated id means the server ignored our offset — that's the
            // signal PageCursor uses to stop instead of spinning to hardCap.
            var added = 0
            for (item in items) {
                if (seen.add("${item.owner_id}_${item.id}")) {
                    all += item
                    added++
                }
            }
            consumed += items.size
            val more = PageCursor.shouldContinue(
                consumed = consumed,
                received = items.size,
                added = added,
                pageSize = pageSize,
                reportedTotal = total,
                hardCap = hardCap
            )
            if (!more) break
            delay(120)
        }
        val reported = total
        val complete = reported == null || all.size >= reported
        if (!complete) {
            appLogger.w(TAG, "fetchPlaylistsPaged: got ${all.size} of $reported (stopped early)")
        } else {
            appLogger.i(TAG, "fetchPlaylistsPaged: ${all.size} playlists (total=$reported)")
        }
        return PlaylistFetch(all, complete)
    }

    override suspend fun refreshLibrary(): Boolean {
        val ownerId = resolveUserId() ?: return false
        val fetched = fetchAudioPaged(mapOf("owner_id" to ownerId)) ?: return false

        return try {
            // Keep tracks even when `url` is blank — those are tracks that VK
            // has blocked for the user's current region/VPN/IP. Dropping them
            // here made the row disappear from the library entirely; instead
            // we want the UI to keep showing them with a "Недоступно" badge
            // so the user can see WHAT was lost and (after toggling VPN /
            // refreshing) recover them automatically. The streamUrl ends up
            // as "" in Room → TrackCard's isUnavailable computation lights up.
            val items = fetched.items
            if (items.isEmpty()) {
                // Don't blow away the cached library on a transient empty response.
                Log.w("MusicRepositoryImpl", "refreshLibrary: empty response, keeping cached set")
                return true
            }
            Log.i("MusicRepositoryImpl", "refreshLibrary: fetched ${items.size} tracks (paged, complete=${fetched.complete})")
            // Upsert tracks (preserves cache state), then atomically rewrite the
            // library set. `local:` imports are kept (VK never lists them), and a
            // partial sweep deletes nothing — the unfetched tail stays as it was.
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            trackDao.upsertAllFromNetwork(entities)
            libraryTrackDao.mergeLibraryFromVk(entities.map { it.id }, vkComplete = fetched.complete)
            // false = "not a full refresh": the caller keeps treating Room's set
            // as possibly stale, same as a network failure.
            fetched.complete
        } catch (e: Exception) {
            Log.e("MusicRepositoryImpl", "refreshLibrary parse error", e)
            false
        }
    }

    override fun observePlaylistTracks(playlistId: String): Flow<List<TrackObject>> {
        return playlistTrackDao.getTracksForPlaylistFlow(playlistId).map { entities ->
            entities.map { it.toTrackObject() }
        }.flowOn(Dispatchers.Default)
    }

    override suspend fun refreshPlaylistTracks(playlist: Playlist): Boolean {
        val params = mutableMapOf(
            "owner_id" to playlist.ownerId,
            "album_id" to playlist.id
        )
        playlist.accessKey?.let { params["access_key"] = it }
        // Paged: playlists longer than one page were previously cut off at 200.
        val fetched = fetchAudioPaged(params) ?: return false
        val items = fetched.items

        return try {
            // Keep VK-blocked tracks (url=null) — UI surfaces them with a
            // "Недоступно" badge so the user knows what's region-blocked
            // instead of silently losing them from the playlist view.
            if (items.isEmpty()) {
                Log.w("MusicRepositoryImpl", "refreshPlaylistTracks ${playlist.id}: empty, keeping cached set")
                return true
            }
            Log.i("MusicRepositoryImpl", "refreshPlaylistTracks ${playlist.id}: fetched ${items.size} tracks (paged)")
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            // Refresh metadata (streamUrl/cover) so re-available tracks lose
            // their "Недоступно" badge — this never touches the junction table.
            trackDao.upsertAllFromNetwork(entities)

            val vkIds = entities.map { it.id }
            val vkIdSet = vkIds.toHashSet()
            val existing = playlistTrackDao.getTracksForPlaylistSync(playlist.id).map { it.id }
            val existingSet = existing.toHashSet()
            val isOwn = playlist.ownerId == userSession.getUserId()

            // A partial sweep can't say which tracks VK removed, so the own-
            // playlist sync below would drop (and reorder) the unfetched tail.
            // Fall through to the append-only branch instead: new tracks land,
            // nothing disappears; the next full sweep re-syncs membership.
            if (isOwn && fetched.complete) {
                // Own playlist: VK is authoritative for MEMBERSHIP, but the
                // user's local reorder must survive a swipe-refresh. Keep the
                // existing order for tracks VK still has, drop tracks VK
                // removed, append genuinely-new VK tracks at the end.
                // VK can't know about two kinds of member, so their absence
                // from the fetch is NOT a removal: `local:` tracks (never sent
                // to VK, invariant 3) and adds still queued offline in
                // pending_playlist_ops. Dropping either here silently deleted
                // the user's own additions on the next refresh. No runCatching:
                // if the queue can't be read, the outer catch skips the rewrite
                // rather than dropping adds we couldn't see.
                val pendingAddIds = pendingPlaylistOpDao.getAll()
                    .filter { it.op == PendingPlaylistOpEntity.OP_ADD && it.playlistId == playlist.id }
                    .mapTo(HashSet()) { it.trackId }
                val kept = existing.filter {
                    it in vkIdSet || LibraryMerge.isLocalId(it) || it in pendingAddIds
                }
                val appended = vkIds.filter { it !in existingSet }
                val finalOrder = kept + appended
                val rows = finalOrder.mapIndexed { idx, id ->
                    PlaylistTrackEntity(playlistId = playlist.id, trackId = id, position = idx)
                }
                // Atomic delete+insert so a kill between them can't blank the playlist.
                playlistTrackDao.replaceTracksForPlaylist(playlist.id, rows)
            } else {
                // Foreign/followed playlist is a personal copy: NEVER remove
                // (local removals are intentional and the reset button is the
                // only destructive path). Append genuinely-new VK tracks only.
                // Also the safe path for an own playlist whose sweep was partial.
                val newIds = vkIds.filter { it !in existingSet }
                if (newIds.isNotEmpty()) {
                    val base = existing.size
                    val rows = newIds.mapIndexed { idx, id ->
                        PlaylistTrackEntity(playlistId = playlist.id, trackId = id, position = base + idx)
                    }
                    playlistTrackDao.insertAll(rows)
                }
            }
            true
        } catch (e: Exception) {
            Log.e("MusicRepositoryImpl", "refreshPlaylistTracks parse error", e)
            false
        }
    }

    override suspend fun resetForeignPlaylistFromVk(playlist: Playlist): PlaylistResetResult {
        val params = mutableMapOf(
            "owner_id" to playlist.ownerId,
            "album_id" to playlist.id
        )
        playlist.accessKey?.let { params["access_key"] = it }
        // Paged — a reset must restore the WHOLE playlist, not just page 1.
        val fetched = fetchAudioPaged(params)
            ?: return PlaylistResetResult.Failure
        // The reset REPLACES the local copy, so a partial sweep would write a
        // truncated playlist. Report failure and leave the local copy alone.
        if (!fetched.complete) {
            appLogger.w(TAG, "resetForeignPlaylistFromVk ${playlist.id}: partial fetch (${fetched.items.size}), not resetting")
            return PlaylistResetResult.Failure
        }
        val items = fetched.items
        return try {
            // Empty response → do NOT wipe; the user keeps their local copy and
            // the UI tells them VK returned nothing (likely offline/expired).
            if (items.isEmpty()) return PlaylistResetResult.EmptyFromVk
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            trackDao.upsertAllFromNetwork(entities)
            val rows = entities.mapIndexed { idx, e ->
                PlaylistTrackEntity(playlistId = playlist.id, trackId = e.id, position = idx)
            }
            // Atomic delete+insert so a kill between them can't blank the playlist.
            playlistTrackDao.replaceTracksForPlaylist(playlist.id, rows)
            // Local removals decremented the counter; the reset just restored
            // the full VK content, so re-pin the counter to the real size.
            playlistDao.setTrackCount(playlist.id, entities.size)
            PlaylistResetResult.Ok(entities.size)
        } catch (e: Exception) {
            Log.e("MusicRepositoryImpl", "resetForeignPlaylistFromVk parse error", e)
            PlaylistResetResult.Failure
        }
    }

    override suspend fun getPlaylistTracksById(playlistId: String): List<TrackObject> {
        // First try Room (works offline). Fall back to network if empty.
        val cached = playlistTrackDao.getTracksForPlaylistSync(playlistId).map { it.toTrackObject() }
        if (cached.isNotEmpty()) return cached
        // Use the persisted PlaylistEntity if we have one — it carries the
        // ownerId AND the access_key, both of which audio.get needs for
        // shared/foreign playlists. Falling back to current-user ownerId only
        // works for own playlists; without the cached row we'd silently
        // return [] for any playlist the user saved from another profile.
        val cachedEntity = playlistDao.getById(playlistId)
        val ownerId = cachedEntity?.ownerId ?: resolveUserId() ?: return emptyList()
        val playlist = Playlist(
            id = playlistId,
            name = cachedEntity?.name.orEmpty(),
            ownerId = ownerId,
            accessKey = cachedEntity?.accessKey,
            coverUrl = cachedEntity?.coverUrl,
            trackCount = cachedEntity?.trackCount ?: 0
        )
        refreshPlaylistTracks(playlist)
        return playlistTrackDao.getTracksForPlaylistSync(playlistId).map { it.toTrackObject() }
    }

    override suspend fun getLocalTracksForPlaylist(playlistId: String): List<TrackObject> {
        return playlistTrackDao.getTracksForPlaylistSync(playlistId).map { it.toTrackObject() }
    }

    override suspend fun addToMyMusic(track: TrackObject): Boolean {
        val compositeId = track.id ?: return false
        // Local tracks (imported from SAF) never round-trip to VK — they live
        // in our Room library only. Just ensure the row exists and add to lib.
        if (compositeId.startsWith("local:")) {
            track.toTrackEntity()?.let { trackDao.upsertFromNetwork(it) }
            val existing = libraryTrackDao.getLibrarySync()
            if (existing.none { it.id == compositeId }) {
                libraryTrackDao.insertAll(
                    listOf(
                        com.katplus.app.data.local.entity.LibraryTrackEntity(
                            trackId = compositeId,
                            position = existing.size
                        )
                    )
                )
            }
            return true
        }
        val parts = compositeId.split("_", limit = 2)
        if (parts.size != 2) {
            appLogger.w(TAG, "addToMyMusic: unexpected id format '$compositeId'")
            return false
        }
        val ownerId = parts[0]
        val audioId = parts[1]
        val params = mutableMapOf("owner_id" to ownerId, "audio_id" to audioId)
        return try {
            val body = performNativeRequestOrThrow("audio.add", params)
            if (body == null) {
                appLogger.w(TAG, "addToMyMusic: null response for $compositeId")
                false
            } else {
                appLogger.i(TAG, "addToMyMusic: ok for $compositeId")
                true
            }
        } catch (e: VkApiError.Other) {
            if (e.code == 15) {
                appLogger.i(TAG, "addToMyMusic: already in library ($compositeId), treating as success")
                true
            } else {
                appLogger.e(TAG, "addToMyMusic: VK error ${e.code} for $compositeId", e)
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.e(TAG, "addToMyMusic: failed for $compositeId", e)
            false
        }
    }

    override suspend fun removeFromMyMusic(track: TrackObject): Boolean {
        val compositeId = track.id ?: return false
        // Local tracks: delete the local file, drop from Room. Never touch VK.
        if (compositeId.startsWith("local:")) {
            val entity = trackDao.getTrackById(compositeId)
            val path = entity?.localFilePath
            if (!path.isNullOrBlank() && !path.startsWith("http") && !path.startsWith("cache://")) {
                runCatching { java.io.File(path).delete() }
            }
            libraryTrackDao.removeById(compositeId)
            likedTrackDao.remove(compositeId)
            trackDao.deleteTrackById(compositeId)
            appLogger.i(TAG, "removeFromMyMusic(local): removed $compositeId")
            return true
        }
        val parts = compositeId.split("_", limit = 2)
        if (parts.size != 2) {
            appLogger.w(TAG, "removeFromMyMusic: unexpected id format '$compositeId'")
            return false
        }
        val ownerId = parts[0]
        val audioId = parts[1]
        val params = mapOf("owner_id" to ownerId, "audio_id" to audioId)
        return try {
            val body = performNativeRequest("audio.delete", params)
            val ok = body != null && (body.contains("\"response\":1") || body.contains("\"response\": 1"))
            if (ok) {
                // Drop only the library junction row so the UI updates without
                // a network re-fetch. The `tracks` row must stay: Liked and
                // playlists JOIN on it (deleting it made the track vanish from
                // Liked too), and it holds localFilePath — without it the
                // downloaded file is orphaned on disk with nothing pointing at it.
                libraryTrackDao.removeById(compositeId)
                appLogger.i(TAG, "removeFromMyMusic: ok for $compositeId")
            } else {
                appLogger.w(TAG, "removeFromMyMusic: unexpected response body for $compositeId")
            }
            ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.e(TAG, "removeFromMyMusic: failed for $compositeId", e)
            false
        }
    }

    override suspend fun addTrackToPlaylist(track: TrackObject, playlist: Playlist): Boolean {
        val trackId = track.id ?: return false
        // Skip if already present — keeps the action idempotent for the user
        // and avoids a redundant VK round-trip. Checked against the junction
        // table directly (not the JOIN) so an orphaned junction row can't
        // slip through and double-bump the counter below.
        if (playlistTrackDao.containsTrack(playlist.id, trackId) > 0) {
            // Still ensure the `tracks` row exists: an orphaned junction row
            // (metadata scrubbed by an old repair pass) is invisible in the
            // playlist's JOIN, and short-circuiting here without re-upserting
            // would keep it invisible forever while every re-add "succeeds".
            track.toTrackEntity()?.let { trackDao.upsertFromNetwork(it) }
            appLogger.i(TAG, "addTrackToPlaylist: $trackId already in ${playlist.id}, skipping")
            return true
        }
        val nextPos = playlistTrackDao.getTracksForPlaylistSync(playlist.id).size
        val isLocal = trackId.startsWith("local:")
        val isOwn = playlist.ownerId == userSession.getUserId()

        // 1) LOCAL MIRROR FIRST — the add MUST succeed regardless of network.
        //    This is the priority: the user's action is honoured locally and the
        //    UI updates immediately; the VK round-trip below is best-effort and,
        //    when offline, is deferred to a pending queue that replays later.
        //    Ensure the track row exists too (local tracks were inserted by
        //    LocalTrackImporter; VK ones are cached by whatever screen added them).
        track.toTrackEntity()?.let { trackDao.upsertFromNetwork(it) }
        playlistTrackDao.insertAll(
            listOf(PlaylistTrackEntity(playlistId = playlist.id, trackId = trackId, position = nextPos))
        )
        // Keep the visible counter in step with the local content — VK's
        // snapshot won't include this add until the pending op is flushed.
        playlistDao.adjustTrackCount(playlist.id, +1)
        // Optional: drop a marked link in EMO/Плейлисты/<name>/ when the track is
        // a locally-cached file. Best-effort — failures here don't fail the add
        // (the Room row is the source of truth). Skip if the real file already
        // lives in this playlist folder (its home) so we never relink onto itself.
        runCatching {
            val cached = trackDao.getTrackById(trackId)
            val localPath = cached?.localFilePath
            if (esm.hasPermission() && cached != null && !localPath.isNullOrBlank() &&
                !localPath.startsWith("http") && !localPath.startsWith("cache://")) {
                val source = java.io.File(localPath.removePrefix("file://"))
                val pdir = esm.playlistDir(playlist.name)
                if (source.exists() && source.parentFile?.absolutePath != pdir.absolutePath) {
                    val name = "${com.katplus.app.data.storage.LibraryLayout.baseName(cached.artist, cached.title)}.${source.extension.ifBlank { "m4a" }}"
                    esm.linkOrFallback(source, pdir, name)
                }
            }
        }

        // 2) VK SYNC — only own VK playlists round-trip (VK forbids mutating a
        //    foreign playlist; those stay a personal local copy). On network
        //    failure, queue the op for replay when connectivity returns.
        if (!isLocal && isOwn) {
            // Any queued op for this (track, playlist) is now stale — this local
            // add is the latest intent. Drop BOTH a pending remove (which would
            // undo us) and any duplicate pending add, unconditionally, so the
            // queue never diverges from local state whether or not the sync below
            // succeeds online.
            pendingPlaylistOpDao.deleteMatching(trackId, playlist.id, PendingPlaylistOpEntity.OP_REMOVE)
            pendingPlaylistOpDao.deleteMatching(trackId, playlist.id, PendingPlaylistOpEntity.OP_ADD)
            if (!trySyncAddToPlaylist(trackId, playlist.id, playlist.ownerId)) {
                pendingPlaylistOpDao.insert(
                    PendingPlaylistOpEntity(
                        op = PendingPlaylistOpEntity.OP_ADD,
                        trackId = trackId,
                        playlistId = playlist.id,
                        ownerId = playlist.ownerId,
                        createdAt = System.currentTimeMillis()
                    )
                )
                appLogger.i(TAG, "addTrackToPlaylist: offline — queued VK add $trackId → ${playlist.id}")
            }
        }
        appLogger.i(TAG, "addTrackToPlaylist: $trackId added to ${playlist.id} at pos $nextPos")
        return true
    }

    override suspend fun removeTrackFromPlaylist(track: TrackObject, playlist: Playlist): Boolean {
        val trackId = track.id ?: return false
        val isLocal = trackId.startsWith("local:")
        val isOwn = playlist.ownerId == userSession.getUserId()

        // 1) LOCAL REMOVE FIRST — mirror the original: foreign/followed playlists
        //    only mutate the local copy; a "reset to original" button re-syncs.
        val removed = playlistTrackDao.deleteTrackFromPlaylist(playlist.id, trackId)
        if (removed > 0) playlistDao.adjustTrackCount(playlist.id, -removed)
        // Drop the EMO/Плейлисты/<name>/ symlink/m3u8 if present.
        runCatching {
            val cached = trackDao.getTrackById(trackId)
            val displayName = "${cached?.artist ?: track.artist} - ${cached?.title ?: track.title}"
            esm.removeCategoryLink(esm.playlistDir(playlist.name), displayName)
        }

        // 2) VK SYNC — defer on network failure.
        if (!isLocal && isOwn) {
            // Symmetric collapse: this local remove is the latest intent, so drop
            // any queued add (which would re-add it) and any duplicate remove.
            pendingPlaylistOpDao.deleteMatching(trackId, playlist.id, PendingPlaylistOpEntity.OP_ADD)
            pendingPlaylistOpDao.deleteMatching(trackId, playlist.id, PendingPlaylistOpEntity.OP_REMOVE)
            if (!trySyncRemoveFromPlaylist(trackId, playlist.id, playlist.ownerId)) {
                pendingPlaylistOpDao.insert(
                    PendingPlaylistOpEntity(
                        op = PendingPlaylistOpEntity.OP_REMOVE,
                        trackId = trackId,
                        playlistId = playlist.id,
                        ownerId = playlist.ownerId,
                        createdAt = System.currentTimeMillis()
                    )
                )
                appLogger.i(TAG, "removeTrackFromPlaylist: offline — queued VK remove $trackId → ${playlist.id}")
            }
        }
        appLogger.i(TAG, "removeTrackFromPlaylist: $trackId removed from ${playlist.id}")
        return true
    }

    /**
     * Push a single "add track to playlist" to VK.
     * @return true when VK gave a DEFINITIVE answer (confirmed, or a rejection
     *   we won't gain anything by retrying) — the pending op can be dropped.
     *   false to DEFER (offline / transient) — keep it queued and retry later.
     */
    private suspend fun trySyncAddToPlaylist(trackId: String, playlistId: String, ownerId: String): Boolean {
        // VK API uses camelCase method names; the snake_case `audio.add_to_playlist`
        // does not exist. audio_ids is "<ownerId>_<audioId>", same shape as track.id.
        val params = mapOf("audio_ids" to trackId, "playlist_id" to playlistId, "owner_id" to ownerId)
        return try {
            val body = performNativeRequestOrThrow("audio.addToPlaylist", params)
            if (body == null) {
                // null = token refresh failed; treat as transient, retry later.
                appLogger.w(TAG, "syncAdd: null body for $trackId → $playlistId (will retry)")
                false
            } else true
        } catch (e: VkApiError.Other) {
            // 15 = already in playlist → idempotent success. Any other VK-level
            // rejection is definitive; retrying won't help, so drop the op (the
            // local row stays — the user's intent is preserved on-device).
            if (e.code == 15) appLogger.i(TAG, "syncAdd: $trackId already in playlist (15)")
            else appLogger.w(TAG, "syncAdd: VK rejected $trackId (code=${e.code}); dropping op")
            true
        } catch (e: VkApiError) {
            appLogger.w(TAG, "syncAdd: VK error for $trackId (${e.message}); dropping op")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "syncAdd: network failure for $trackId (${e.message}); will retry")
            false
        }
    }

    /** Mirror of [trySyncAddToPlaylist] for removal. Same true/false contract. */
    private suspend fun trySyncRemoveFromPlaylist(trackId: String, playlistId: String, ownerId: String): Boolean {
        val params = mapOf("audio_ids" to trackId, "playlist_id" to playlistId, "owner_id" to ownerId)
        return try {
            val body = performNativeRequestOrThrow("audio.removeFromPlaylist", params)
            if (body == null) {
                appLogger.w(TAG, "syncRemove: null body for $trackId -> $playlistId (will retry)")
                false
            } else true
        } catch (e: VkApiError.Other) {
            // 15 usually means "not in playlist" — idempotent success either way.
            if (e.code != 15) appLogger.w(TAG, "syncRemove: VK rejected $trackId (code=${e.code}); dropping op")
            true
        } catch (e: VkApiError) {
            appLogger.w(TAG, "syncRemove: VK error for $trackId (${e.message}); dropping op")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "syncRemove: network failure for $trackId (${e.message}); will retry")
            false
        }
    }

    @Volatile private var flushingPendingOps = false

    override suspend fun flushPendingPlaylistOps() {
        // Foreground transitions can fire back-to-back; a single in-flight replay
        // is enough (deleteById + VK add/remove are idempotent, but overlapping
        // runs would waste requests).
        if (flushingPendingOps) return
        flushingPendingOps = true
        try {
            flushPendingPlaylistOpsInner()
        } finally {
            flushingPendingOps = false
        }
    }

    private suspend fun flushPendingPlaylistOpsInner() {
        val ops = try {
            pendingPlaylistOpDao.getAll()
        } catch (e: Exception) {
            appLogger.w(TAG, "flushPendingPlaylistOps: read failed: ${e.message}")
            return
        }
        if (ops.isEmpty()) return
        appLogger.i(TAG, "flushPendingPlaylistOps: replaying ${ops.size} queued op(s)")
        var done = 0
        for (op in ops) {
            val handled = when (op.op) {
                PendingPlaylistOpEntity.OP_ADD -> trySyncAddToPlaylist(op.trackId, op.playlistId, op.ownerId)
                PendingPlaylistOpEntity.OP_REMOVE -> trySyncRemoveFromPlaylist(op.trackId, op.playlistId, op.ownerId)
                else -> true // unknown op — drop it
            }
            if (handled) {
                runCatching { pendingPlaylistOpDao.deleteById(op.id) }
                done++
            } else {
                // Still offline — stop; the rest stay queued for the next flush.
                appLogger.i(TAG, "flushPendingPlaylistOps: still offline after $done, stopping")
                break
            }
        }
    }

    override suspend fun setCustomCover(track: TrackObject, source: android.net.Uri): Boolean {
        val trackId = track.id ?: return false
        val savedPath = esm.saveCustomCover(trackId, source) ?: run {
            appLogger.w(TAG, "setCustomCover: failed to save image for $trackId")
            return false
        }
        return try {
            // Ensure a row exists (e.g. a friend's track not yet in `tracks`)
            // before stamping the cover path, else the UPDATE no-ops silently.
            track.toTrackEntity()?.let { trackDao.insertIfAbsent(it) }
            trackDao.setCustomCover(trackId, savedPath)
            // Only now that Room durably points at the new file do we delete the
            // old versions. If the DAO write above had failed, the previous
            // cover (file + Room path) stays intact — no broken tile.
            esm.pruneOldCoversExcept(trackId, savedPath)
            appLogger.i(TAG, "setCustomCover: $trackId -> $savedPath")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { java.io.File(savedPath).delete() }
            throw e
        } catch (e: Exception) {
            // DAO write failed — delete ONLY the new file we just wrote (passing
            // it as keepPath=null target via name match) so we don't leak it,
            // while leaving any previous cover untouched.
            appLogger.w(TAG, "setCustomCover: DAO update failed, rolling back new file", e)
            runCatching { java.io.File(savedPath).delete() }
            false
        }
    }

    override suspend fun clearCustomCover(track: TrackObject): Boolean {
        val trackId = track.id ?: return false
        // Update Room FIRST (user-visible state of record): if the file delete
        // later fails the worst case is a leftover file, not a Room row pointing
        // at a deleted path (which would render a broken tile every frame).
        trackDao.setCustomCover(trackId, null)
        esm.deleteCustomCover(trackId)
        appLogger.i(TAG, "clearCustomCover: $trackId")
        return true
    }

    private fun TrackObject.toTrackEntity(): TrackEntity? {
        val trackId = id ?: return null
        return TrackEntity(
            id = trackId,
            title = title ?: "Unknown Title",
            artist = artist ?: "Unknown Artist",
            duration = duration ?: 0L,
            coverUrl = coverUrl ?: "",
            streamUrl = streamUrl ?: ""
        )
    }

    /**
     * Overlay locally-stored custom covers onto network-mapped results. The VK
     * item mapper can't know about EMO/_covers, so search / recommendations /
     * friend-playlist results would otherwise show the VK cover even when the
     * user has set their own. Preserves the incoming order.
     */
    private suspend fun enrichWithCustomCovers(objs: List<TrackObject>): List<TrackObject> {
        val ids = objs.mapNotNull { it.id }
        if (ids.isEmpty()) return objs
        val byId = try {
            trackDao.getCustomCoversByIds(ids).associate { it.id to it.customCoverPath }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "enrichWithCustomCovers lookup failed: ${e.message}")
            return objs
        }
        if (byId.isEmpty()) return objs
        return objs.map { o ->
            val custom = o.id?.let { byId[it] }
            if (custom != null) o.copy(customCoverPath = custom) else o
        }
    }

    private fun TrackEntity.toTrackObject() = TrackObject(
        id = id,
        title = title,
        artist = artist,
        duration = duration,
        coverUrl = coverUrl,
        streamUrl = streamUrl,
        customCoverPath = customCoverPath
    )

    private data class VkApiEnvelope(
        val response: com.google.gson.JsonElement?,
        val error: com.google.gson.JsonElement?
    )

    private data class VkPlaylistsResponse(val response: VkPlaylistsData?)
    /** `audio.createPlaylist` answers with ONE playlist object, not a page. */
    private data class VkCreatePlaylistResponse(val response: VkPlaylistItem?)
    // `count` is the TOTAL number of playlists the owner has, not the page
    // size — it's what tells the pager whether a short page is really the end.
    private data class VkPlaylistsData(val count: Int?, val items: List<VkPlaylistItem>?)
    private data class VkPlaylistItem(
        val id: Long?,
        val owner_id: Long?,
        val title: String?,
        val count: Int?,
        val access_key: String?,
        val photo: VkAudioThumb?,
        val original: VkOriginalRef?
    )
    private data class VkOriginalRef(
        val playlist_id: Long?,
        val owner_id: Long?,
        val access_key: String?
    )

    private data class VkAudioApiResponse(val response: VkAudioListData?)
    private data class VkAudioListData(val count: Int?, val items: List<VkAudioItem>?)
    private data class VkAudioByIdResponse(val response: List<VkAudioItem>?)

    private data class VkAudioItem(
        val id: Long?,
        val owner_id: Long?,
        val artist: String?,
        val title: String?,
        val duration: Long?,
        val url: String?,
        val album: VkAudioAlbum?
    ) {
        fun toTrackObject(): TrackObject = TrackObject(
            id = "${owner_id}_${id}",
            title = title,
            artist = artist,
            duration = (duration ?: 0L) * 1000,
            coverUrl = album?.thumb?.let { it.photo_300 ?: it.photo_135 } ?: "",
            streamUrl = url
        )
    }

    private data class VkAudioAlbum(val thumb: VkAudioThumb?)
    private data class VkAudioThumb(val photo_135: String?, val photo_300: String?)

    private data class UsersGetResponse(val response: List<VkUser>?)
    private data class VkUser(val id: Long?)

    override suspend fun getFriends(count: Int): List<Friend> {
        val responseBody = performNativeRequest(
            "friends.get",
            mapOf(
                "fields" to "photo_100,first_name,last_name",
                "order" to "hints",
                "count" to count.toString()
            )
        ) ?: return emptyList()

        return try {
            val response = gson.fromJson(responseBody, VkFriendsResponse::class.java)
            response?.response?.items?.mapNotNull { item ->
                val id = item.id ?: return@mapNotNull null
                Friend(
                    id = id,
                    firstName = item.first_name.orEmpty(),
                    lastName = item.last_name.orEmpty(),
                    photoUrl = item.photo_100
                )
            } ?: emptyList()
        } catch (e: Exception) {
            appLogger.e(TAG, "getFriends parse error", e)
            emptyList()
        }
    }

    override suspend fun getFriendPlaylists(friendId: Long): FriendPlaylistsResult {
        val fetched = try {
            fetchPlaylistsPaged(mapOf("owner_id" to friendId.toString())) { params ->
                // Only the first page surfaces VK errors — privacy (15) and auth
                // failures decide the whole result. A later page failing degrades
                // to a partial list, which beats throwing away the pages we have.
                if (params["offset"] == "0") {
                    performNativeRequestOrThrow("audio.getPlaylists", params)
                } else {
                    runCatching { performNativeRequestOrThrow("audio.getPlaylists", params) }.getOrNull()
                }
            }
        } catch (e: VkApiError.Other) {
            if (e.code == 15) return FriendPlaylistsResult.PrivacyDenied
            appLogger.e(TAG, "getFriendPlaylists VK error ${e.code} for friend $friendId", e)
            return FriendPlaylistsResult.NetworkError
        } catch (e: Exception) {
            appLogger.e(TAG, "getFriendPlaylists I/O error for friend $friendId", e)
            return FriendPlaylistsResult.NetworkError
        } ?: return FriendPlaylistsResult.NetworkError

        return try {
            val playlists = fetched.items.mapNotNull { item ->
                val title = item.title ?: return@mapNotNull null
                val itemId = item.id ?: return@mapNotNull null
                val itemOwnerId = item.owner_id ?: return@mapNotNull null
                val origOwner = item.original?.owner_id ?: itemOwnerId
                val origId = item.original?.playlist_id ?: itemId
                val origKey = item.original?.access_key ?: item.access_key
                val cover = item.photo?.let { it.photo_300 ?: it.photo_135 }
                Playlist(
                    id = origId.toString(),
                    name = title,
                    ownerId = origOwner.toString(),
                    accessKey = origKey,
                    coverUrl = cover,
                    trackCount = item.count ?: 0
                )
            }
            FriendPlaylistsResult.Ok(playlists)
        } catch (e: Exception) {
            appLogger.e(TAG, "getFriendPlaylists parse error for friend $friendId", e)
            FriendPlaylistsResult.NetworkError
        }
    }

    override suspend fun getFriendPlaylistTracks(
        ownerId: Long,
        playlistId: String,
        accessKey: String?
    ): List<TrackObject> {
        val params = mutableMapOf(
            "owner_id" to ownerId.toString(),
            "album_id" to playlistId
        )
        accessKey?.let { params["access_key"] = it }
        // Paged — a friend's playlist can exceed one page too. A partial sweep
        // is still worth showing: this is a read-only view, nothing is deleted.
        val items = fetchAudioPaged(params)?.items ?: return emptyList()

        return try {
            // Keep VK-blocked tracks — UI shows "Недоступно" badge.
            val entities = items.mapNotNull { it.toTrackObject().toTrackEntity() }
            if (entities.isNotEmpty()) trackDao.upsertAllFromNetwork(entities)
            enrichWithCustomCovers(items.map { it.toTrackObject() })
        } catch (e: Exception) {
            appLogger.e(TAG, "getFriendPlaylistTracks parse error for owner $ownerId / playlist $playlistId", e)
            emptyList()
        }
    }

    override suspend fun followOrCopyPlaylist(
        ownerId: Long,
        playlistId: String,
        accessKey: String?,
        tracks: List<TrackObject>
    ): FollowPlaylistResult {
        // Primary: audio.followPlaylist
        val followParams = mutableMapOf(
            "owner_id" to ownerId.toString(),
            "playlist_id" to playlistId
        )
        accessKey?.let { followParams["access_key"] = it }

        val followed = try {
            val body = performNativeRequestOrThrow("audio.followPlaylist", followParams)
            body != null
        } catch (e: VkApiError.Other) {
            appLogger.w(TAG, "audio.followPlaylist rejected (code=${e.code}), falling back to track-copy for playlist $playlistId")
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "audio.followPlaylist failed, falling back to track-copy for playlist $playlistId", e)
            false
        }

        if (followed) {
            appLogger.i(TAG, "followOrCopyPlaylist: followed playlist $playlistId from owner $ownerId")
            return FollowPlaylistResult.Followed
        }

        // Fallback: iterate tracks and audio.add each one
        var added = 0
        for (track in tracks) {
            val ok = try { addToMyMusic(track) } catch (_: Exception) { false }
            if (ok) added++
        }
        appLogger.i(TAG, "followOrCopyPlaylist: copied $added/${tracks.size} tracks for playlist $playlistId")
        return if (added > 0 || tracks.isEmpty()) {
            FollowPlaylistResult.CopiedTracks(added, tracks.size)
        } else {
            FollowPlaylistResult.Failed
        }
    }

    override suspend fun reorderLiked(newOrder: List<String>) {
        // Liked tracks are a local-only set — VK doesn't expose a reorder RPC
        // for the user's liked set, so we just rewrite the `position` column.
        likedTrackDao.reorderAll(newOrder)
        appLogger.i(TAG, "reorderLiked: wrote ${newOrder.size} positions")
    }

    override suspend fun reorderPlaylistTracks(playlistId: String, newOrder: List<String>) {
        playlistTrackDao.reorderInPlaylist(playlistId, newOrder)
        appLogger.i(TAG, "reorderPlaylistTracks ${playlistId}: wrote ${newOrder.size} positions")
    }

    override suspend fun reorderLibrary(newOrder: List<String>, movedTrackId: String?) {
        // 1) Local first so the UI reflects the new order instantly.
        libraryTrackDao.reorderAll(newOrder)
        appLogger.i(TAG, "reorderLibrary: local positions updated (${newOrder.size} rows)")

        val ownerId = resolveUserId() ?: run {
            appLogger.w(TAG, "reorderLibrary: no userId, skipping VK mirror")
            return
        }

        // Fast O(1) path: drag-reorder moves ONE track at a time, so one
        // `audio.reorder` call relative to its new VK neighbor suffices.
        if (movedTrackId != null) {
            val idx = newOrder.indexOf(movedTrackId)
            if (idx < 0 || !vkTrackId.matches(movedTrackId)) return
            val audioId = movedTrackId.substringAfter("_")
            val params = mutableMapOf("owner_id" to ownerId, "audio_id" to audioId)
            val prevVk = (idx - 1 downTo 0).firstNotNullOfOrNull { i ->
                newOrder[i].takeIf { vkTrackId.matches(it) }?.substringAfter("_")
            }
            if (prevVk != null) {
                params["after"] = prevVk
            } else {
                val nextVk = (idx + 1 until newOrder.size).firstNotNullOfOrNull { i ->
                    newOrder[i].takeIf { vkTrackId.matches(it) }?.substringAfter("_")
                } ?: return
                params["before"] = nextVk
            }
            try {
                performNativeRequest("audio.reorder", params)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                appLogger.w(TAG, "audio.reorder failed for $movedTrackId @ $idx", e)
            }
            return
        }

        // Legacy fallback when caller supplies only full ordering.
        var sent = 0
        var failed = 0
        for ((idx, compositeId) in newOrder.withIndex()) {
            val parts = compositeId.split("_", limit = 2)
            if (parts.size != 2) continue
            val audioId = parts[1]
            val params = mutableMapOf(
                "owner_id" to ownerId,
                "audio_id" to audioId
            )
            if (idx > 0) {
                val prevParts = newOrder[idx - 1].split("_", limit = 2)
                if (prevParts.size == 2) params["after"] = prevParts[1]
            } else if (newOrder.size > 1) {
                val nextParts = newOrder[1].split("_", limit = 2)
                if (nextParts.size == 2) params["before"] = nextParts[1]
            } else {
                continue
            }
            val ok = try {
                performNativeRequest("audio.reorder", params) != null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                appLogger.w(TAG, "audio.reorder failed for $compositeId @ $idx", e)
                false
            }
            if (ok) sent++ else failed++
            if (idx < newOrder.size - 1) delay(100)
        }
        appLogger.i(TAG, "reorderLibrary: VK mirror finished — $sent ok, $failed failed of ${newOrder.size}")
    }

    override suspend fun createPlaylist(title: String): Playlist? {
        val name = title.trim()
        if (name.isBlank()) return null
        val ownerId = resolveUserId() ?: run {
            appLogger.w(TAG, "createPlaylist: no userId — cannot create \"$name\"")
            return null
        }
        val body = try {
            performNativeRequest("audio.createPlaylist", mapOf("owner_id" to ownerId, "title" to name))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "audio.createPlaylist failed for \"$name\": ${e.message}")
            return null
        } ?: return null

        // Response is a single playlist object (same shape as one getPlaylists
        // item), not a list.
        val item = try {
            gson.fromJson(body, VkCreatePlaylistResponse::class.java)?.response
        } catch (e: Exception) {
            appLogger.e(TAG, "createPlaylist: parse error for \"$name\"", e)
            null
        }
        val newId = item?.id ?: run {
            appLogger.w(TAG, "createPlaylist: VK returned no playlist id for \"$name\"")
            return null
        }
        val playlist = Playlist(
            id = newId.toString(),
            name = item.title?.takeIf { it.isNotBlank() } ?: name,
            ownerId = (item.owner_id ?: ownerId.toLongOrNull())?.toString() ?: ownerId,
            accessKey = item.access_key,
            coverUrl = item.photo?.let { it.photo_300 ?: it.photo_135 },
            trackCount = item.count ?: 0
        )
        // Insert at the top of the cached list. `position` is only a sort key —
        // getPlaylists rewrites the whole table with server order on the next
        // refresh, so a negative value here just means "first until then".
        runCatching {
            val top = (playlistDao.getAll().minOfOrNull { it.position } ?: 0) - 1
            playlistDao.upsertAll(
                listOf(
                    PlaylistEntity(
                        id = playlist.id,
                        name = playlist.name,
                        ownerId = playlist.ownerId,
                        accessKey = playlist.accessKey,
                        coverUrl = playlist.coverUrl,
                        trackCount = playlist.trackCount,
                        updatedAt = System.currentTimeMillis(),
                        position = top
                    )
                )
            )
        }.onFailure { appLogger.w(TAG, "createPlaylist: local cache write failed: ${it.message}") }
        appLogger.i(TAG, "createPlaylist: created ${playlist.id} \"${playlist.name}\" for owner $ownerId")
        return playlist
    }

    override suspend fun deletePlaylist(ownerId: String, playlistId: String): Boolean {
        val params = mapOf(
            "owner_id" to ownerId,
            "playlist_id" to playlistId
        )
        val body = try {
            performNativeRequest("audio.deletePlaylist", params)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "audio.deletePlaylist failed for $ownerId/$playlistId: ${e.message}")
            return false
        } ?: return false

        // VK returns `{"response":1}` on success. Anything else (error envelope
        // already handled by performNativeRequest) → treat the empty body as a
        // soft failure.
        val ok = body.contains("\"response\":1") || body.contains("\"response\": 1")
        if (ok) {
            playlistDao.deleteByIds(listOf(playlistId))
            playlistTrackDao.deleteTracksForPlaylist(playlistId)
            appLogger.i(TAG, "deletePlaylist: removed $playlistId from owner $ownerId")
        }
        return ok
    }

    // ── Discovery: search tabs, artist page, similar tracks ──────────────────

    /**
     * `catalog.*` is the official client's section/block protocol and only
     * answers on newer API versions than the 5.131 the rest of the app pins.
     * Scoped to those calls so the long-standing `audio.*` parsing never sees
     * a new response shape.
     */
    private val CATALOG_API_VERSION = "5.199"

    /** VK's search pages stop yielding past ~1000 results; don't page into the void. */
    private val SEARCH_OFFSET_CAP = 1000

    private val vkTrackId = Regex("^-?\\d+_\\d+$")

    /**
     * Persist discovered tracks (so playback can resolve metadata after the
     * user navigates away — same reason [searchTracks] does it) and overlay
     * custom covers. A Room failure must not lose the list the user is looking at.
     */
    private suspend fun persistDiscovered(tracks: List<TrackObject>): List<TrackObject> {
        if (tracks.isEmpty()) return tracks
        val entities = tracks.mapNotNull { it.toTrackEntity() }
        try {
            if (entities.isNotEmpty()) trackDao.upsertAllFromNetwork(entities)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "persistDiscovered: upsert failed: ${e.message}")
        }
        return enrichWithCustomCovers(tracks)
    }

    private suspend fun catalogRequest(method: String, params: Map<String, String>): CatalogPage? {
        val body = performNativeRequest(method, params + mapOf("need_blocks" to "1", "v" to CATALOG_API_VERSION))
            ?: return null
        return VkCatalogParser.catalogPage(VkCatalogParser.response(body))
    }

    override suspend fun searchAll(query: String, sort: TrackSearchSort, performerOnly: Boolean): SearchBundle {
        val q = query.trim()
        if (q.isEmpty()) return SearchBundle(TrackPage(emptyList(), null), emptyList(), emptyList())
        // One catalog call feeds all three tabs. It is what the official app
        // runs for its search screen, so its track order is VK's own relevance
        // ranking — the thing plain audio.search visibly lacks.
        val catalog = catalogRequest("catalog.getAudioSearch", mapOf("query" to q))
        if (catalog == null) appLogger.w(TAG, "searchAll: catalog search unavailable, using audio.search")
        val artists = catalog?.blocks.orEmpty().flatMap { it.artists }.distinctBy { it.id }
        val playlists = catalog?.blocks.orEmpty().flatMap { it.playlists }.distinctBy { "${it.ownerId}_${it.id}" }
        val tracks = if (sort == TrackSearchSort.VK && !performerOnly) {
            catalogSearchTracks(catalog) ?: audioSearchPage(q, sort, performerOnly, 0)
        } else {
            audioSearchPage(q, sort, performerOnly, 0)
        }
        return SearchBundle(tracks, artists, playlists)
    }

    /**
     * The catalog's search overview only previews a handful of tracks; the
     * full ranked list sits behind the block's "Показать все" section. When
     * that section runs out (or isn't offered) paging continues with
     * audio.search — the VM de-duplicates, so the tail just adds depth.
     * Null when the catalog produced no tracks at all.
     */
    private suspend fun catalogSearchTracks(catalog: CatalogPage?): TrackPage? {
        val block = catalog?.blocks?.firstOrNull { it.tracks.isNotEmpty() } ?: return null
        val moreId = block.moreSectionId
        if (moreId != null) {
            val section = getCatalogSection(moreId, null)
            val sectionTracks = section?.blocks.orEmpty().flatMap { it.tracks }.playableOnly()
            if (sectionTracks.isNotEmpty()) {
                val next = section?.nextFrom?.let { SearchCursor.Catalog(moreId, it) } ?: SearchCursor.Offset(0)
                return TrackPage(sectionTracks, next)
            }
        }
        val preview = persistDiscovered(block.tracks.playableOnly())
        return if (preview.isEmpty()) null else TrackPage(preview, SearchCursor.Offset(0))
    }

    /** Search keeps dropping VK-blocked rows, as [searchTracks] always has. */
    private fun List<TrackObject>.playableOnly() = filter { !it.streamUrl.isNullOrBlank() }

    private suspend fun audioSearchPage(
        q: String,
        sort: TrackSearchSort,
        performerOnly: Boolean,
        offset: Int
    ): TrackPage {
        val params = mutableMapOf(
            "q" to q,
            "count" to "100",
            "offset" to offset.toString(),
            // Server-side typo correction, as the official search box does.
            "auto_complete" to "1"
        )
        sort.apiSort?.let { params["sort"] = it.toString() }
        if (performerOnly) params["performer_only"] = "1"
        val body = performNativeRequest("audio.search", params)
            ?: return TrackPage(emptyList(), SearchCursor.Offset(offset), failed = true)
        val response = VkCatalogParser.response(body)
        val raw = VkCatalogParser.items(response)
        val total = VkCatalogParser.total(response)
        // Advance by what VK RETURNED (blocked rows included), never by the
        // page size — see PageCursor for why the two differ.
        val consumed = offset + raw.size
        val more = raw.isNotEmpty() && (total == null || consumed < total) && consumed < SEARCH_OFFSET_CAP
        val tracks = raw.mapNotNull { VkCatalogParser.track(it) }.playableOnly()
        return TrackPage(persistDiscovered(tracks), if (more) SearchCursor.Offset(consumed) else null)
    }

    override suspend fun searchTracksMore(
        query: String,
        sort: TrackSearchSort,
        performerOnly: Boolean,
        cursor: SearchCursor
    ): TrackPage = when (cursor) {
        is SearchCursor.Offset -> audioSearchPage(query.trim(), sort, performerOnly, cursor.offset)
        is SearchCursor.Catalog -> {
            val section = getCatalogSection(cursor.sectionId, cursor.nextFrom)
            if (section == null) {
                // Hand back the audio.search cursor, not the catalog one: a
                // VK-level rejection of this section (expired next_from, API
                // change) repeats on every retry, so retrying the same cursor
                // would stall paging forever. The VM de-duplicates the overlap
                // with what the catalog already showed.
                TrackPage(emptyList(), SearchCursor.Offset(0), failed = true)
            } else {
                val next = section.nextFrom?.let { SearchCursor.Catalog(cursor.sectionId, it) }
                    ?: SearchCursor.Offset(0)
                TrackPage(section.blocks.flatMap { it.tracks }.playableOnly(), next)
            }
        }
    }

    override suspend fun searchArtists(query: String): List<VkArtist>? {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        // Null, not empty, on failure: the VM marks the tab loaded on any
        // non-null answer, so an empty list here would hide artists for this
        // query until the user retypes it.
        val body = performNativeRequest("audio.searchArtists", mapOf("q" to q, "count" to "50"))
            ?: return null
        return VkCatalogParser.items(VkCatalogParser.response(body))
            .mapNotNull { VkCatalogParser.artist(it) }
            .distinctBy { it.id }
    }

    override suspend fun searchPlaylists(query: String): List<Playlist>? {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        // Official albums first (what people usually mean), then user playlists.
        val out = mutableListOf<Playlist>()
        var anyOk = false
        for (method in listOf("audio.searchAlbums", "audio.searchPlaylists")) {
            val body = performNativeRequest(method, mapOf("q" to q, "count" to "50")) ?: continue
            anyOk = true
            VkCatalogParser.items(VkCatalogParser.response(body))
                .mapNotNullTo(out) { VkCatalogParser.playlist(it) }
        }
        // Null only when BOTH failed (offline): one method that VK keeps
        // rejecting for this token must not block the other's results forever.
        if (!anyOk) return null
        return out.distinctBy { "${it.ownerId}_${it.id}" }
    }

    override suspend fun getCatalogSection(sectionId: String, startFrom: String?): CatalogPage? {
        val params = mutableMapOf("section_id" to sectionId)
        startFrom?.let { params["start_from"] = it }
        val page = catalogRequest("catalog.getSection", params) ?: return null
        return page.copy(blocks = page.blocks.map { b ->
            if (b.tracks.isEmpty()) b else b.copy(tracks = persistDiscovered(b.tracks))
        })
    }

    override suspend fun getArtistPage(artistId: String): ArtistPage? {
        val body = performNativeRequest(
            "catalog.getAudioArtist",
            mapOf("artist_id" to artistId, "need_blocks" to "1", "v" to CATALOG_API_VERSION)
        )
        val response = body?.let { VkCatalogParser.response(it) }
        val catalog = VkCatalogParser.catalogPage(response)
        // The page's own artist shows up as a one-item "artists" block (the
        // banner); it belongs in the header, not in "similar artists".
        val blocks = catalog?.blocks.orEmpty()
            .map { b -> if (b.artists.isEmpty()) b else b.copy(artists = b.artists.filter { it.id != artistId }) }
            .filter { it.tracks.isNotEmpty() || it.playlists.isNotEmpty() || it.artists.isNotEmpty() }
            .map { b -> if (b.tracks.isEmpty()) b else b.copy(tracks = persistDiscovered(b.tracks)) }
        val artist = VkCatalogParser.artistFrom(response, artistId) ?: fetchArtistById(artistId)

        if (blocks.isNotEmpty()) {
            return ArtistPage(artist ?: VkArtist(artistId, catalog?.title.orEmpty(), null), blocks)
        }
        // Catalog unavailable (older token scope, API change): the legacy
        // per-artist methods still give tracks + albums, just without the
        // "appears on" / similar-artists blocks.
        appLogger.w(TAG, "getArtistPage: catalog empty for $artistId, using legacy methods")
        val tracks = getArtistTracks(artistId, 0)
        val albumsBody = performNativeRequest(
            "audio.getAlbumsByArtist",
            mapOf("artist_id" to artistId, "count" to "100")
        )
        val albums = albumsBody?.let { b ->
            VkCatalogParser.items(VkCatalogParser.response(b)).mapNotNull { VkCatalogParser.playlist(it) }
        }.orEmpty()
        val legacy = listOfNotNull(
            CatalogBlock(title = "Треки", tracks = tracks.tracks).takeIf { tracks.tracks.isNotEmpty() },
            CatalogBlock(title = "Альбомы", playlists = albums).takeIf { albums.isNotEmpty() }
        )
        // An empty page is only trustworthy when both legacy calls answered.
        // On a flaky network the artist header may still resolve while the
        // content calls fail; returning ArtistPage(artist, []) then would be
        // cached by the VM as a final, empty page with no retry.
        if (legacy.isEmpty() && (tracks.failed || albumsBody == null)) return null
        if (legacy.isEmpty() && artist == null) return null
        return ArtistPage(artist ?: VkArtist(artistId, "", null), legacy)
    }

    private suspend fun fetchArtistById(artistId: String): VkArtist? {
        val body = performNativeRequest("audio.getArtistById", mapOf("artist_id" to artistId)) ?: return null
        val response = VkCatalogParser.response(body)
        return response?.takeIf { it.isJsonObject }?.asJsonObject?.let { VkCatalogParser.artist(it) }
    }

    override suspend fun getArtistTracks(artistId: String, offset: Int): TrackPage {
        val body = performNativeRequest(
            "audio.getAudiosByArtist",
            mapOf("artist_id" to artistId, "count" to "100", "offset" to offset.toString())
        ) ?: return TrackPage(emptyList(), SearchCursor.Offset(offset), failed = true)
        val response = VkCatalogParser.response(body)
        val raw = VkCatalogParser.items(response)
        val total = VkCatalogParser.total(response)
        val consumed = offset + raw.size
        val more = raw.isNotEmpty() && (total == null || consumed < total) && consumed < 5_000
        // Blocked rows are kept here (like playlists): TrackCard badges them.
        val tracks = persistDiscovered(raw.mapNotNull { VkCatalogParser.track(it) })
        return TrackPage(tracks, if (more) SearchCursor.Offset(consumed) else null)
    }

    override suspend fun getSimilarTracks(track: TrackObject): List<TrackObject> {
        val id = track.id ?: return emptyList()
        // INVARIANT 3: local tracks have no VK identity to seed recommendations.
        if (!vkTrackId.matches(id)) return emptyList()
        val body = performNativeRequest(
            "audio.getRecommendations",
            mapOf("target_audio" to id, "count" to "100", "shuffle" to "0")
        ) ?: return emptyList()
        val tracks = VkCatalogParser.items(VkCatalogParser.response(body))
            .mapNotNull { VkCatalogParser.track(it) }
            .playableOnly()
            .filter { it.id != id }
            .distinctBy { it.id }
        return persistDiscovered(tracks)
    }

    /**
     * Artist credits per track id. A track's credits never change, and the menu
     * action is often repeated (open artist, back, open again), so a small
     * in-memory cache saves the audio.getById round-trip.
     */
    private val trackArtistsCache = object : LinkedHashMap<String, List<VkArtist>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<VkArtist>>?) = size > 200
    }

    override suspend fun getTrackArtists(track: TrackObject): List<VkArtist> {
        val id = track.id ?: return emptyList()
        if (!vkTrackId.matches(id)) return emptyList()
        synchronized(trackArtistsCache) { trackArtistsCache[id] }?.let { return it }
        val body = performNativeRequest("audio.getById", mapOf("audios" to id)) ?: return emptyList()
        val item = VkCatalogParser.items(VkCatalogParser.response(body)).firstOrNull() ?: return emptyList()
        val artists = VkCatalogParser.trackArtists(item)
        if (artists.isNotEmpty()) synchronized(trackArtistsCache) { trackArtistsCache[id] = artists }
        return artists
    }

    // ── Friends API response shapes ───────────────────────────────────────────

    private data class VkFriendsResponse(val response: VkFriendsData?)
    private data class VkFriendsData(val count: Int?, val items: List<VkFriendItem>?)
    private data class VkFriendItem(
        val id: Long?,
        val first_name: String?,
        val last_name: String?,
        val photo_100: String?
    )

    // VK error envelope — used only for CAPTCHA / token-invalid detection
    private data class VkErrorEnvelope(val error: VkError? = null)
    private data class VkError(
        val error_code: Int,
        val error_msg: String?,
        val captcha_sid: String? = null,
        val captcha_img: String? = null
    )
}
