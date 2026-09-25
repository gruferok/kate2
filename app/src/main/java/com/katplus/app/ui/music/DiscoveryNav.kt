package com.katplus.app.ui.music

import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import com.katplus.app.data.repository.Playlist
import com.katplus.app.data.repository.VkArtist

/**
 * Routes of the discovery screens (artist page, similar tracks, catalog
 * playlist, a block's "Показать все", all tracks of an artist).
 *
 * Every argument goes through [Uri.encode]: VK catalog section ids and access
 * keys are opaque base64-ish strings that can contain `/ + =`, and titles are
 * free text with `&`, `?` or `#`. Unencoded, a `/` splits the path segment
 * (the route no longer matches and navigate() throws) and a `+` in a query
 * value decodes back as a space. Navigation decodes the values again when it
 * fills the destination's arguments.
 */
object DiscoveryRoutes {
    const val ARTIST = "artist/{artistId}?name={name}"
    const val SIMILAR = "discovery/similar/{trackId}"
    const val PLAYLIST = "discovery/playlist/{ownerId}/{playlistId}?key={key}&title={title}&subtitle={subtitle}"
    const val SECTION = "discovery/section/{sectionId}?title={title}"
    const val ARTIST_TRACKS = "discovery/artist_tracks/{artistId}?name={name}"

    fun artist(artistId: String, name: String?): String =
        "artist/${enc(artistId)}" + query("name" to name)

    fun similar(trackId: String): String = "discovery/similar/${enc(trackId)}"

    fun playlist(p: Playlist): String =
        "discovery/playlist/${enc(p.ownerId)}/${enc(p.id)}" +
            query("key" to p.accessKey, "title" to p.name, "subtitle" to p.subtitle)

    fun section(sectionId: String, title: String?): String =
        "discovery/section/${enc(sectionId)}" + query("title" to title)

    fun artistTracks(artistId: String, name: String?): String =
        "discovery/artist_tracks/${enc(artistId)}" + query("name" to name)

    private fun enc(s: String): String = Uri.encode(s)

    /** Blank values are left out entirely so the destination sees its null default. */
    private fun query(vararg pairs: Pair<String, String?>): String {
        val parts = pairs.mapNotNull { (k, v) -> v?.takeIf { it.isNotBlank() }?.let { "$k=${enc(it)}" } }
        return if (parts.isEmpty()) "" else parts.joinToString("&", prefix = "?")
    }
}

/**
 * Navigation entry points shared by the search tab, the artist page, the
 * discovery lists and the track menu. One instance per NavController
 * (remembered in MainScreen), so screens get a stable object instead of a
 * handful of lambdas each.
 */
class DiscoveryNavigator(private val nav: NavController) {

    fun openArtist(artist: VkArtist) = openArtist(artist.id, artist.name)

    fun openArtist(artistId: String, name: String?) {
        if (artistId.isBlank()) return
        go(DiscoveryRoutes.artist(artistId, name))
    }

    fun openPlaylist(playlist: Playlist) {
        if (playlist.id.isBlank() || playlist.ownerId.isBlank()) return
        go(DiscoveryRoutes.playlist(playlist))
    }

    fun openSection(sectionId: String, title: String?) {
        if (sectionId.isBlank()) return
        go(DiscoveryRoutes.section(sectionId, title))
    }

    fun openArtistTracks(artistId: String, name: String?) {
        if (artistId.isBlank()) return
        go(DiscoveryRoutes.artistTracks(artistId, name))
    }

    fun openSimilar(trackId: String) {
        if (trackId.isBlank()) return
        go(DiscoveryRoutes.similar(trackId))
    }

    /**
     * Switch to the Search tab to show a search the VM has just started.
     * If Search is already in the current stack we pop back to it; otherwise
     * its saved tab state is dropped first — restoring it could land the user
     * on an artist page they had opened from an older search instead of the
     * results they just asked for.
     */
    fun openSearchTab() {
        if (nav.currentBackStackEntry?.destination?.route == "search") return
        if (nav.popBackStack("search", inclusive = false)) return
        nav.clearBackStack("search")
        nav.navigate("search") {
            popUpTo(nav.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    /**
     * Back arrow of a pushed screen. Pops only while [entry] is still the top
     * of the stack: a second tap during the exit animation would otherwise pop
     * the screen underneath too — and on the last entry, blank the NavHost.
     */
    fun back(entry: NavBackStackEntry) {
        if (nav.currentBackStackEntry?.id != entry.id) return
        if (nav.previousBackStackEntry == null) return
        nav.popBackStack()
    }

    /**
     * Only navigate from a settled screen. A double tap on a row would push
     * the same page twice; after the first navigate() the new entry is on top
     * but not yet RESUMED (its enter transition is running), so the second tap
     * is dropped here.
     */
    private fun go(route: String) {
        val current = nav.currentBackStackEntry
        if (current != null && !current.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        nav.navigate(route)
    }
}
