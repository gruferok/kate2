package com.katplus.app.data.repository

import com.katplus.app.data.remote.model.TrackObject

/**
 * Models for the "discovery" surfaces — search tabs, artist page, similar
 * tracks. None of this is persisted in Room: the lists are VK's live view and
 * go stale quickly, so they live in the VM for the lifetime of the screen.
 */

/** A VK music artist (catalog entity, NOT a user/group). [id] is VK's opaque string id. */
data class VkArtist(
    val id: String,
    val name: String,
    val photoUrl: String?
)

/**
 * One visual block of a VK catalog section: "Популярные треки", "Альбомы",
 * "Участвует в релизах", "Похожие исполнители"... Exactly one of the three
 * lists is normally non-empty.
 */
data class CatalogBlock(
    val title: String,
    val tracks: List<TrackObject> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val artists: List<VkArtist> = emptyList(),
    /** Section behind the block's "Показать все" button, when VK offers one. */
    val moreSectionId: String? = null
)

/** A catalog section page (artist page, "show all" list, search results). */
data class CatalogPage(
    val title: String?,
    val blocks: List<CatalogBlock>,
    /** Opaque `start_from` for the next page of THIS section; null = end. */
    val nextFrom: String?
)

data class ArtistPage(
    val artist: VkArtist,
    val blocks: List<CatalogBlock>
)

/**
 * Track-search ordering. [VK] mirrors the official client (catalog search —
 * VK's own relevance ranking); the rest map onto `audio.search`'s `sort`.
 */
enum class TrackSearchSort(val label: String, val apiSort: Int?) {
    VK("Как в VK", null),
    POPULAR("Популярные", 2),
    NEWEST("Новые", 0),
    DURATION("По длительности", 1)
}

/** Where the next page of track-search results comes from. */
sealed class SearchCursor {
    /** Catalog section paging (`catalog.getSection` + `start_from`). */
    data class Catalog(val sectionId: String, val nextFrom: String) : SearchCursor()
    /** `audio.search` offset paging. */
    data class Offset(val offset: Int) : SearchCursor()
}

data class TrackPage(
    val tracks: List<TrackObject>,
    /** Null when there is nothing more to load. */
    val next: SearchCursor?,
    /**
     * True when the request itself failed (network / VK error). [next] then
     * still points at the page that failed, so a manual retry can resume
     * instead of the list silently ending.
     */
    val failed: Boolean = false
)

/**
 * First-page answer for a query: the tracks page for the requested ordering
 * plus whatever artists/playlists VK's catalog search surfaced alongside, so
 * the other two tabs render without a second round-trip.
 */
data class SearchBundle(
    val tracks: TrackPage,
    val artists: List<VkArtist>,
    val playlists: List<Playlist>
)
