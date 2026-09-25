using Emo.Core.Vk;

namespace Emo.Core.Tests;

public class VkCatalogParserTests
{
    /// <summary>
    /// catalog.getAudioSearch-shaped answer: a multi-section catalog whose
    /// default section has a header block (title + "show all" button), a
    /// content block referencing audios with an access-key suffix, a block with
    /// an inline layout title, and an artists block. Plus a non-default
    /// section that must be ignored.
    /// </summary>
    private const string SearchCatalog = """
    {"response":{
      "catalog":{
        "default_section":"sec_all",
        "sections":[
          {"id":"sec_other","title":"Другое","blocks":[{"id":"x","audios_ids":["1_99"]}]},
          {"id":"sec_all","title":"Все","next_from":"NF1","blocks":[
            {"id":"h1","layout":{"name":"header","title":"Треки"},
             "buttons":[{"action":{"type":"open_section"},"section_id":"sec_tracks_more","title":"Показать все"}]},
            {"id":"b1","layout":{"name":"list"},"audios_ids":["-10_1_abc","-10_2","-10_1","404_404"]},
            {"id":"b2","layout":{"name":"large_slider","title":"Альбомы"},"playlists_ids":["-20_7_key","-20_8"],
             "buttons":[{"action":{"type":"open_section","section_id":"sec_albums"}}]},
            {"id":"b3","layout":{"name":"list"},"artists_ids":["artist_1","missing"]},
            {"id":"b4","layout":{"name":"separator"}}
          ]}
        ]
      },
      "audios":[
        {"id":1,"owner_id":-10,"artist":"Земфира","title":"Искала","duration":215,"url":"https://cs1.vkuseraudio.net/a/index.m3u8",
         "album":{"thumb":{"photo_135":"https://p/135.jpg","photo_300":"https://p/300.jpg"}}},
        {"id":2,"owner_id":-10,"artist":"Земфира","title":"Blocked","duration":100,"url":""},
        {"id":99,"owner_id":1,"artist":"X","title":"Other","duration":1,"url":"https://u"}
      ],
      "playlists":[
        {"id":7,"owner_id":-20,"title":"Альбом 1","count":12,"year":2021,"access_key":"key",
         "photo":{"photo_270":"https://p/270.jpg"},
         "main_artists":[{"id":"artist_1","name":"Земфира"},{"id":"artist_2","name":"Гость"}]},
        {"id":8,"owner_id":-20,"title":"Сборник","count":3,
         "original":{"owner_id":-30,"playlist_id":80,"access_key":"origkey"},
         "thumbs":[{"photo_300":"https://p/thumb300.jpg"}]}
      ],
      "artists":[
        {"id":"artist_1","name":"Земфира","photo":[
          {"url":"https://p/a50.jpg","width":50,"height":50},
          {"url":"https://p/a600.jpg","width":600,"height":600},
          {"url":"https://p/a300.jpg","width":300,"height":300}]}
      ]
    }}
    """;

    [Fact]
    public void Parses_default_section_blocks_with_header_title_and_more_id()
    {
        var page = VkCatalogParser.ParseCatalogPage(VkCatalogParser.Response(SearchCatalog));
        Assert.NotNull(page);
        Assert.Equal("Все", page!.Title);
        Assert.Equal("NF1", page.NextFrom);
        Assert.Equal(3, page.Blocks.Count);

        var tracks = page.Blocks[0];
        Assert.Equal("Треки", tracks.Title);
        Assert.Equal("sec_tracks_more", tracks.MoreSectionId);
        // "-10_1_abc" and "-10_1" collapse to one; the unknown id is dropped.
        Assert.Equal(new[] { "-10_1", "-10_2" }, tracks.Tracks.Select(t => t.Id));
        var t1 = tracks.Tracks[0];
        Assert.Equal("Земфира", t1.Artist);
        Assert.Equal("Искала", t1.Title);
        Assert.Equal(215, t1.DurationSec);
        Assert.Equal("https://p/300.jpg", t1.CoverUrl);
        Assert.False(t1.IsUnavailable);
        Assert.True(tracks.Tracks[1].IsUnavailable);

        var albums = page.Blocks[1];
        Assert.Equal("Альбомы", albums.Title);
        Assert.Equal("sec_albums", albums.MoreSectionId);
        Assert.Equal(2, albums.Playlists.Count);
        var a1 = albums.Playlists[0];
        Assert.Equal("7", a1.Id);
        Assert.Equal("-20", a1.OwnerId);
        Assert.Equal("key", a1.AccessKey);
        Assert.Equal("https://p/270.jpg", a1.CoverUrl);
        Assert.Equal("Земфира, Гость · 2021", a1.Subtitle);
        // Followed copy resolves to the ORIGINAL owner/id/key.
        var a2 = albums.Playlists[1];
        Assert.Equal(("-30", "80", "origkey"), (a2.OwnerId, a2.Id, a2.AccessKey));
        Assert.Equal("https://p/thumb300.jpg", a2.CoverUrl);

        var artists = page.Blocks[2];
        Assert.Equal("Исполнители", artists.Title);
        var artist = Assert.Single(artists.Artists);
        // Smallest rendition that is still >= 300px.
        Assert.Equal("https://p/a300.jpg", artist.PhotoUrl);
    }

