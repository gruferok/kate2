package com.katplus.app.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.katplus.app.data.remote.model.TrackObject

/**
 * Wire contract of docs/lan-sync-protocol.md (v1). Field names ARE the wire
 * format (Gson reflection, R8 is off for this app) — do not rename.
 */
object SyncProtocol {
    const val VERSION = 1
    const val APP_TAG = "emo-sync"
    const val DISCOVERY_PORT = 47801
    const val TCP_PORT = 47802
    const val MAX_LINE_BYTES = 65536
    const val MAX_DATAGRAM_BYTES = 2048
    const val BEACON_INTERVAL_MS = 3_000L
    const val PEER_EXPIRY_MS = 10_000L
    const val HEARTBEAT_MS = 2_000L
    const val READY_IDLE_TIMEOUT_MS = 60_000L
    const val UNAUTH_TIMEOUT_MS = 180_000L
    const val HELLO_TIMEOUT_MS = 10_000L
    const val TS_WINDOW_MS = 120_000L
    /** Pairing code TTL: 5 minutes from generation (docs section 4). */
    const val PAIR_CODE_TTL_MS = 300_000L
    const val MAX_PAIR_ATTEMPTS = 3
    /** Pairing handshake version carried in `pv` (pair_request/pair_challenge). */
    const val PAIRING_VERSION = 2
    const val MAX_QUEUE_TRACKS = 150
    const val QUEUE_BEFORE = 50
    const val PLATFORM = "android"
    /** Max `[`/`{` nesting of any received line (docs section 0). Our own messages use 3. */
    const val MAX_JSON_DEPTH = 64
    /** Upper bound accepted for a peer's `outLatencyMs`; anything above is bogus. */
    const val MAX_OUT_LATENCY_MS = 5_000

    private val VK_ID = Regex("^-?\\d+_\\d+$")
    fun isRemotePlayableId(id: String?): Boolean = id != null && VK_ID.matches(id)
    fun isLocalId(id: String?): Boolean = id?.startsWith("local:") == true

    val gson: Gson = Gson()

    /**
     * True when [s] nests arrays/objects deeper than [max]. Brackets inside
     * string literals don't count. A linear scan with no allocation, so it is
     * safe to run on untrusted pre-auth input before the real parser.
     */
    fun jsonDepthExceeds(s: String, max: Int = MAX_JSON_DEPTH): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in s) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[', '{' -> if (++depth > max) return true
                ']', '}' -> if (depth > 0) depth--
            }
        }
        return false
    }

    // Instance parse(): the Gson pulled in by converter-gson 2.9.0 predates the
    // static JsonParser.parseString.
    //
    // That Gson parses recursively, so a pre-auth line of ~60k '[' overflows
    // the stack. StackOverflowError is an Error, not an Exception, and would
    // kill the whole process — hence the depth pre-check AND catching
    // Throwable here (any failure is just bad_json to the caller).
    @Suppress("DEPRECATION")
    fun parseObject(line: String): JsonObject? {
        if (jsonDepthExceeds(line)) return null
        return try {
            val el = JsonParser().parse(line)
            if (el.isJsonObject) el.asJsonObject else null
        } catch (_: Throwable) {
            null
        }
    }

    fun toJson(any: Any): String = gson.toJson(any)
}

object ErrorCodes {
    const val BAD_JSON = "bad_json"
    const val FRAME_TOO_LARGE = "frame_too_large"
    const val UNSUPPORTED_VERSION = "unsupported_version"
    const val NOT_PAIRED = "not_paired"
    const val AUTH_FAILED = "auth_failed"
    const val BAD_FRAME = "bad_frame"
    const val BAD_MAC = "bad_mac"
    const val REPLAY = "replay"
    const val DUPLICATE_CONNECTION = "duplicate_connection"
    const val PAIR_BAD_PIN = "pair_bad_pin"
    const val PAIR_LOCKED = "pair_locked"
    const val PAIR_EXPIRED = "pair_expired"
    const val PAIR_BUSY = "pair_busy"
    const val PAIR_REJECTED = "pair_rejected"
    const val PAIR_INCOMPATIBLE = "pair_incompatible"
    const val UNKNOWN_TYPE = "unknown_type"
    const val BAD_REQUEST = "bad_request"
    const val NOT_READY = "not_ready"
    const val LOCAL_TRACK = "local_track"
    const val NOTHING_PLAYING = "nothing_playing"
    /** `lead on` refused: the sender already follows us and the 6.9 tie-break keeps that direction. */
    const val MUTUAL_FOLLOW = "mutual_follow"

