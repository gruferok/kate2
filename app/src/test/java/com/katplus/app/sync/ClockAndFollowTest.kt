package com.katplus.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockSyncTest {
    @Test fun docExample() {
        val s = ClockSync.compute(1000, 5050, 5060, 1030)
        assertEquals(4040L, s.offsetMs)
        assertEquals(20L, s.rttMs)
    }

    @Test fun picksLowestRttSample() {
        val c = ClockSync()
        c.addSample(0, 5100, 5100, 200)   // rtt 200, offset 5000
        c.addSample(1000, 6010, 6010, 1020) // rtt 20, offset 5000
        c.addSample(2000, 7300, 7300, 2400) // rtt 400, offset 5100 (asymmetric)
        assertEquals(20L, c.rttMs)
        assertEquals(5000L, c.offsetMs)
    }

    @Test fun rejectsNegativeAndHugeRtt() {
        val c = ClockSync()
        assertFalse(c.addSample(100, 0, 500, 50))
        assertFalse(c.addSample(0, 0, 0, 5000))
        c.seed(123)
        assertEquals(123L, c.offsetMs)
    }

    @Test fun windowDropsOldSamples() {
        val c = ClockSync(window = 2)
        c.addSample(0, 10, 10, 10)        // rtt 10
        c.addSample(100, 150, 150, 200)   // rtt 100
        c.addSample(200, 260, 260, 300)   // rtt 100 -> first sample evicted
        assertEquals(100L, c.rttMs)
    }
}

class FollowSyncTest {
    private val track = TrackDto("-1_2", "T", "A", 200_000, null)

    private fun leader(playing: Boolean, pos: Long, at: Long, t: TrackDto? = track, local: Boolean = false) =
        FollowSync.Leader(t, local, playing, pos, at)

    @Test fun switchesTrackWithLeadWhenDifferent() {
        val fs = FollowSync(initialSeekLeadMs = 100)
        // leader clock = local + 1000; state sampled at leader time 11_000 with pos 30_000
        val d = fs.decide(leader(true, 30_000, 11_000), FollowSync.Local("other", true, false, 5_000), 10_500, 1_000)
        assertEquals(track, d.switchTrack)
        assertEquals(true, d.setPlaying)
        // elapsed since atMs = (10_500 + 1_000) - 11_000 = 500 -> 30_500 + lead 100
        assertEquals(30_600L, d.seekTo)
    }

    @Test fun smallDrift_isIgnored() {
        val fs = FollowSync()
        val d = fs.decide(leader(true, 30_000, 10_000), FollowSync.Local("-1_2", true, false, 30_200), 10_000, 0)
        assertTrue(d.isNoop)
    }

    @Test fun largeDrift_seeksToExpectedPlusLead() {
        val fs = FollowSync(initialSeekLeadMs = 80)
        val d = fs.decide(leader(true, 30_000, 10_000), FollowSync.Local("-1_2", true, false, 29_000), 12_000, 0)
        // expected = 30_000 + 2_000 = 32_000; drift = -3_000
        assertEquals(32_080L, d.seekTo)
        assertNull(d.setPlaying)
    }

    @Test fun cooldown_preventsSeekLoops_thenLeadAdapts() {
        val fs = FollowSync(initialSeekLeadMs = 100)
        fs.decide(leader(true, 0, 0), FollowSync.Local("-1_2", true, false, 5_000), 0, 0) // seek at t=0
        val soon = fs.decide(leader(true, 0, 0), FollowSync.Local("-1_2", true, false, 400), 1_000, 0)
        assertNull(soon.seekTo)
        // 2 s later we are 300 ms behind: lead grows by 300 and we re-seek.
        val later = fs.decide(leader(true, 0, 0), FollowSync.Local("-1_2", true, false, 1_700), 2_000, 0)
        assertEquals(400L, fs.seekLeadMs)
        assertEquals(2_400L, later.seekTo)
    }