    [Fact]
    public void Parses_getSection_shape()
    {
        const string json = """
        {"response":{
          "section":{"id":"s","title":"Популярные","next_from":"abc","blocks":[
            {"id":"b","layout":{"name":"list"},"audios_ids":["5_1","5_2"]}]},
          "audios":[{"id":1,"owner_id":5,"artist":"A","title":"One","duration":60,"url":"u1"},
                    {"id":2,"owner_id":5,"artist":"B","title":"Two","duration":61,"url":"u2"}]
        }}
        """;
        var page = VkCatalogParser.ParseCatalogPage(VkCatalogParser.Response(json))!;
        Assert.Equal("abc", page.NextFrom);
        var block = Assert.Single(page.Blocks);
        Assert.Equal("Треки", block.Title); // default title when none given
        Assert.Equal(2, block.Tracks.Count);
    }

    [Fact]
    public void Header_title_does_not_leak_past_its_content_block()
    {
        const string json = """
        {"response":{"section":{"blocks":[
          {"layout":{"name":"header_extended","title":"Первый"}},
          {"audios_ids":["1_1"]},
          {"audios_ids":["1_2"]}]},
          "audios":[{"id":1,"owner_id":1,"url":"u"},{"id":2,"owner_id":1,"url":"u"}]}}
        """;
        var page = VkCatalogParser.ParseCatalogPage(VkCatalogParser.Response(json))!;
        Assert.Equal("Первый", page.Blocks[0].Title);
        Assert.Equal("Треки", page.Blocks[1].Title);
    }

    [Fact]
    public void Garbage_and_missing_shapes_yield_null_not_exceptions()
    {
        Assert.Null(VkCatalogParser.Response("not json"));
        Assert.Null(VkCatalogParser.ParseCatalogPage(VkCatalogParser.Response("{\"response\":[1,2]}")));
        Assert.Null(VkCatalogParser.ParseCatalogPage(VkCatalogParser.Response("{\"response\":{\"catalog\":{\"sections\":[]}}}")));
        Assert.Empty(VkCatalogParser.Items(null));
    }

    [Fact]
    public void Items_and_total_handle_page_and_bare_array()
    {
        var page = VkCatalogParser.Response("{\"response\":{\"count\":42,\"items\":[{\"id\":1,\"owner_id\":2}]}}");
        Assert.Single(VkCatalogParser.Items(page));
        Assert.Equal(42, VkCatalogParser.Total(page));
        var arr = VkCatalogParser.Response("{\"response\":[{\"id\":1,\"owner_id\":2},{\"id\":3,\"owner_id\":4}]}");
        Assert.Equal(2, VkCatalogParser.Items(arr).Count);
        Assert.Null(VkCatalogParser.Total(arr));
    }

    [Fact]
    public void Track_artists_merges_main_and_featured_without_duplicates()
    {
        var item = J.Parse("""
        {"id":1,"owner_id":2,
         "main_artists":[{"id":"a1","name":"Main"},{"id":"a2","name":"Second"}],
         "featured_artists":[{"id":"a2","name":"Second"},{"id":"a3","name":"Feat"}]}
        """);
        Assert.Equal(new[] { "a1", "a2", "a3" }, VkCatalogParser.TrackArtists(item).Select(a => a.Id));
    }

    [Fact]
    public void Artist_from_top_level_array()
    {
        var r = VkCatalogParser.Response(SearchCatalog);
        Assert.Equal("Земфира", VkCatalogParser.ArtistFrom(r, "artist_1")!.Name);
        Assert.Null(VkCatalogParser.ArtistFrom(r, "nope"));
    }

    [Fact]
    public void Own_playlist_keeps_local_ids_even_when_followed()
    {
        var o = J.Parse("""
        {"id":11,"owner_id":100,"title":"Моё","count":5,"access_key":"k",
         "photo":{"photo_135":"s","photo_300":"b"},
         "original":{"owner_id":-1,"playlist_id":2}}
        """);
        var p = VkCatalogParser.OwnPlaylist(o)!;
        Assert.Equal(("11", "100", "b", 5), (p.Id, p.OwnerId, p.CoverUrl, p.TrackCount));
    }

    [Fact]
    public void Track_ids_and_numbers_as_strings_are_accepted()
    {
        var t = VkCatalogParser.Track(J.Parse("{\"id\":\"5\",\"owner_id\":\"-7\",\"duration\":\"61\",\"url\":\"u\",\"access_key\":\"ak\"}"))!;
        Assert.Equal("-7_5", t.Id);
        Assert.Equal(61, t.DurationSec);
        Assert.Equal("ak", t.AccessKey);
        Assert.Null(VkCatalogParser.Track(J.Parse("{\"id\":5}")));
    }

    [Theory]
    [InlineData("1_2", "1_2")]
    [InlineData("-1_2_key", "-1_2")]
    [InlineData("plain", "plain")]
    public void Owner_id_key_strips_access_key(string raw, string expected) =>
        Assert.Equal(expected, VkCatalogParser.OwnerIdKey(raw));
}
