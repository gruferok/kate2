package com.katplus.app.ui.music

import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.repository.ArtistPage
import com.katplus.app.data.repository.Playlist
import com.katplus.app.data.repository.SearchCursor
import com.katplus.app.data.repository.TrackSearchSort
import com.katplus.app.data.repository.VkArtist

/**
 * UI state for the discovery surfaces driven by [MusicViewModel]: the search
 * tabs, artist pages and the generic "list of tracks/playlists" screens
 * (similar tracks, a catalog playlist, a block's "Показать все").
 */

/** How many artist pages / discovery lists the VM keeps in memory at once. */
internal const val DISCOVERY_CACHE_SIZE = 8

enum class SearchTab(val label: String) {
    TRACKS("Треки"),
    ARTISTS("Исполнители"),
    PLAYLISTS("Плейлисты")
}

data class SearchUiState(
    /** The (trimmed) query these results belong to; blank = no search yet. */
    val query: String = "",
    val tab: SearchTab = SearchTab.TRACKS,
    val sort: TrackSearchSort = TrackSearchSort.VK,
    /** `performer_only=1` — match the artist field only. */
    val performerOnly: Boolean = false,
    val tracks: List<TrackObject> = emptyList(),
    val tracksLoading: Boolean = false,
    val tracksLoadingMore: Boolean = false,
    /** Non-null while more track pages exist. */
    val tracksCursor: SearchCursor? = null,
    /** Last track request failed; the list shows a retry affordance. */
    val tracksFailed: Boolean = false,
    val artists: List<VkArtist> = emptyList(),
    val artistsLoading: Boolean = false,
    /** The dedicated artist search failed for this query; the empty tab offers a retry. */
    val artistsFailed: Boolean = false,
    val playlists: List<Playlist> = emptyList(),
    val playlistsLoading: Boolean = false,
    /** Same as [artistsFailed], for the playlists tab. */
    val playlistsFailed: Boolean = false
)

data class ArtistUiState(
    /** Known before the page loads (navigation argument) so the header isn't blank. */
    val name: String? = null,
    val loading: Boolean = false,
    val page: ArtistPage? = null,
    val error: String? = null
)

data class DiscoveryListState(
    val title: String,
    val subtitle: String? = null,
    val tracks: List<TrackObject> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val artists: List<VkArtist> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val failed: Boolean = false,
    val canLoadMore: Boolean = false,
    /** Empty-state / error text; null while there is content. */
    val message: String? = null,
    /** Set for a catalog/search playlist: the screen offers "Сохранить плейлист". */
    val savable: Playlist? = null
)