    @Test fun pausedLeader_pausesAndAlignsExactly() {
        val fs = FollowSync()
        val d = fs.decide(leader(false, 50_000, 0), FollowSync.Local("-1_2", true, false, 40_000), 99_999, 0)
        assertEquals(false, d.setPlaying)
        assertEquals(50_000L, d.seekTo)
    }

    @Test fun loadingFollower_waits() {
        val fs = FollowSync()
        val d = fs.decide(leader(true, 0, 0), FollowSync.Local("-1_2", false, true, 0), 5_000, 0)
        assertTrue(d.isNoop)
    }

    @Test fun localLeaderTrack_isBlocked() {
        val fs = FollowSync()
        val d = fs.decide(leader(true, 0, 0, TrackDto(""), local = true), FollowSync.Local("-1_2", true, false, 0), 0, 0)
        assertTrue(d.localTrackBlocked)
        assertEquals(false, d.setPlaying)
        assertNull(d.switchTrack)
    }

    @Test fun expectedPosition_clampsToDuration() {
        val fs = FollowSync()
        assertEquals(200_000L, fs.expectedPosition(leader(true, 199_000, 0), 10_000, 0))
    }
}

class SyncCodecTest {
    @Test fun stateMessage_roundTripsThroughSignedFrame() {
        val msg = StateMsg(
            reason = "change",
            track = TrackDto("-2001_456", "Группа крови", "Кино", 285_000, "https://x/c.jpg"),
            playing = true, positionMs = 61_234, atMs = 1_727_270_001_000, queueIndex = 3, queueLength = 20,
            repeat = 1, shuffle = false
        )
        val key = ByteArray(32) { it.toByte() }
        val tx = SecureChannel(key, "s", "a", "b")
        val rx = SecureChannel(key, "s", "b", "a")
        val line = SyncProtocol.toJson(tx.sign(SyncProtocol.toJson(msg), 1_000))
        assertFalse(line.contains('\n'))
        val frame = SecureChannel.parseFrame(SyncProtocol.parseObject(line)!!)!!
        val v = rx.verify(frame, 1_000) as SecureChannel.Verify.Ok
        val o = SyncProtocol.parseObject(v.payload)!!
        assertEquals("state", o.get("t").asString)
        assertEquals("Группа крови", o.getAsJsonObject("track").get("title").asString)
        assertEquals(61_234L, o.get("positionMs").asLong)
        assertEquals(1, o.get("repeat").asInt)
    }

    @Test fun readLineLimited_splitsAndBounds() {
        val input = "{\"a\":1}\r\n{\"b\":2}\n".byteInputStream()
        assertEquals("{\"a\":1}", readLineLimited(input))
        assertEquals("{\"b\":2}", readLineLimited(input))
        assertNull(readLineLimited(input))
        val big = ("x".repeat(100) + "\n").byteInputStream()
        try {
            readLineLimited(big, 10)
            throw AssertionError("expected FrameTooLargeException")
        } catch (_: FrameTooLargeException) {
        }
    }

    @Test fun queueWindow_dropsLocalTracksAndKeepsCurrent() {
        fun t(id: String) = com.katplus.app.data.remote.model.TrackObject(id, id, "a", 1000, "", null)
        val q = listOf(t("1_1"), t("local:abc"), t("1_2"), t("1_3"))
        val (tracks, idx) = QueueWindow.build(q, 2)!!
        assertEquals(listOf("1_1", "1_2", "1_3"), tracks.map { it.id })
        assertEquals(1, idx)
        assertNull(QueueWindow.build(q, 1))
    }

    @Test fun sanitize_movesIndexPastUnplayableStart() {
        val (list, idx) = QueueWindow.sanitize(listOf(TrackDto("1_1"), TrackDto("local:x"), TrackDto("1_3")), 1)!!
        assertEquals(listOf("1_1", "1_3"), list.map { it.id })
        assertEquals(1, idx)
        assertNull(QueueWindow.sanitize(listOf(TrackDto("local:x")), 0))
        assertNotNull(QueueWindow.sanitize(listOf(TrackDto("-5_7")), 0))
    }
}