    fun describe(code: String?): String = when (code) {
        NOT_PAIRED -> "Устройство забыло сопряжение — сопрягите заново"
        AUTH_FAILED, BAD_MAC -> "Ошибка проверки подлинности"
        PAIR_BAD_PIN -> "Неверный код сопряжения"
        PAIR_LOCKED -> "Слишком много неверных попыток"
        PAIR_EXPIRED -> "Код сопряжения устарел, начните заново"
        PAIR_BUSY -> "Устройство уже сопрягается с другим"
        PAIR_REJECTED -> "Устройство сейчас не принимает сопряжение"
        PAIR_INCOMPATIBLE -> "Версия сопряжения не совпадает — обновите EMO на обоих устройствах"
        NOT_READY -> "Плеер на другом устройстве недоступен"
        LOCAL_TRACK -> "Локальный трек недоступен на другом устройстве"
        NOTHING_PLAYING -> "На другом устройстве ничего не играет"
        UNSUPPORTED_VERSION -> "Несовместимая версия протокола"
        MUTUAL_FOLLOW -> "Устройство уже следует за вами"
        // An older peer that predates e.g. `lead`.
        UNKNOWN_TYPE -> "Устройство не поддерживает эту функцию — обновите приложение"
        else ->"Ошибка синхронизации: ${code ?: "неизвестно"}"
    }
}

data class TrackDto(
    val id: String,
    val title: String? = null,
    val artist: String? = null,
    val durationMs: Long? = null,
    val coverUrl: String? = null
) {
    fun toTrackObject(): TrackObject = TrackObject(
        id = id,
        title = title,
        artist = artist,
        duration = durationMs ?: 0L,
        coverUrl = coverUrl ?: "",
        // Deliberately null: stream URLs never cross the LAN, the receiving
        // device resolves its own via repository.getStreamUrl.
        streamUrl = null
    )

    companion object {
        fun from(t: TrackObject): TrackDto? {
            val id = t.id ?: return null
            if (!SyncProtocol.isRemotePlayableId(id)) return null
            return TrackDto(
                id = id,
                title = t.title,
                artist = t.artist,
                durationMs = t.duration ?: 0L,
                coverUrl = t.coverUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
            )
        }

        /** Display-only dto for a local: track (not playable remotely). */
        fun displayOnly(t: TrackObject): TrackDto = TrackDto(
            id = "",
            title = t.title,
            artist = t.artist,
            durationMs = t.duration ?: 0L,
            coverUrl = null
        )
    }
}

// ── Plain (unsigned) lines ───────────────────────────────────────────────────

data class BeaconMsg(
    val t: String = "beacon",
    val v: Int = SyncProtocol.VERSION,
    val app: String = SyncProtocol.APP_TAG,
    val deviceId: String,
    val name: String,
    val platform: String = SyncProtocol.PLATFORM,
    val tcpPort: Int,
    val probe: Boolean = false
)

data class HelloMsg(
    val t: String = "hello",
    val v: Int = SyncProtocol.VERSION,
    val deviceId: String,
    val name: String,
    val platform: String = SyncProtocol.PLATFORM,
    val appVersion: String,
    val nonce: String,
    val paired: Boolean,
    val ts: Long
)

data class PairRequestMsg(val t: String = "pair_request", val nonce: String, val pv: Int? = SyncProtocol.PAIRING_VERSION)
data class PairChallengeMsg(val t: String = "pair_challenge", val nonce: String, val pv: Int? = SyncProtocol.PAIRING_VERSION)
data class PairConfirmMsg(val t: String = "pair_confirm", val proof: String)
data class PairOkMsg(val t: String = "pair_ok", val proof: String)
data class ErrorMsg(val t: String = "error", val code: String, val message: String? = null)
data class ByeMsg(val t: String = "bye")

