package com.katplus.app.data.repository

import com.katplus.app.data.remote.model.Friend
import com.katplus.app.data.remote.model.TrackObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

class MockMusicRepository : MusicRepository {
    private val mockTracks = listOf(
        TrackObject("1", "Mock Track 1", "Artist A", 210000, "https://example.com/cover1.jpg", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3"),
        TrackObject("2", "Mock Track 2", "Artist B", 180000, "https://example.com/cover2.jpg", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-2.mp3"),
        TrackObject("3", "Mock Track 3", "Artist C", 240000, "https://example.com/cover3.jpg", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-3.mp3"),
        TrackObject("4", "HLS Test Stream", "Artist D", 300000, "https://example.com/cover4.jpg", "https://demo.unified-streaming.com/k8s/features/stable/hls/index.m3u8")
    )

    // Any token is "valid" in the mock; the id is what the real client reads
    // out of `users.get` (K-05: the owner must come from the response, not from
    // the previous session).
    override suspend fun verifyToken(token: String): String? = "1"

    override suspend fun searchTracks(query: String): List<TrackObject> {
        return mockTracks.filter {
            it.title?.contains(query, ignoreCase = true) == true ||
            it.artist?.contains(query, ignoreCase = true) == true
        }
    }

    override suspend fun getStreamUrl(trackId: String): String =
        mockTracks.find { it.id == trackId }?.streamUrl ?: ""

    override suspend fun getTrackById(trackId: String): TrackObject? =
        mockTracks.find { it.id == trackId }

    override suspend fun getTracksByIds(ids: List<String>): List<TrackObject> {
        val byId = mockTracks.associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    override fun getSavedTracks(): Flow<List<TrackObject>> = flowOf(mockTracks)

    override suspend fun saveTrack(track: TrackObject) { /* mock */ }

    override suspend fun deleteTrack(trackId: String) { /* mock */ }

    override suspend fun isLiked(trackId: String): Boolean = true

    override suspend fun removeFromCache(trackId: String) { /* mock */ }

    override fun observeLibrary(): Flow<List<TrackObject>> = flowOf(mockTracks)

    override suspend fun refreshLibrary(): Boolean = true

    override suspend fun getCachedLibrary(): List<TrackObject> = mockTracks

    override suspend fun getPlaylists(): List<Playlist> = listOf(
        Playlist("1", "Mock Playlist 1", "0", null, null, mockTracks.size),
        Playlist("2", "Mock Playlist 2", "0", null, null, mockTracks.size)
    )

    override fun observePlaylists(): Flow<List<Playlist>> = flowOf(getPlaylistsSync())

    private fun getPlaylistsSync() = listOf(
        Playlist("1", "Mock Playlist 1", "0", null, null, mockTracks.size),
        Playlist("2", "Mock Playlist 2", "0", null, null, mockTracks.size)
    )

    override suspend fun getCachedPlaylists(): List<Playlist> = getPlaylistsSync()

    override fun observePlaylistTracks(playlistId: String): Flow<List<TrackObject>> = flowOf(mockTracks)

    override suspend fun refreshPlaylistTracks(playlist: Playlist): Boolean = true

    override suspend fun getPlaylistTracksById(playlistId: String): List<TrackObject> = mockTracks

    override suspend fun getLocalTracksForPlaylist(playlistId: String): List<TrackObject> = mockTracks

    override suspend fun getRecommendations(count: Int): List<TrackObject> = mockTracks

    override suspend fun addToMyMusic(track: TrackObject): Boolean = true

    override suspend fun removeFromMyMusic(track: TrackObject): Boolean = true

    override suspend fun getFriends(count: Int): List<Friend> = listOf(
        Friend(1L, "Mock", "Friend", null)
    )

    override suspend fun getFriendPlaylists(friendId: Long): FriendPlaylistsResult =
        FriendPlaylistsResult.Ok(getPlaylistsSync())

    override suspend fun getFriendPlaylistTracks(
        ownerId: Long,
        playlistId: String,
        accessKey: String?
    ): List<TrackObject> = mockTracks

    override suspend fun followOrCopyPlaylist(
        ownerId: Long,
        playlistId: String,
        accessKey: String?,
        tracks: List<TrackObject>
    ): FollowPlaylistResult = FollowPlaylistResult.Followed

    override suspend fun deletePlaylist(ownerId: String, playlistId: String): Boolean = true

    override suspend fun createPlaylist(title: String): Playlist? = Playlist(
        id = "mock_${System.currentTimeMillis()}",
        name = title,
        ownerId = "1",
        accessKey = null,
        coverUrl = null,
        trackCount = 0
    )

    override suspend fun addTrackToPlaylist(track: TrackObject, playlist: Playlist): Boolean = false
    override suspend fun removeTrackFromPlaylist(track: TrackObject, playlist: Playlist): Boolean = false
    override suspend fun flushPendingPlaylistOps() {}
    override suspend fun resetForeignPlaylistFromVk(playlist: Playlist): PlaylistResetResult =
        PlaylistResetResult.Ok(mockTracks.size)
    override suspend fun setCustomCover(track: TrackObject, source: android.net.Uri): Boolean = false
    override suspend fun clearCustomCover(track: TrackObject): Boolean = false

    override suspend fun reorderLiked(newOrder: List<String>) { /* mock */ }

    override suspend fun reorderLibrary(newOrder: List<String>, movedTrackId: String?) { /* mock */ }

    override suspend fun reorderPlaylistTracks(playlistId: String, newOrder: List<String>) { /* mock */ }
}
