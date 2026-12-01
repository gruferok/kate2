package com.katplus.app.data.cache

import android.net.Uri

/**
 * Stable Coil cache keys for VK artwork. VK signs cover URLs — the CDN shard
 * and the hash path rotate on every API refresh — so keying the image cache by
 * the raw URL means a rotated-but-identical URL misses the disk entry and the
 * cover vanishes offline. Key by identity instead. Every consumer (list rows,
 * the player hero, the palette pass, download prefetch, the notification
 * BitmapLoader) must go through these helpers so they all share one disk entry.
 */
object CoverCacheKey {

    /** Must stay exactly "vkart:<id>" — existing on-device disk entries use it. */
    fun track(trackId: String): String = "vkart:$trackId"

    fun playlist(playlistId: String): String = "vkpl:$playlistId"

    /**
     * Catalog (search / artist page) playlist. VK playlist ids are per-owner
     * counters, so the bare id of someone else's album can equal one of the
     * user's own playlist ids — the owner keeps the two disk entries apart.
     */
    fun remotePlaylist(ownerId: String, playlistId: String): String = "vkpl:${ownerId}_$playlistId"

    /** VK catalog artist photo (signed CDN url like every other cover). */
    fun artist(artistId: String): String = "vkartist:$artistId"

    // ── MediaMetadata.artworkUri tagging ──────────────────────────────────────
    // Media3's BitmapLoader receives only the artwork Uri — no track id — so
    // the id rides along in the URL fragment. Fragments are never sent to the
    // server and are stripped by [strippedArtworkUri] before the actual fetch.
    private const val FRAGMENT_PREFIX = "emoid="

    /**
     * Appends the owning track's id to a REMOTE artwork uri so the session's
     * CoilBitmapLoader can resolve the stable disk key. File uris pass through
     * untouched — they load offline natively.
     */
    fun tagArtworkUri(uri: Uri, trackId: String?): Uri {
        if (trackId.isNullOrBlank()) return uri
        if (uri.scheme?.startsWith("http") != true) return uri
        return Uri.parse("$uri#$FRAGMENT_PREFIX${Uri.encode(trackId)}")
    }

    fun trackIdFromArtworkUri(uri: Uri): String? =
        uri.fragment
            ?.takeIf { it.startsWith(FRAGMENT_PREFIX) }
            ?.removePrefix(FRAGMENT_PREFIX)
            ?.let { Uri.decode(it) }
            ?.takeIf { it.isNotBlank() }

    fun strippedArtworkUri(uri: Uri): Uri =
        if (uri.fragment?.startsWith(FRAGMENT_PREFIX) == true)
            Uri.parse(uri.toString().substringBefore("#$FRAGMENT_PREFIX"))
        else uri

    /** For plain string cover urls that may carry the tag (metadata fallback paths). */
    fun stripTag(url: String): String = url.substringBefore("#$FRAGMENT_PREFIX")
}
