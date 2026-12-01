package com.katplus.app.data.repository

import com.katplus.app.data.remote.model.Friend
import com.katplus.app.data.remote.model.TrackObject
import kotlinx.coroutines.flow.Flow

/** Outcome of a destructive "reset foreign playlist from VK" operation. */
sealed interface PlaylistResetResult {
    /** VK returned a non-empty set; local copy was replaced. [count] tracks restored. */
    data class Ok(val count: Int) : PlaylistResetResult
    /** VK responded but with no tracks — local copy left untouched (don't wipe). */
    object EmptyFromVk : PlaylistResetResult
    /** Network / parse failure — local copy left untouched. */
    object Failure : PlaylistResetResult
}

interface MusicRepository {
    /**
     * K-05 / FIX-07: validates [token] and returns the id of the account it
     * belongs to, or `null` when VK rejects it.
     *
     * It used to return `Boolean`, which forced the caller to supply a userId of
     * its own — and the only one it had was the PREVIOUS session's
     * (`MusicViewModel` passed `userSession.getUserId()`). Pasting account B's
     * token therefore stored it under account A, `UserSession.setTokens` saw no
     * account change, and A's exchange-token (the rotator) survived: refresh
     * could rotate A's session into B's slot.
     */
    suspend fun verifyToken(token: String): String?
    suspend fun searchTracks(query: String): List<TrackObject>
    suspend fun getStreamUrl(trackId: String): String
    suspend fun getTrackById(trackId: String): TrackObject?
    suspend fun getTracksByIds(ids: List<String>): List<TrackObject> = emptyList()
    /** Liked tracks, joined from liked_tracks junction. */
    fun getSavedTracks(): Flow<List<TrackObject>>
    /** Add to liked set. Persists track metadata if absent (preserves cache state). */
    suspend fun saveTrack(track: TrackObject)
    /** Remove from liked set ONLY. Does not delete cache or metadata. */
    suspend fun deleteTrack(trackId: String)
    suspend fun isLiked(trackId: String): Boolean
    /** Drop the cached file (if any) and clear isCached, but keep metadata + liked state. */
    suspend fun removeFromCache(trackId: String)

    /** Library: cached Flow that always emits the most recent local snapshot. */
    fun observeLibrary(): Flow<List<TrackObject>>

    /** Trigger a network refresh of the library and persist the result. Returns true on success. */
    suspend fun refreshLibrary(): Boolean

    /** Snapshot of library currently in Room (no network). */
    suspend fun getCachedLibrary(): List<TrackObject>

    suspend fun getPlaylists(): List<Playlist>

    /**
     * Room-backed Flow of playlist metadata. Always emits the latest cached
     * snapshot — even when the device is offline or the access_token is dead,
     * so the Playlists tab is never blank on cold start.
     */
    fun observePlaylists(): Flow<List<Playlist>>

    /** Snapshot of playlists currently in Room (no network). */
    suspend fun getCachedPlaylists(): List<Playlist>

    /** Playlist tracks: cached Flow joined on playlist_tracks table. */
    fun observePlaylistTracks(playlistId: String): Flow<List<TrackObject>>

    /** Trigger a network refresh of playlist tracks. Returns true on success. */
    suspend fun refreshPlaylistTracks(playlist: Playlist): Boolean

    suspend fun getPlaylistTracksById(playlistId: String): List<TrackObject>
    suspend fun getLocalTracksForPlaylist(playlistId: String): List<TrackObject>

    /**
     * VK personalised audio recommendations. Backed by `audio.getRecommendations`,
     * which returns a fresh shuffled set on every call — VK rotates these
     * server-side so the user sees new picks throughout the day.
     */
    suspend fun getRecommendations(count: Int = 100): List<TrackObject>

    /**
     * Add a track to the user's VK music library via `audio.add`.
     * Returns true on success or if the track was already in the library
     * (VK error_code 15 is treated as idempotent success).
     * Returns false on any other failure (network down, token dead after retry).
     */
    suspend fun addToMyMusic(track: TrackObject): Boolean

    /**
     * Remove a track from the user's VK library via `audio.delete`. Returns
     * true on success. Local `library_tracks` row is removed too so the UI
     * reflects the change without a full refresh.
     */
    suspend fun removeFromMyMusic(track: TrackObject): Boolean

    /**
     * Fetch the user's VK friends list via `friends.get`.
     * Returns up to [count] friends ordered by mutual-interaction hints.
     * Returns an empty list on network failure; the caller surfaces the error.
     */
    suspend fun getFriends(count: Int = 300): List<Friend>

