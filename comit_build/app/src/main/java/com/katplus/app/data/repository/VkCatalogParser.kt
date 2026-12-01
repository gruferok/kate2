package com.katplus.app.data.repository

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.katplus.app.data.remote.model.TrackObject

/**
 * Tree-based parsing for the VK responses behind search tabs, the artist page
 * and "similar tracks".
 *
 * Deliberately NOT Gson data classes: the `catalog.*` family is the official
 * client's section/block protocol and its shape drifts between API versions
 * (titles move between the block and a preceding header block, "show all"
 * section ids hop between the button and its action, ids sometimes carry an
 * access-key suffix). Walking a JsonObject lets every field be optional and
 * lets an unknown block type be skipped instead of failing the whole page.
 *
 * Pure JVM (Gson only) so it is unit-testable without Android.
 */
object VkCatalogParser {

    private val gson = Gson()

    /** Parses a body into its `response` element; null on an unparsable body. */
    fun response(body: String): JsonElement? = try {
        gson.fromJson(body, JsonObject::class.java)?.get("response")
    } catch (e: Exception) {
        null
    }

    // ── Primitive helpers ────────────────────────────────────────────────────

    private fun JsonObject.str(name: String): String? {
        val e = get(name) ?: return null
        if (e.isJsonNull || !e.isJsonPrimitive) return null
        return e.asString.takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.long(name: String): Long? {
        val e = get(name) ?: return null
        if (e.isJsonNull || !e.isJsonPrimitive) return null
        return try { e.asLong } catch (_: Exception) { e.asString.toLongOrNull() }
    }

    private fun JsonObject.obj(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.arr(name: String): JsonArray? =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonArray.objects(): List<JsonObject> =
        mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }

    private fun JsonArray.strings(): List<String> =
        mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() } }

    /**
     * Catalog id lists reference objects as `<owner>_<id>` but sometimes append
     * the access key (`<owner>_<id>_<key>`). The lookup maps are keyed by the
     * first two parts only.
     */
    fun ownerIdKey(raw: String): String {
        val parts = raw.split("_")
        return if (parts.size >= 2) "${parts[0]}_${parts[1]}" else raw
    }

    // ── Entities ─────────────────────────────────────────────────────────────

    /**
     * Must stay field-for-field identical to `VkAudioItem.toTrackObject` in
     * [MusicRepositoryImpl] — both feed the same Room rows, and a divergence
     * (e.g. seconds vs millis) would flip-flop the stored value per screen.
     */
    fun track(o: JsonObject): TrackObject? {
        val owner = o.long("owner_id") ?: return null
        val id = o.long("id") ?: return null
        val thumb = o.obj("album")?.obj("thumb")
        return TrackObject(
            id = "${owner}_${id}",
            title = o.str("title"),
            artist = o.str("artist"),
            duration = (o.long("duration") ?: 0L) * 1000,
            coverUrl = thumb?.let { it.str("photo_300") ?: it.str("photo_135") } ?: "",
            streamUrl = o.str("url")
        )
    }

    fun artist(o: JsonObject): VkArtist? {
        val id = o.str("id") ?: return null
        val name = o.str("name") ?: return null
        return VkArtist(id = id, name = name, photoUrl = artistPhoto(o))
    }

    /**
     * Artist photos come as a size ladder `[{url,width,height}, ...]`. Pick the
     * smallest rendition that is still >= 300px wide (sharp in a 120dp tile on
     * xxhdpi without pulling a 1500px banner), else the widest available.
     */
    private fun artistPhoto(o: JsonObject): String? {
        val ladder = (o.arr("photo") ?: o.arr("photos"))?.objects().orEmpty()
            .mapNotNull { p -> p.str("url")?.let { url -> url to (p.long("width") ?: 0L) } }
        if (ladder.isEmpty()) return null
        return ladder.filter { it.second >= 300 }.minByOrNull { it.second }?.first
            ?: ladder.maxByOrNull { it.second }?.first
    }

    /**
     * A playlist/album as a [Playlist] the existing playlist-track loader can
     * open. For a followed copy we resolve to the ORIGINAL (owner, id, key) —
     * same rule as the friends view: `audio.get` on a copy we don't own is
     * empty.
     */
    fun playlist(o: JsonObject): Playlist? {
        val title = o.str("title") ?: return null
        val original = o.obj("original")
        val owner = original?.long("owner_id") ?: o.long("owner_id") ?: return null
        val id = original?.long("playlist_id") ?: o.long("id") ?: return null
        val key = original?.str("access_key") ?: o.str("access_key")
        // Albums carry `photo`; user playlists usually only `thumbs` (a 2x2
        // mosaic source). Either is fine for a tile.
        val cover = o.obj("photo")?.let { it.str("photo_300") ?: it.str("photo_270") ?: it.str("photo_135") }
            ?: o.arr("thumbs")?.objects()?.firstOrNull()
                ?.let { it.str("photo_300") ?: it.str("photo_270") ?: it.str("photo_135") }
        val artists = o.arr("main_artists")?.objects().orEmpty().mapNotNull { it.str("name") }
        val year = o.long("year")?.takeIf { it > 0 }
        val subtitle = listOfNotNull(
            artists.joinToString(", ").takeIf { it.isNotBlank() },
            year?.toString()
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        return Playlist(
            id = id.toString(),
            name = title,
            ownerId = owner.toString(),
            accessKey = key,
            coverUrl = cover,
            trackCount = o.long("count")?.toInt() ?: 0,
            subtitle = subtitle
        )
    }

    /** `main_artists` then `featured_artists` of one audio item, de-duplicated by id. */
    fun trackArtists(o: JsonObject): List<VkArtist> {
        val out = LinkedHashMap<String, VkArtist>()
        for (field in listOf("main_artists", "featured_artists")) {
            o.arr(field)?.objects()?.forEach { a -> artist(a)?.let { out.putIfAbsent(it.id, it) } }
        }
        return out.values.toList()
    }

    /** The artist object with [id] from a catalog answer's top-level `artists` array. */
    fun artistFrom(response: JsonElement?, id: String): VkArtist? =
        response?.takeIf { it.isJsonObject }?.asJsonObject?.arr("artists")?.objects()
            ?.firstOrNull { it.str("id") == id }?.let { artist(it) }

    // ── Plain list responses ─────────────────────────────────────────────────

    /** Items of a `{count, items}` page (or a bare array, as `audio.getById` answers). */
    fun items(response: JsonElement?): List<JsonObject> = when {
        response == null || response.isJsonNull -> emptyList()
        response.isJsonArray -> response.asJsonArray.objects()
        response.isJsonObject -> response.asJsonObject.arr("items")?.objects().orEmpty()
        else -> emptyList()
    }

    /** `count` of a `{count, items}` page, when present. */
    fun total(response: JsonElement?): Int? =
        response?.takeIf { it.isJsonObject }?.asJsonObject?.long("count")?.toInt()

    // ── Catalog ──────────────────────────────────────────────────────────────

    /**
     * Parses a catalog answer — either `catalog.get*` (`{catalog:{sections}}`)
     * or `catalog.getSection` (`{section:{...}}`) — into blocks of resolved
     * objects.
     *
     * For multi-section answers only the default section is read: that is
     * the page the official client opens first (the artist's overview, the
     * "Все" tab of a search). Other sections are reachable through the blocks'
     * "show all" ids.
     */
    fun catalogPage(response: JsonElement?): CatalogPage? {
        val root = response?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val section = root.obj("section") ?: run {
            val catalog = root.obj("catalog") ?: return null
            val sections = catalog.arr("sections")?.objects().orEmpty()
            val defaultId = catalog.str("default_section")
            sections.firstOrNull { it.str("id") == defaultId } ?: sections.firstOrNull()
        } ?: return null

        val audios = HashMap<String, TrackObject>()
        root.arr("audios")?.objects()?.forEach { o -> track(o)?.let { audios[it.id!!] = it } }
        val playlists = HashMap<String, Playlist>()
        root.arr("playlists")?.objects()?.forEach { o ->
            // Keyed by the id the block references (the object as listed),
            // not the resolved original — blocks point at the listed object.
            val owner = o.long("owner_id") ?: return@forEach
            val id = o.long("id") ?: return@forEach
            playlist(o)?.let { playlists["${owner}_${id}"] = it }
        }
        val artists = HashMap<String, VkArtist>()
        root.arr("artists")?.objects()?.forEach { o -> artist(o)?.let { artists[it.id] = it } }

        val blocks = mutableListOf<CatalogBlock>()
        // Newer layouts put the title (and "Показать все") on a separate
        // header block that precedes the content block; older ones inline it
        // in the content block's layout. Carry the header forward to cover both.
        var pendingTitle: String? = null
        var pendingMore: String? = null
        for (b in section.arr("blocks")?.objects().orEmpty()) {
            val layout = b.obj("layout")
            val layoutName = layout?.str("name").orEmpty()
            val ownTitle = layout?.str("title")
            val ownMore = moreSectionId(b)
            val trackIds = b.arr("audios_ids")?.strings().orEmpty()
            val playlistIds = b.arr("playlists_ids")?.strings().orEmpty()
            val artistIds = b.arr("artists_ids")?.strings().orEmpty()
            if (trackIds.isEmpty() && playlistIds.isEmpty() && artistIds.isEmpty()) {
                // A header (or a titled block of a kind we skip, e.g. "Клипы")
                // starts a new group: replace the pending pair outright. Merging
                // with `?:` let a skipped block's "Показать все" leak onto the
                // next header that has a title but no button of its own.
                if (layoutName.startsWith("header") || ownTitle != null) {
                    pendingTitle = ownTitle
                    pendingMore = ownMore
                }
                continue
            }
            val block = CatalogBlock(
                title = ownTitle ?: pendingTitle ?: defaultTitle(trackIds, playlistIds),
                tracks = trackIds.mapNotNull { audios[ownerIdKey(it)] }.distinctBy { it.id },
                playlists = playlistIds.mapNotNull { playlists[ownerIdKey(it)] }
                    .distinctBy { "${it.ownerId}_${it.id}" },
                artists = artistIds.mapNotNull { artists[it] }.distinctBy { it.id },
                moreSectionId = ownMore ?: pendingMore
            )
            pendingTitle = null
            pendingMore = null
            if (block.tracks.isNotEmpty() || block.playlists.isNotEmpty() || block.artists.isNotEmpty()) {
                blocks += block
            }
        }
        return CatalogPage(
            title = section.str("title"),
            blocks = blocks,
            nextFrom = section.str("next_from")
        )
    }

    private fun defaultTitle(trackIds: List<String>, playlistIds: List<String>): String = when {
        trackIds.isNotEmpty() -> "Треки"
        playlistIds.isNotEmpty() -> "Альбомы и плейлисты"
        else -> "Исполнители"
    }

    /** Section id behind a block's "show all" button, wherever this API version puts it. */
    private fun moreSectionId(block: JsonObject): String? {
        for (btn in block.arr("buttons")?.objects().orEmpty()) {
            val action = btn.obj("action")
            val type = action?.str("type").orEmpty()
            val sectionId = btn.str("section_id") ?: action?.str("section_id")
            if (sectionId != null && (type.isEmpty() || type.contains("section"))) return sectionId
        }
        return null
    }
}
