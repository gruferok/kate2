package com.katplus.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Library rewrite after a VK refresh: `local:` imports must survive (VK never
 * lists them), and a partial VK sweep must not delete anything.
 */
class LibraryMergeTest {

    @Test
    fun `local imports survive a refresh and stay on top in their order`() {
        val existing = listOf("local:b", "1_1", "local:a", "1_2")
        val vk = listOf("1_3", "1_1")
        assertEquals(listOf("local:b", "local:a", "1_3", "1_1"), LibraryMerge.merge(existing, vk))
    }

    @Test
    fun `complete refresh drops VK rows no longer on VK and takes VK order`() {
        val existing = listOf("1_1", "1_2", "1_3")
        val vk = listOf("1_3", "1_1")
        assertEquals(listOf("1_3", "1_1"), LibraryMerge.merge(existing, vk, vkComplete = true))
    }

    @Test
    fun `partial refresh keeps the unfetched tail after the fetched head`() {
        val existing = listOf("local:x", "1_1", "1_2", "1_3", "1_4")
        val vkHead = listOf("1_9", "1_1") // 1_9 is new on VK, 1_2..1_4 not fetched
        assertEquals(
            listOf("local:x", "1_9", "1_1", "1_2", "1_3", "1_4"),
            LibraryMerge.merge(existing, vkHead, vkComplete = false)
        )
    }

    @Test
    fun `duplicates are collapsed so positions stay unique`() {
        val existing = listOf("local:a", "local:a")
        val vk = listOf("1_1", "1_1", "1_2")
        assertEquals(listOf("local:a", "1_1", "1_2"), LibraryMerge.merge(existing, vk))
    }

    @Test
    fun `empty library takes the VK list as is`() {
        assertEquals(listOf("1_1", "-5_2"), LibraryMerge.merge(emptyList(), listOf("1_1", "-5_2")))
    }
}