/** Envelope of every authenticated line. `p` is the inner message as a JSON string. */
data class SignedFrame(val seq: Long, val ts: Long, val p: String, val mac: String)

// ── Inner (signed) messages ─────────────────────────────────────────────────

data class AuthMsg(val t: String = "auth")
data class PingMsg(val t: String = "ping", val t0: Long)
data class PongMsg(val t: String = "pong", val t0: Long, val t1: Long, val t2: Long)
data class SubscribeMsg(val t: String = "subscribe", val on: Boolean)
data class FollowMsg(val t: String = "follow", val on: Boolean)
/** Sent by the would-be LEADER: "start/stop following me" (docs 6.10). */
data class LeadMsg(val t: String = "lead", val id: String? = null, val on: Boolean)
data class HandoffPullMsg(val t: String = "handoff_pull", val id: String)
data class ResultMsg(
    val t: String = "result",
    val ref: String,
    val ok: Boolean,
    val code: String? = null,
    val message: String? = null
)

data class CmdMsg(
    val t: String = "cmd",
    val id: String? = null,
    val action: String,
    val positionMs: Long? = null
) {
    companion object {
        const val PLAY = "play"
        const val PAUSE = "pause"
        const val TOGGLE = "toggle"
        const val NEXT = "next"
        const val PREV = "prev"
        const val SEEK = "seek"
    }
}

data class StateMsg(
    val t: String = "state",
    val reason: String,
    val track: TrackDto?,
    val playing: Boolean,
    val positionMs: Long,
    val atMs: Long,
    val queueIndex: Int,
    val queueLength: Int,
    val repeat: Int,
    val shuffle: Boolean,
    val localTrack: Boolean = false,
    /** Sender's audio output latency in ms, >= 0 (docs 6.5 / 6.9). */
    val outLatencyMs: Int = 0
)

data class PlayQueueMsg(
    val t: String = "play_queue",
    val id: String? = null,
    val reason: String,
    val tracks: List<TrackDto>,
    val index: Int,
    val positionMs: Long,
    val atMs: Long,
    val live: Boolean
)

object QueueWindow {
    /**
     * Picks at most [SyncProtocol.MAX_QUEUE_TRACKS] playable tracks around the
     * current slot (local: ones dropped). Returns null when the CURRENT track
     * itself can't be played remotely — the caller reports local_track.
     */
    fun build(
        queue: List<TrackObject>,
        currentIndex: Int,
        maxTracks: Int = SyncProtocol.MAX_QUEUE_TRACKS,
        before: Int = SyncProtocol.QUEUE_BEFORE
    ): Pair<List<TrackDto>, Int>? {
        if (currentIndex !in queue.indices) return null
        TrackDto.from(queue[currentIndex]) ?: return null
        val start = (currentIndex - before).coerceAtLeast(0)
        val end = (start + maxTracks).coerceAtMost(queue.size)
        val out = ArrayList<TrackDto>()
        var idx = 0
        for (i in start until end) {
            val dto = TrackDto.from(queue[i]) ?: continue
            if (i == currentIndex) idx = out.size
            out.add(dto)
        }
        return out to idx
    }

    /** Drop entries that can't be played here, keeping [index] pointing at the same track. */
    fun sanitize(tracks: List<TrackDto>, index: Int): Pair<List<TrackDto>, Int>? {
        val out = ArrayList<TrackDto>()
        var newIndex = -1
        tracks.forEachIndexed { i, t ->
            if (SyncProtocol.isRemotePlayableId(t.id)) {
                if (i == index) newIndex = out.size
                out.add(t)
            } else if (i == index) {
                // Requested start is unplayable; start at the next playable one.
                newIndex = out.size
            }
        }
        if (out.isEmpty()) return null
        return out to newIndex.coerceIn(0, out.size - 1)
    }
}