    /**
     * Fetch playlists accessible for a given friend via `audio.getPlaylists`.
     * Returns a [FriendPlaylistsResult] which is either [FriendPlaylistsResult.Ok]
     * or [FriendPlaylistsResult.PrivacyDenied] when VK error_code 15 is returned.
     */
    suspend fun getFriendPlaylists(friendId: Long): FriendPlaylistsResult

    /**
     * Fetch tracks for a playlist via `audio.get`. [ownerId] is the ACTUAL
     * playlist owner (for followed playlists this is the original author,
     * not the friend who shares it — resolve from `Playlist.ownerId`, NOT
     * from `friend.id`). Passing the friend's id for a followed playlist
     * returns an empty list silently.
     * [accessKey] is required for some shared playlists.
     */
    suspend fun getFriendPlaylistTracks(
        ownerId: Long,
        playlistId: String,
        accessKey: String?
    ): List<TrackObject>

    /**
     * Subscribe to a playlist via `audio.followPlaylist`. [ownerId] is the
     * ACTUAL playlist owner (see note on `getFriendPlaylistTracks`). VK will
     * reject if you pass the friend's id for a followed playlist.
     * On success returns true and the caller should refresh the user's own
     * playlists so the followed playlist appears.
     * On VK rejection (error), falls back to iterating tracks and calling
     * `audio.add` per track. Returns false only if both paths fail entirely.
     */
    suspend fun followOrCopyPlaylist(
        ownerId: Long,
        playlistId: String,
        accessKey: String?,
        tracks: List<TrackObject>
    ): FollowPlaylistResult

    /**
     * Add a track to a user's own VK playlist via `audio.add_to_playlist`.
     * - For VK tracks: calls VK API, then updates local Room.
     * - For local tracks (id startsWith "local:"): updates Room only — no VK call.
     * - For tracks already in the playlist (local or VK error_code 15): treats as
     *   idempotent success.
     * Returns true on success.
     */
    suspend fun addTrackToPlaylist(track: TrackObject, playlist: Playlist): Boolean

    /**
     * Remove a single track from a user's own playlist. Returns true on
     * success. For VK tracks: calls `audio.removeFromPlaylist` then drops
     * the local junction row. For local (`local:` prefix) tracks: drops
     * the junction row only.
     */
    suspend fun removeTrackFromPlaylist(track: TrackObject, playlist: Playlist): Boolean

    /**
     * Replay any playlist add/remove ops that were applied locally while offline
     * and still need to reach VK. Safe to call any time (no-op when the queue is
     * empty); stops early and leaves the rest queued if the device is still
     * offline. Call on app start and on each foreground transition.
     */
    suspend fun flushPendingPlaylistOps()

    /**
     * Destructively re-pull a (typically foreign/followed) playlist from VK,
     * replacing the local junction rows ONLY when VK returns a non-empty set.
     * Used by the "Сбросить к исходному" button so a VK outage or an empty
     * response can't silently wipe the user's local copy. See [PlaylistResetResult].
     */
    suspend fun resetForeignPlaylistFromVk(playlist: Playlist): PlaylistResetResult

    /**
     * Sets a user-chosen custom cover for a track. [source] is a SAF
     * content:// Uri; the image is copied to EMO/_covers/<id>.jpg and the
     * path persisted on the track row. Returns true on success.
     */
    suspend fun setCustomCover(track: TrackObject, source: android.net.Uri): Boolean

    /**
     * Clears a track's custom cover: deletes the file and nulls the row's
     * customCoverPath so the UI falls back to the VK cover (or logo).
     */
    suspend fun clearCustomCover(track: TrackObject): Boolean

    /**
     * Delete an own or followed playlist via `audio.deletePlaylist`.
     * [ownerId] is the playlist row's `ownerId` as stored locally (always the
     * current user for items in the user's own list — `audio.followPlaylist`
     * gives the user their own copy of any followed playlist). On success the
     * local Room row is removed too.
     * Returns true on VK success.
     */
    suspend fun deletePlaylist(ownerId: String, playlistId: String): Boolean

    /**
     * Create an empty playlist owned by the current user via
     * `audio.createPlaylist`. On success the new playlist is written into the
     * local `playlists` cache at the top (VK lists newest first) so the tab
     * shows it immediately, without waiting for a full getPlaylists sweep.
     * Returns null when there is no user id, the call failed, or VK's response
     * carried no playlist.
     */
    suspend fun createPlaylist(title: String): Playlist?

