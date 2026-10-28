package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryLayoutTest {

    @Test fun sanitize_replaces_forbidden_chars_and_trims() {
        assertEquals("AC_DC - T.N.T", LibraryLayout.sanitize("AC/DC - T.N.T"))
        assertEquals("a_b_c", LibraryLayout.sanitize("a:b*c"))
        assertEquals("untitled", LibraryLayout.sanitize("   "))
    }

    @Test fun sanitize_replaces_a_name_made_only_of_dots() {
        // K-43: `File(dir, "..")` is the PARENT directory, and `File(dir, ".")`
        // is `dir` itself — a playlist named ".." would write outside its own
        // folder. Slashes never survive the replace above, so dots are the only
        // way left to spell a path segment.
        assertEquals("_", LibraryLayout.sanitize(".."))
        assertEquals("_", LibraryLayout.sanitize("."))
        assertEquals("_", LibraryLayout.sanitize(" ... "))
        // A dot-prefixed name is still a normal (hidden) file, not a traversal.
        assertEquals(".hidden", LibraryLayout.sanitize(".hidden"))
        assertEquals("..a", LibraryLayout.sanitize("..a"))
    }

    @Test fun fileName_builds_artist_dash_title_dot_ext() {
        assertEquals("Земфира - Искала.mp3", LibraryLayout.fileName("Земфира", "Искала", "mp3"))
    }

    @Test fun markedName_prefixes_arrow() {
        assertEquals("↗ Земфира - Искала.mp3", LibraryLayout.markedName("Земфира - Искала.mp3"))
    }

    @Test fun homeCategory_priority_library_then_liked_then_playlist() {
        assertEquals(LibraryLayout.Category.LIBRARY,
            LibraryLayout.homeCategory(inLibrary = true, isLiked = true, inAnyPlaylist = true))
        assertEquals(LibraryLayout.Category.LIKED,
            LibraryLayout.homeCategory(inLibrary = false, isLiked = true, inAnyPlaylist = true))
        assertEquals(LibraryLayout.Category.PLAYLIST,
            LibraryLayout.homeCategory(inLibrary = false, isLiked = false, inAnyPlaylist = true))
        assertNull(
            LibraryLayout.homeCategory(inLibrary = false, isLiked = false, inAnyPlaylist = false))
    }

    @Test fun freeFileName_returns_clean_name_when_free() {
        assertEquals("A - B.mp3", LibraryLayout.freeFileName("A - B", "mp3") { false })
    }

    @Test fun freeFileName_never_returns_a_taken_name() {
        // "A - B.mp3" is another track's home (e.g. a VK download); an import
        // with the same artist+title must not land on it.
        val taken = setOf("A - B.mp3", "A - B (2).mp3")
        assertEquals("A - B (3).mp3", LibraryLayout.freeFileName("A - B", "mp3") { it in taken })
    }

    @Test fun freeFileName_suffix_is_per_extension() {
        val taken = setOf("A - B.mp3")
        assertEquals("A - B.flac", LibraryLayout.freeFileName("A - B", "flac") { it in taken })
    }

    @Test fun resolveNames_disambiguates_same_base_by_sorted_id() {
        val items = listOf(
            LibraryLayout.Item(id = "10_2", base = "A - B", ext = "mp3"),
            LibraryLayout.Item(id = "10_1", base = "A - B", ext = "mp3"),
            LibraryLayout.Item(id = "10_3", base = "C - D", ext = "m4a"),
        )
        val names = LibraryLayout.resolveNames(items)
        // Lowest id keeps the clean name; next gets " (2)".
        assertEquals("A - B.mp3", names["10_1"])
        assertEquals("A - B (2).mp3", names["10_2"])
        assertEquals("C - D.m4a", names["10_3"])
    }
}
