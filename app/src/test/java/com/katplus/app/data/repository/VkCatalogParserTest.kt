package com.katplus.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VkCatalogParserTest {

    private fun page(json: String) = VkCatalogParser.catalogPage(VkCatalogParser.response(json))

    private val artistCatalog = """
        {"response":{
          "catalog":{"default_section":"S1","sections":[
            {"id":"S0","title":"Other","blocks":[]},
            {"id":"S1","title":"Imagine Dragons","next_from":"NF1","blocks":[
              {"id":"b0","data_type":"artist","layout":{"name":"music_artist_banner"},"artists_ids":["777"]},
              {"id":"h1","data_type":"none","layout":{"name":"header","title":"Популярные треки"},
               "buttons":[{"action":{"type":"open_section"},"title":"Показать все","section_id":"ALL_TRACKS"}]},
              {"id":"b1","data_type":"music_audios","layout":{"name":"list"},
               "audios_ids":["-2001_10","-2001_11_accesskey","-2001_10","-2001_404"]},
              {"id":"b2","data_type":"music_playlists","layout":{"name":"large_slider","title":"Альбомы"},
               "playlists_ids":["-2000_5"]},
              {"id":"h2","data_type":"none","layout":{"name":"header","title":"Похожие исполнители"}},
              {"id":"b3","data_type":"music_artists","layout":{"name":"slider"},"artists_ids":["888","777"]},
              {"id":"b4","data_type":"videos","layout":{"name":"slider","title":"Клипы"},"videos_ids":["1_2"]}
            ]}
          ]},
          "audios":[
            {"id":10,"owner_id":-2001,"artist":"Imagine Dragons","title":"Believer","duration":204,
             "url":"https://cs1.vkuseraudio.net/a.m3u8","album":{"thumb":{"photo_135":"s.jpg","photo_300":"m.jpg"}}},
            {"id":11,"owner_id":-2001,"artist":"Imagine Dragons","title":"Thunder","duration":187,"url":""}
          ],
          "playlists":[
            {"id":5,"owner_id":-2000,"title":"Evolve","count":11,"year":2017,"access_key":"k5",
             "photo":{"photo_300":"evolve.jpg"},"main_artists":[{"name":"Imagine Dragons","id":"777"}]}
          ],
          "artists":[
            {"id":"777","name":"Imagine Dragons","photo":[
              {"url":"p100.jpg","width":100,"height":100},{"url":"p600.jpg","width":600,"height":600},
              {"url":"p300.jpg","width":300,"height":300}]},
            {"id":"888","name":"OneRepublic"}
          ]
        }}
    """.trimIndent()

    @Test
    fun `default section blocks resolve with header titles and show-all ids`() {
        val p = page(artistCatalog)!!
        assertEquals("Imagine Dragons", p.title)
        assertEquals("NF1", p.nextFrom)
        // banner (self artist), tracks, albums, similar artists; videos skipped
        assertEquals(4, p.blocks.size)

        val tracks = p.blocks[1]
        assertEquals("Популярные треки", tracks.title)
        assertEquals("ALL_TRACKS", tracks.moreSectionId)
        // duplicate id collapsed, unknown id dropped, access-key suffix tolerated
        assertEquals(listOf("-2001_10", "-2001_11"), tracks.tracks.map { it.id })
        assertEquals(204_000L, tracks.tracks[0].duration)
        assertEquals("m.jpg", tracks.tracks[0].coverUrl)

        val albums = p.blocks[2]
        assertEquals("Альбомы", albums.title)
        assertNull(albums.moreSectionId)
        val evolve = albums.playlists.single()
        assertEquals("5", evolve.id)
        assertEquals("-2000", evolve.ownerId)
        assertEquals("k5", evolve.accessKey)
        assertEquals("Imagine Dragons · 2017", evolve.subtitle)

        val similar = p.blocks[3]
        assertEquals("Похожие исполнители", similar.title)
        assertEquals(listOf("888", "777"), similar.artists.map { it.id })
    }

    @Test
    fun `artist photo picks smallest rendition at least 300px`() {
        val a = VkCatalogParser.artistFrom(VkCatalogParser.response(artistCatalog), "777")
        assertNotNull(a)
        assertEquals("p300.jpg", a!!.photoUrl)
        assertNull(VkCatalogParser.artistFrom(VkCatalogParser.response(artistCatalog), "888")!!.photoUrl)
    }

    @Test
    fun `getSection shape and inline layout titles`() {
        val json = """
            {"response":{"section":{"id":"ALL","title":"Треки","blocks":[
               {"data_type":"music_audios","layout":{"name":"list","title":"Все треки"},"audios_ids":["1_2"]}
             ]},
             "audios":[{"id":2,"owner_id":1,"artist":"A","title":"T","duration":10,"url":"u"}]}}
        """.trimIndent()
        val p = page(json)!!
        assertNull(p.nextFrom)
        assertEquals("Все треки", p.blocks.single().title)
        assertEquals("1_2", p.blocks.single().tracks.single().id)
    }

    @Test
    fun `skipped titled block does not leak its show-all to the next header`() {
        val json = """
            {"response":{"section":{"id":"S","blocks":[
               {"data_type":"videos","layout":{"name":"slider","title":"Клипы"},"videos_ids":["1_2"],
                "buttons":[{"action":{"type":"open_section"},"section_id":"CLIPS"}]},
               {"data_type":"none","layout":{"name":"header","title":"Альбомы"}},
               {"data_type":"music_playlists","layout":{"name":"large_slider"},"playlists_ids":["-2000_5"]},
               {"data_type":"none","layout":{"name":"header","title":"Клипы 2"},
                "buttons":[{"action":{"type":"open_section"},"section_id":"CLIPS2"}]},
               {"data_type":"videos","layout":{"name":"slider"},"videos_ids":["1_3"]},
               {"data_type":"none","layout":{"name":"header","title":"Треки года"}},
               {"data_type":"music_audios","layout":{"name":"list"},"audios_ids":["1_2"]}
             ]},
             "audios":[{"id":2,"owner_id":1,"artist":"A","title":"T","duration":10,"url":"u"}],
             "playlists":[{"id":5,"owner_id":-2000,"title":"Evolve"}]}}
        """.trimIndent()
        val p = page(json)!!
        // Both video groups skipped; their buttons must not attach elsewhere.
        assertEquals(2, p.blocks.size)
        val albums = p.blocks[0]
        assertEquals("Альбомы", albums.title)
        assertNull(albums.moreSectionId)
        val tracks = p.blocks[1]
        assertEquals("Треки года", tracks.title)
        assertNull(tracks.moreSectionId)
    }

    @Test
    fun `followed playlist resolves to original owner and thumbs cover`() {
        val o = VkCatalogParser.items(VkCatalogParser.response("""
            {"response":{"count":1,"items":[
              {"id":9,"owner_id":42,"title":"Copy","count":3,
               "original":{"playlist_id":77,"owner_id":-5,"access_key":"orig"},
               "thumbs":[{"photo_300":"t.jpg"}]}]}}
        """.trimIndent())).single()
        val pl = VkCatalogParser.playlist(o)!!
        assertEquals("77", pl.id)
        assertEquals("-5", pl.ownerId)
        assertEquals("orig", pl.accessKey)
        assertEquals("t.jpg", pl.coverUrl)
        assertNull(pl.subtitle)
    }

    @Test
    fun `track artists list main then featured without duplicates`() {
        val item = VkCatalogParser.items(VkCatalogParser.response("""
            {"response":[{"id":1,"owner_id":2,"artist":"A feat. B","title":"T",
              "main_artists":[{"id":"a","name":"A"}],
              "featured_artists":[{"id":"b","name":"B"},{"id":"a","name":"A"}]}]}
        """.trimIndent())).single()
        assertEquals(listOf("a", "b"), VkCatalogParser.trackArtists(item).map { it.id })
    }

    @Test
    fun `garbage and error bodies parse to nothing`() {
        assertNull(VkCatalogParser.catalogPage(VkCatalogParser.response("not json")))
        assertNull(VkCatalogParser.catalogPage(VkCatalogParser.response("""{"error":{"error_code":5}}""")))
        assertTrue(VkCatalogParser.items(VkCatalogParser.response("""{"response":{"count":0}}""")).isEmpty())
        assertEquals(0, VkCatalogParser.total(VkCatalogParser.response("""{"response":{"count":0}}""")))
    }
}