    /**
     * Reorder liked tracks locally. [newOrder] is the full ordered list of
     * track ids; the `position` column is rewritten per row. Liked-tracks
     * order is local-only — VK doesn't expose an "audio.reorderLiked" RPC.
     */
    suspend fun reorderLiked(newOrder: List<String>)

    /**
     * Reorder the user's VK music library: writes positions locally first
     * so the UI updates immediately, then mirrors the change to VK via
     * `audio.reorder` (per-track, throttled). Network failure does not roll
     * back the local order — the user keeps the layout they picked even if
     * VK is unreachable; the next refreshLibrary will pull whatever VK has.
     */
    suspend fun reorderLibrary(newOrder: List<String>, movedTrackId: String? = null)
    suspend fun resetAuthState() {}
    suspend fun clearAccountState() {}

    /**
     * Reorder tracks inside a specific playlist locally. Server-side
     * reorder for playlist tracks isn't exposed in the VK audio API we
     * use, so this is local-only — survives reboots but doesn't propagate
     * to vk.com.
     */
    suspend fun reorderPlaylistTracks(playlistId: String, newOrder: List<String>)

    // ── Discovery (search tabs, artist page, similar) ────────────────────────
    // Default bodies keep test doubles (MockMusicRepository) compiling; the
    // real implementation overrides all of them.

    /**
     * First page of a search: tracks in the requested [sort] order plus the
     * artists / playlists VK's catalog search returned for the same query.
     * [performerOnly] restricts track matches to the artist field.
     */
    suspend fun searchAll(query: String, sort: TrackSearchSort, performerOnly: Boolean): SearchBundle =
        SearchBundle(TrackPage(searchTracks(query), null), emptyList(), emptyList())

    /** Next page of track results for a cursor returned by [searchAll] / a previous page. */
    suspend fun searchTracksMore(
        query: String,
        sort: TrackSearchSort,
        performerOnly: Boolean,
        cursor: SearchCursor
    ): TrackPage = TrackPage(emptyList(), null)

    /**
     * Artists matching [query] (`audio.searchArtists`). Null when the request
     * failed — distinct from "no matches" so the caller can retry instead of
     * treating the tab as loaded.
     */
    suspend fun searchArtists(query: String): List<VkArtist>? = emptyList()

    /**
     * Albums + user playlists matching [query] (`audio.searchAlbums` /
     * `audio.searchPlaylists`). Null when every request failed (see [searchArtists]).
     */
    suspend fun searchPlaylists(query: String): List<Playlist>? = emptyList()

    /** Artist overview: popular tracks, albums, releases they appear on, similar artists. */
    suspend fun getArtistPage(artistId: String): ArtistPage? = null

    /** One page of a catalog section (a block's "Показать все"). */
    suspend fun getCatalogSection(sectionId: String, startFrom: String?): CatalogPage? = null

    /** All tracks of an artist, paged by offset (`audio.getAudiosByArtist`). */
    suspend fun getArtistTracks(artistId: String, offset: Int): TrackPage = TrackPage(emptyList(), null)

    /** Tracks VK considers similar to [track] (`audio.getRecommendations` + `target_audio`). */
    suspend fun getSimilarTracks(track: TrackObject): List<TrackObject> = emptyList()

    /**
     * The VK artists credited on [track] (main first, then featured). Empty for
     * local tracks, on network failure, or for uploads VK never linked to an
     * artist card — callers fall back to a by-name search.
     */
    suspend fun getTrackArtists(track: TrackObject): List<VkArtist> = emptyList()
}

sealed class FriendPlaylistsResult {
    data class Ok(val playlists: List<Playlist>) : FriendPlaylistsResult()
    object PrivacyDenied : FriendPlaylistsResult()
    object NetworkError : FriendPlaylistsResult()
}

sealed class FollowPlaylistResult {
    object Followed : FollowPlaylistResult()
    data class CopiedTracks(val added: Int, val total: Int) : FollowPlaylistResult()
    object Failed : FollowPlaylistResult()
}

data class Playlist(
    val id: String,
    val name: String,
    val ownerId: String,
    val accessKey: String?,
    val coverUrl: String?,
    val trackCount: Int,
    /**
     * Display-only second line for catalog playlists/albums ("Artist · 2021").
     * Never persisted — Room rows and the own-playlists tab leave it null.
     */
    val subtitle: String? = null
)
