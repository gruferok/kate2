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

    @Test fun failedSwitch_backsOffThenGivesUp() {
        val fs = FollowSync()
        val l = leader(true, 0, 0)
        fun local(loading: Boolean) = FollowSync.Local("other", false, loading, 0, playWhenReady = false)
        assertEquals(track, fs.decide(l, local(false), 0, 0).switchTrack)      // attempt 1
        assertTrue(fs.decide(l, local(true), 500, 0).isNoop)                   // resolving the URL
        assertTrue(fs.decide(l, local(false), 2_000, 0).isNoop)                // failed: no hot retry
        assertTrue(fs.decide(l, local(false), 9_999, 0).isNoop)
        assertEquals(track, fs.decide(l, local(false), 10_000, 0).switchTrack) // attempt 2 after 10 s
        assertTrue(fs.decide(l, local(false), 12_000, 0).isNoop)
        assertTrue(fs.decide(l, local(false), 29_999, 0).isNoop)               // backoff doubled to 20 s
        assertEquals(track, fs.decide(l, local(false), 30_000, 0).switchTrack) // attempt 3
        assertEquals(FollowSync.Stop.SWITCH_FAILED, fs.decide(l, local(false), 31_000, 0).stop)
    }

    @Test fun successfulSwitch_resetsFailureCount() {
        val fs = FollowSync()
        val l2 = leader(true, 0, 0)
        val l3 = leader(true, 0, 0, TrackDto("-1_3", "U", "A", 100_000))
        fun other() = FollowSync.Local("other", false, false, 0, playWhenReady = false)
        fs.decide(l2, other(), 0, 0)      // attempt
        fs.decide(l2, other(), 1_000, 0)  // failure 1
        fs.decide(l2, other(), 10_000, 0) // attempt 2
        fs.decide(l2, FollowSync.Local("-1_2", false, false, 0, playWhenReady = false), 11_000, 0) // landed
        assertEquals("-1_3", fs.decide(l3, other(), 12_000, 0).switchTrack?.id) // new id: no backoff
        fs.decide(l3, other(), 13_000, 0) // failure 1 (not 2)
        assertEquals("-1_3", fs.decide(l3, other(), 22_000, 0).switchTrack?.id)
        assertNull(fs.decide(l3, other(), 23_000, 0).stop) // failure 2 of 3
    }

    @Test fun playPause_isEdgeTriggeredOnTheLeader() {
        val fs = FollowSync()
        // On the track, intent "play" but no audio yet (buffering): nothing to re-issue.
        val stalled = FollowSync.Local("-1_2", false, false, 0, playWhenReady = true, durationMs = 200_000)
        assertNull(fs.decide(leader(true, 0, 0), stalled, 0, 0).setPlaying)
        assertNull(fs.decide(leader(true, 0, 0), stalled, 2_000, 0).setPlaying)
        // Leader pauses -> exactly one pause; its next heartbeats change nothing.
        assertEquals(false, fs.decide(leader(false, 1_000, 1_000), stalled, 3_000, 0).setPlaying)
        val idle = FollowSync.Local("-1_2", false, false, 1_000, playWhenReady = false, durationMs = 200_000)
        assertNull(fs.decide(leader(false, 1_000, 1_000), idle, 5_000, 0).setPlaying)
        // Leader resumes -> one play.
        assertEquals(true, fs.decide(leader(true, 1_000, 7_000), idle, 7_000, 0).setPlaying)
    }

    @Test fun localPauseNotFromUs_stopsFollowing() {
        val fs = FollowSync()
        val playing = FollowSync.Local("-1_2", true, false, 10_000, durationMs = 200_000)
        assertTrue(fs.decide(leader(true, 10_000, 0), playing, 0, 0).isNoop)
        // Headphones unplugged mid-track: intent drops to pause while the leader plays on.
        val unplugged = FollowSync.Local("-1_2", false, false, 11_000, playWhenReady = false, durationMs = 200_000)
        assertEquals(FollowSync.Stop.LOCAL_PAUSE, fs.decide(leader(true, 10_000, 0), unplugged, 1_000, 0).stop)
    }

    @Test fun ownEndOfTrackPause_isNotAUserPause() {
        val fs = FollowSync()
        val l = leader(true, 199_000, 0) // track is 200 s long
        assertTrue(fs.decide(l, FollowSync.Local("-1_2", true, false, 199_000, durationMs = 200_000), 0, 0).isNoop)
        // Our single-item follow queue ended first: the VM rewound to 0 and paused.
        val ended = FollowSync.Local("-1_2", false, false, 0, playWhenReady = false, durationMs = 200_000)
        val d = fs.decide(l, ended, 1_500, 0)
        assertNull(d.stop)
        assertTrue(d.isNoop) // waits for the leader's next track instead of replaying this one
        // Leader restarts the same track (repeat one): play again.
        assertEquals(true, fs.decide(leader(true, 0, 2_000), ended, 2_000, 0).setPlaying)
    }

    @Test fun invalidLeaderId_isTreatedLikeLocalTrack() {
        val fs = FollowSync()
        val d = fs.decide(leader(true, 0, 0, TrackDto("../x", "T")), FollowSync.Local("-1_2", true, false, 0), 0, 0)
        assertTrue(d.localTrackBlocked)
        assertNull(d.switchTrack)
        assertEquals(false, d.setPlaying)
    }

    @Test fun outputLatency_slowerOutputRunsAhead() {
        val fs = FollowSync(initialSeekLeadMs = 100)
        // Leader outputs after 30 ms, we after 230 ms: our player must run 200 ms ahead.
        val d = fs.decide(
            FollowSync.Leader(track, false, true, 30_000, 10_000, outLatencyMs = 30),
            FollowSync.Local("other", true, false, 0, outLatencyMs = 230),
            10_000, 0
        )
        assertEquals(30_000L + 200 + 100, d.seekTo)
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

    @Test fun deepNesting_isRejectedWithoutStackOverflow() {
        // ~60k '[' used to overflow Gson's recursive parser and kill the process.
        assertNull(SyncProtocol.parseObject("[".repeat(60_000)))
        assertNull(SyncProtocol.parseObject("{\"a\":".repeat(65) + "1" + "}".repeat(65)))
        assertNotNull(SyncProtocol.parseObject("{\"a\":".repeat(64) + "1" + "}".repeat(64)))
    }

    @Test fun depthScan_ignoresBracketsInsideStrings() {
        val deep = "[".repeat(200)
        assertNotNull(SyncProtocol.parseObject("{\"p\":\"$deep\"}"))
        // An escaped quote does not end the string.
        assertNotNull(SyncProtocol.parseObject("{\"p\":\"\\\"$deep\"}"))
        // An escaped backslash does not escape the closing quote.
        val s = "{\"a\":\"\\\\\",\"b\":[[1]]}"
        assertTrue(SyncProtocol.jsonDepthExceeds(s, 2))
        assertFalse(SyncProtocol.jsonDepthExceeds(s, 3))
    }

    @Test fun leadAndLatencyFields_onTheWire() {
        val lead = SyncProtocol.parseObject(SyncProtocol.toJson(LeadMsg(id = "a1", on = true)))!!
        assertEquals("lead", lead.get("t").asString)
        assertEquals("a1", lead.get("id").asString)
        assertTrue(lead.get("on").asBoolean)
        val state = SyncProtocol.parseObject(SyncProtocol.toJson(StateMsg(
            reason = "change", track = null, playing = false, positionMs = 0, atMs = 0,
            queueIndex = -1, queueLength = 0, repeat = 0, shuffle = false, outLatencyMs = 180
        )))!!
        assertEquals(180, state.get("outLatencyMs").asInt)
    }

    @Test fun sanitize_movesIndexPastUnplayableStart() {
        val (list, idx) = QueueWindow.sanitize(listOf(TrackDto("1_1"), TrackDto("local:x"), TrackDto("1_3")), 1)!!
        assertEquals(listOf("1_1", "1_3"), list.map { it.id })
        assertEquals(1, idx)
        assertNull(QueueWindow.sanitize(listOf(TrackDto("local:x")), 0))
        assertNotNull(QueueWindow.sanitize(listOf(TrackDto("-5_7")), 0))
    }
}
