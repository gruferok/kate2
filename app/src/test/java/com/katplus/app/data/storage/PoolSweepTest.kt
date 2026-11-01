package com.katplus.app.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K-08: the legacy pool may only lose files whose bytes are provably in the named tree.
 */
class PoolSweepTest {

    private val pool = "/storage/emulated/0/EMO/_audio"

    private fun poolFile(name: String, size: Long) = PoolSweep.PoolFile(name, size)

    private fun homed(id: String, path: String, size: Long) = PoolSweep.HomedFile(id, path, size)

    @Test
    fun `duplicate in the named tree is deletable`() {
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-2001_10.m4a", 4_000_000)),
            homed = listOf(homed("-2001_10", "/storage/emulated/0/EMO/Моя музыка/Kino - Gruppa krovi.m4a", 4_000_000)),
            poolDirPath = pool,
        )
        assertEquals(listOf("-2001_10.m4a"), plan.deletable)
        assertTrue(plan.keep.isEmpty())
    }

    @Test
    fun `row still pointing into the pool keeps its file`() {
        // The rebuild skips cached tracks that belong to no collection, so this row is
        // untouched and the pool file is the only copy. Deleting it was K-08.
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-2001_11.m4a", 3_000_000)),
            homed = listOf(homed("-2001_11", "$pool/-2001_11.m4a", 3_000_000)),
            poolDirPath = pool,
        )
        assertTrue(plan.deletable.isEmpty())
        assertEquals(listOf("-2001_11.m4a"), plan.keepLive)
    }

    @Test
    fun `file with no cached row is kept`() {
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-9_9.m4a", 100)),
            homed = emptyList(),
            poolDirPath = pool,
        )
        assertTrue(plan.deletable.isEmpty())
        assertEquals(listOf("-9_9.m4a"), plan.keepOrphan)
    }

    @Test
    fun `size mismatch is not proof and keeps both`() {
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-1_2.m4a", 111)),
            homed = listOf(homed("-1_2", "/storage/emulated/0/EMO/Избранное/a.m4a", 222)),
            poolDirPath = pool,
        )
        assertTrue(plan.deletable.isEmpty())
        assertEquals(listOf("-1_2.m4a"), plan.keepDifferent)
    }

    @Test
    fun `extension mismatch keeps the file`() {
        // Same track, same length, different container: the bytes are not the same file.
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-1_2.mp3", 500)),
            homed = listOf(homed("-1_2", "/storage/emulated/0/EMO/Избранное/a.m4a", 500)),
            poolDirPath = pool,
        )
        assertEquals(listOf("-1_2.mp3"), plan.keepDifferent)
    }

    @Test
    fun `ids with slash and colon map to the sanitized pool name`() {
        assertEquals("-2001_10", PoolSweep.poolBaseName("-2001_10"))
        assertEquals("local_some_track", PoolSweep.poolBaseName("local:some/track"))
    }

    @Test
    fun `mixed pool splits into the four buckets`() {
        val plan = PoolSweep.plan(
            pool = listOf(
                poolFile("-1_1.m4a", 10),
                poolFile("-1_2.m4a", 20),
                poolFile("-1_3.m4a", 30),
                poolFile("-1_4.m4a", 40),
            ),
            homed = listOf(
                homed("-1_1", "/home/EMO/Моя музыка/a.m4a", 10),   // true duplicate
                homed("-1_2", "$pool/-1_2.m4a", 20),               // live in pool
                homed("-1_3", "/home/EMO/Моя музыка/c.m4a", 99),   // different bytes
                // -1_4 has no row at all
            ),
            poolDirPath = pool,
        )
        assertEquals(listOf("-1_1.m4a"), plan.deletable)
        assertEquals(listOf("-1_2.m4a"), plan.keepLive)
        assertEquals(listOf("-1_3.m4a"), plan.keepDifferent)
        assertEquals(listOf("-1_4.m4a"), plan.keepOrphan)
        assertEquals(4, plan.total)
    }

    @Test
    fun `empty pool yields an empty plan`() {
        val plan = PoolSweep.plan(emptyList(), emptyList(), pool)
        assertTrue(plan.deletable.isEmpty())
        assertTrue(plan.keep.isEmpty())
        assertEquals(0, plan.total)
    }

    @Test
    fun `pool directory prefix match is on whole path segments`() {
        // A sibling directory that merely starts with the same characters must not be
        // mistaken for the pool itself.
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-5_5.m4a", 7)),
            homed = listOf(homed("-5_5", "${pool}_backup/-5_5.m4a", 7)),
            poolDirPath = pool,
        )
        assertEquals(listOf("-5_5.m4a"), plan.deletable)
    }

    @Test
    fun `file without extension is matched by its whole name`() {
        val plan = PoolSweep.plan(
            pool = listOf(poolFile("-7_7", 3)),
            homed = listOf(homed("-7_7", "/home/EMO/Моя музыка/a", 3)),
            poolDirPath = pool,
        )
        assertEquals(listOf("-7_7"), plan.deletable)
    }
}
