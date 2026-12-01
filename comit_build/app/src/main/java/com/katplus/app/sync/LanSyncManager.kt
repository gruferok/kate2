@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.katplus.app.sync

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.google.gson.JsonObject
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.entity.TrackEntity
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

enum class LinkState { OFFLINE, DISCOVERED, CONNECTING, CONNECTED, READY }

data class RemoteNowPlaying(
    val track: TrackDto?,
    val localTrack: Boolean,
    val playing: Boolean,
    val positionMs: Long,
    /** Peer clock. */
    val atMs: Long,
    /** Local [SyncClock] time the state arrived — for simple UI extrapolation. */
    val receivedAtMs: Long,
    val queueIndex: Int,
    val queueLength: Int,
    /** Peer's audio output latency (docs 6.5), already clamped to a sane range. */
    val outLatencyMs: Long = 0L
) {
    fun positionAt(localNowMs: Long): Long {
        val p = positionMs + if (playing) (localNowMs - receivedAtMs) else 0L
        val d = track?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        return p.coerceIn(0L, d)
    }
}

data class SyncPeer(
    val deviceId: String,
    val name: String,
    val platform: String,
    val host: String?,
    val port: Int?,
    val paired: Boolean,
    val link: LinkState,
    val nowPlaying: RemoteNowPlaying?,
    val iFollow: Boolean,
    val followsMe: Boolean,
    val clockOffsetMs: Long?,
    val rttMs: Long?
)

sealed class PairingUi {
    object Idle : PairingUi()
    data class Working(val text: String) : PairingUi()
    /** Responder: show this pairing code. */
    data class ShowPin(val peerName: String, val code: String) : PairingUi()
    /** Requester: ask the user for the code shown on [peerName]. */
    data class EnterPin(val peerName: String, val error: String? = null) : PairingUi()
    /**
     * K-27: [fingerprint] is the short-auth-string of the new key — the user
     * must see the SAME six digits on both devices (a spoofed beacon produces
     * a different key, and the digits won't match).
     */
    data class Done(val peerName: String, val fingerprint: String = "") : PairingUi()
    data class Failed(val message: String) : PairingUi()
}

/**
 * LAN playback sync with the desktop app (docs/lan-sync-protocol.md).
 *
 * Process-wide singleton: sockets must outlive Activity recreation, while the
 * player itself is reached through [SyncPlayerBridge], which the (single)
 * MusicViewModel attaches. With no VM attached (task swiped, service still
 * playing) remote commands are answered with `not_ready` — routing them into
 * HeadlessQueueController would need a second implementation of play_queue.
 *
 * Threading: every protocol handler runs on [serial] (one IO thread at a
 * time) so connection/pairing state needs no further locking; bridge calls
 * hop to Main because MediaController is main-thread only.
 */
@Singleton
class LanSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: PairedDeviceStore,
    private val logger: AppLogger,
    private val trackDao: TrackDao
) {
    // The handler is the last line of defence: without it any Throwable that
    // escapes a handler (an Error slips past `catch (Exception)`) reaches the
    // thread's default handler and kills the app, playback included.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> logger.e(TAG, "uncaught in LAN sync", e) }
    )
    private val serial = Dispatchers.IO.limitedParallelism(1)
    /**
     * runFollow suspends (player snapshot, applying the decision on Main), so
     * on [serial] two runs can interleave; the second would then decide on a
     * snapshot taken before the first one's track switch and count a bogus
     * switch failure.
     */
    private val followMutex = Mutex()

    val myId: String get() = store.deviceId
    val myName: String get() = store.deviceName

    private val conns = CopyOnWriteArrayList<PeerConnection>()
    private val discovered = ConcurrentHashMap<String, DiscoveredDevice>()
    private val nowPlaying = ConcurrentHashMap<String, RemoteNowPlaying>()
    private val lastConnectAttempt = ConcurrentHashMap<String, Long>()
    private val nextPingAt = ConcurrentHashMap<PeerConnection, Long>()
    private val pendingOk = ConcurrentHashMap<String, String>()
    /**
     * Paired ids whose key the peer rejected (not_paired / auth_failed). We
     * stop auto-connecting to them — otherwise every 10 s dial ends in the
     * same failure and toast — until they are re-paired, forgotten, or
     * authenticate on a connection they open themselves.
     */
    private val authBlocked: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _peers = MutableStateFlow<List<SyncPeer>>(emptyList())
    val peers: StateFlow<List<SyncPeer>> = _peers.asStateFlow()

    private val _pairing = MutableStateFlow<PairingUi>(PairingUi.Idle)
    val pairing: StateFlow<PairingUi> = _pairing.asStateFlow()

    private val _followingPeerId = MutableStateFlow<String?>(null)
    val followingPeerId: StateFlow<String?> = _followingPeerId.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    @Volatile private var bridge: SyncPlayerBridge? = null
    @Volatile private var foreground = false
    @Volatile private var lastLocalPlaying = false
    @Volatile private var pairingConn: PeerConnection? = null
    @Volatile private var followSync: FollowSync? = null
    @Volatile private var lastBlockedNotice: String? = null

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var maintenanceJob: Job? = null
    private var stopJob: Job? = null

    private val discovery = LanDiscovery(
        context = context,
        logger = logger,
        scope = scope,
        selfId = { myId },
        beaconFactory = { probe ->
            BeaconMsg(deviceId = myId, name = myName, tcpPort = server?.localPort ?: SyncProtocol.TCP_PORT, probe = probe)
        },
        onBeacon = { dev, _ -> scope.launch(serial) { onBeacon(dev) } }
    )

    // ── Lifecycle ───────────────────────────────────────────────────────────

    fun setForeground(fg: Boolean) {
        foreground = fg
        scope.launch(serial) { evaluateRunState() }
    }

    fun attachPlayer(b: SyncPlayerBridge) {
        bridge = b
    }

    fun detachPlayer(b: SyncPlayerBridge) {
        if (bridge !== b) return
        bridge = null
        // Without a player there is nothing left to mirror the leader into,
        // and lastLocalPlaying would otherwise keep the listener (and the
        // "session active" state) alive forever after the VM is gone.
        scope.launch(serial) {
            if (bridge != null) return@launch // a newer VM attached meanwhile
            stopFollowInternal(notifyLeader = true)
            lastLocalPlaying = false
            evaluateRunState()
        }
    }

    private fun hasActiveSession(): Boolean {
        val ready = conns.any { it.phase == PeerConnection.Phase.READY }
        return _followingPeerId.value != null ||
            conns.any { it.phase == PeerConnection.Phase.READY && it.peerFollowsMe } ||
            (ready && lastLocalPlaying)
    }

    private fun evaluateRunState() {
        val session = hasActiveSession()
        val wantServer = foreground || session
        val wantDiscovery = foreground || _followingPeerId.value != null
        if (wantServer) {
            stopJob?.cancel(); stopJob = null
            startServer()
        } else if (server != null && stopJob == null) {
            // Grace period: a quick app switch must not tear down live links.
            stopJob = scope.launch(serial) {
                delay(30_000)
                if (!foreground && !hasActiveSession()) stopAll()
                stopJob = null
            }
        }
        if (wantDiscovery) discovery.start() else discovery.stop()
    }

    private fun startServer() {
        if (server != null) return
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(SyncProtocol.TCP_PORT))
            }
        } catch (e: Exception) {
            logger.w(TAG, "bind ${SyncProtocol.TCP_PORT} failed, using ephemeral: ${e.message}")
            try { ServerSocket(0) } catch (e2: Exception) {
                logger.w(TAG, "server socket failed", e2)
                return
            }
        }
        server = ss
        _running.value = true
        logger.i(TAG, "listening on ${ss.localPort} id=$myId")
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                // Only PRE-AUTH links are bounded (docs 3.3), and per source
                // address: a global 8 turned away legitimate peers whenever many
                // devices reconnected at once. Ready links are unlimited.
                val host = s.inetAddress?.hostAddress
                val unauth = conns.filter { it.phase != PeerConnection.Phase.READY }
                if (unauth.size >= MAX_PREAUTH_TOTAL || unauth.count { it.remoteHost == host } >= MAX_PREAUTH_PER_HOST) {
                    runCatching { s.close() }; continue
                }
                runCatching { s.tcpNoDelay = true }
                register(PeerConnection(s, isClient = false))
            }
        }
        maintenanceJob = scope.launch(serial) {
            var tick = 0
            while (isActive) {
                delay(1_000)
                maintenance(tick++)
            }
        }
    }

    private fun stopAll() {
        logger.i(TAG, "stopping LAN sync")
        discovery.stop()
        acceptJob?.cancel(); acceptJob = null
        maintenanceJob?.cancel(); maintenanceJob = null
        runCatching { server?.close() }
        server = null
        conns.forEach { c ->
            if (c.phase == PeerConnection.Phase.READY) c.sendSigned(ByeMsg())
            closeConn(c)
        }
        discovered.clear()
        _running.value = false
        publish()
    }

    // ── Local player → peers ──────────────────────────────────────────────────

    /** Called by the VM on the main thread whenever track/play state/queue/seek changes. */
    fun onLocalStateChanged(reason: String) {
        val b = bridge ?: return
        val snap = runCatching { b.snapshot() }.getOrNull() ?: return
        val wasPlaying = lastLocalPlaying
        lastLocalPlaying = snap.playing
        val msg = buildState(snap, reason)
        scope.launch(serial) {
            conns.filter { it.phase == PeerConnection.Phase.READY && it.peerSubscribed }.forEach { it.sendSigned(msg) }
            if (wasPlaying != snap.playing) evaluateRunState()
            if (_followingPeerId.value != null) runFollow()
        }
    }

    private fun buildState(snap: LocalPlayback, reason: String): StateMsg {
        val t = snap.track
        val local = SyncProtocol.isLocalId(t?.id)
        val dto = t?.let { if (local) TrackDto.displayOnly(it) else TrackDto.from(it) }
        return StateMsg(
            reason = reason,
            track = dto,
            playing = snap.playing,
            positionMs = snap.positionMs,
            atMs = snap.sampledAtMs,
            queueIndex = snap.queueIndex,
            queueLength = snap.queue.size,
            repeat = snap.repeat,
            shuffle = snap.shuffle,
            localTrack = local,
            outLatencyMs = outLatencyMs()
        )
    }

    private suspend fun snapshotOnMain(): LocalPlayback? {
        val b = bridge ?: return null
        return withContext(Dispatchers.Main) { runCatching { b.snapshot() }.getOrNull() }
    }

    private suspend fun sendState(c: PeerConnection, reason: String) {
        val snap = snapshotOnMain()
        if (snap == null) {
            c.sendSigned(StateMsg(reason = reason, track = null, playing = false, positionMs = 0, atMs = SyncClock.now(),
                queueIndex = -1, queueLength = 0, repeat = 0, shuffle = false, outLatencyMs = outLatencyMs()))
            return
        }
        c.sendSigned(buildState(snap, reason))
    }

    // ── Maintenance ─────────────────────────────────────────────────────────

    private suspend fun maintenance(tick: Int) {
        val now = SyncClock.now()
        var changed = false
        discovered.values.filter { now - it.lastSeenMs > SyncProtocol.PEER_EXPIRY_MS }.forEach {
            discovered.remove(it.deviceId); changed = true
        }
        for (c in conns) {
            val idle = now - c.lastReceivedAt.get()
            when (c.phase) {
                PeerConnection.Phase.READY -> if (idle > SyncProtocol.READY_IDLE_TIMEOUT_MS) closeConn(c)
                PeerConnection.Phase.HANDSHAKE -> if (now - c.createdAt > SyncProtocol.HELLO_TIMEOUT_MS) closeConn(c)
                else -> if (now - c.createdAt > SyncProtocol.UNAUTH_TIMEOUT_MS) closeConn(c)
            }
            if (c.phase == PeerConnection.Phase.READY) {
                val due = nextPingAt[c] ?: 0L
                if (now >= due) {
                    c.sendSigned(PingMsg(t0 = SyncClock.now()))
                    val involved = _followingPeerId.value == c.peerId || c.peerFollowsMe
                    nextPingAt[c] = now + if (involved) 10_000L else 20_000L
                }
            }
        }
        // Pairing-code expiry on the responder side (code + session burned).
        pairingConn?.let { pc ->
            val pr = pc.pairResponder
            if (!pc.isPairRequester && pr != null && pr.isExpired(now)) {
                pc.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_EXPIRED))
                _pairing.value = PairingUi.Failed("Код сопряжения устарел — начните заново")
                pairingConn = null
                pc.burnPairingState()
                closeConn(pc)
            }
        }
        // Heartbeat: only while playing and somebody listens.
        if (tick % (SyncProtocol.HEARTBEAT_MS / 1000).toInt() == 0 && lastLocalPlaying) {
            val subs = conns.filter { it.phase == PeerConnection.Phase.READY && it.peerSubscribed }
            if (subs.isNotEmpty()) {
                snapshotOnMain()?.let { snap ->
                    lastLocalPlaying = snap.playing
                    val msg = buildState(snap, "heartbeat")
                    subs.forEach { it.sendSigned(msg) }
                }
            }
        }
        // Auto-connect to paired devices we can see but aren't linked with.
        if (foreground || hasActiveSession()) {
            for (d in discovered.values) {
                if (!store.isPaired(d.deviceId)) continue
                if (d.deviceId in authBlocked) continue
                // K-27: beacons are unauthenticated — a spoofed one must not
                // steer our auto-connect at an arbitrary LAN port (only the
                // fixed protocol port is trusted for unattended reconnects).
                if (d.tcpPort != SyncProtocol.TCP_PORT) continue
                if (liveConnFor(d.deviceId) != null) continue
                val last = lastConnectAttempt[d.deviceId] ?: 0L
                if (now - last < 10_000L) continue
                lastConnectAttempt[d.deviceId] = now
                scope.launch(Dispatchers.IO) {
                    // Random jitter so both sides don't dial each other at the same instant.
                    delay((0L..1_500L).random())
                    if (liveConnFor(d.deviceId) == null) connect(d.host, d.tcpPort, d.deviceId, forPairing = false)
                }
            }
        }
        if (changed || tick % 2 == 0) publish()
    }

    // ── Connections ─────────────────────────────────────────────────────────

    private fun liveConnFor(peerId: String): PeerConnection? =
        conns.firstOrNull { !it.isClosed && (it.peerId == peerId || (it.peerId == null && it.expectedPeerId == peerId)) }

    private fun readyConnFor(peerId: String): PeerConnection? =
        conns.firstOrNull { it.phase == PeerConnection.Phase.READY && it.peerId == peerId }

    private suspend fun connect(host: String, port: Int, expectedId: String?, forPairing: Boolean): PeerConnection? {
        return try {
            val s = withContext(Dispatchers.IO) {
                Socket().apply {
                    connect(InetSocketAddress(host, port), 4_000)
                    tcpNoDelay = true
                }
            }
            val c = PeerConnection(s, isClient = true)
            c.expectedPeerId = expectedId
            c.isPairRequester = forPairing
            register(c)
            c
        } catch (e: Exception) {
            logger.w(TAG, "connect $host:$port failed: ${e.message}")
            null
        }
    }

    private fun register(c: PeerConnection) {
        conns.add(c)
        c.startWriter(scope)
        c.sendPlain(
            HelloMsg(
                deviceId = myId,
                name = myName,
                appVersion = com.vkontakte.music.BuildConfig.VERSION_NAME,
                nonce = c.myNonce,
                paired = c.expectedPeerId?.let { store.isPaired(it) } ?: false,
                ts = SyncClock.now()
            )
        )
        scope.launch(Dispatchers.IO) {
            try {
                while (!c.isClosed) {
                    val line = c.readLine() ?: break
                    withContext(serial) { handleLine(c, line) }
                }
            } catch (_: FrameTooLargeException) {
                c.sendError(ErrorCodes.FRAME_TOO_LARGE)
            } catch (_: Exception) {
                // socket closed / reset
            } finally {
                withContext(serial) { closeConn(c) }
            }
        }
        scope.launch(serial) { publish() }
    }

    private fun closeConn(c: PeerConnection) {
        c.close()
        val removed = conns.remove(c)
        nextPingAt.remove(c)
        if (pairingConn === c) {
            pairingConn = null
            val st = _pairing.value
            if (st is PairingUi.ShowPin || st is PairingUi.EnterPin || st is PairingUi.Working) {
                _pairing.value = PairingUi.Failed("Соединение разорвано")
            }
        }
        val pid = c.peerId
        if (removed && pid != null && readyConnFor(pid) == null) {
            if (_followingPeerId.value == pid) {
                _followingPeerId.value = null
                followSync = null
                _messages.tryEmit("Связь с «${c.peerName ?: "устройством"}» потеряна — совместное прослушивание остановлено")
            }
            if (conns.none { it.peerId == pid && !it.isClosed }) nowPlaying.remove(pid)
        }
        if (removed) {
            publish()
            evaluateRunState()
        }
    }

    // ── Incoming lines ──────────────────────────────────────────────────────

    private suspend fun handleLine(c: PeerConnection, line: String) {
        if (c.isClosed) return
        c.lastReceivedAt.set(SyncClock.now())
        val obj = SyncProtocol.parseObject(line)
        if (obj == null) {
            c.sendError(ErrorCodes.BAD_JSON); closeConn(c); return
        }
        if (obj.has("mac")) handleSigned(c, obj) else handlePlain(c, obj)
    }

    private fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive }?.asString
    private fun JsonObject.long(k: String): Long? = try { get(k)?.takeIf { it.isJsonPrimitive }?.asLong } catch (_: Exception) { null }
    private fun JsonObject.int(k: String): Int? = try { get(k)?.takeIf { it.isJsonPrimitive }?.asInt } catch (_: Exception) { null }
    private fun JsonObject.bool(k: String): Boolean? = try { get(k)?.takeIf { it.isJsonPrimitive }?.asBoolean } catch (_: Exception) { null }

    private suspend fun handlePlain(c: PeerConnection, o: JsonObject) {
        when (o.str("t")) {
            "hello" -> onHello(c, o)
            "pair_request" -> onPairRequest(c, o)
            "pair_challenge" -> onPairChallenge(c, o)
            "pair_confirm" -> onPairConfirm(c, o)
            "pair_ok" -> onPairOk(c, o)
            "error" -> onError(c, o.str("code"), o.str("message"))
            "bye" -> closeConn(c)
            else -> {
                if (c.phase == PeerConnection.Phase.READY) c.sendError(ErrorCodes.BAD_FRAME)
                else c.sendPlain(ErrorMsg(code = ErrorCodes.NOT_PAIRED))
                closeConn(c)
            }
        }
    }

    private fun onHello(c: PeerConnection, o: JsonObject) {
        if (c.peerId != null) return
        if (o.int("v") != SyncProtocol.VERSION) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.UNSUPPORTED_VERSION)); closeConn(c); return
        }
        val id = o.str("deviceId")
        val nonce = o.str("nonce")
        if (id.isNullOrBlank() || id.length > 64 || nonce.isNullOrBlank() || id == myId) {
            closeConn(c); return
        }
        c.peerId = id
        c.peerName = o.str("name")?.take(64) ?: "Устройство"
        c.peerPlatform = o.str("platform")
        c.peerNonce = nonce
        // K-27: hello.ts is UNAUTHENTICATED — an attacker could poison the
        // clock offset and slide the signed-frame replay window. Seed only a
        // clamped hint; authenticated ping/pong samples take over right after.
        o.long("ts")?.let {
            val raw = it - SyncClock.now()
            if (raw in -HELLO_SEED_CLAMP_MS..HELLO_SEED_CLAMP_MS) c.clock.seed(raw)
        }
        // No store.rename here: hello is unauthenticated, so anyone could
        // relabel a paired device. onReady renames once the key checked out.

        if (c.isPairRequester) {
            c.phase = PeerConnection.Phase.UNAUTH
            beginPairRequest(c)
            publish()
            return
        }
        val key = store.keyFor(id)
        if (key != null) {
            startAuth(c, key)
        } else {
            c.phase = PeerConnection.Phase.UNAUTH
        }
        publish()
    }

    private fun startAuth(c: PeerConnection, key: ByteArray) {
        val sid = c.sid ?: return
        c.channel = SecureChannel(key, sid, myId, c.peerId!!)
        c.phase = PeerConnection.Phase.AUTHENTICATING
        c.sendSigned(AuthMsg())
        c.sentAuth = true
        if (c.receivedAuth) onReady(c)
    }

    private suspend fun handleSigned(c: PeerConnection, o: JsonObject) {
        val ch = c.channel
        if (ch == null) {
            // A pairing requester's peer may still hold an old key and try to
            // authenticate; ignore that instead of killing the pairing link.
            if (c.isPairRequester || pairingConn === c) return
            c.sendPlain(ErrorMsg(code = ErrorCodes.NOT_PAIRED)); closeConn(c); return
        }
        val frame = SecureChannel.parseFrame(o)
        if (frame == null) {
            c.sendError(ErrorCodes.BAD_FRAME); closeConn(c); return
        }
        when (val v = ch.verify(frame, SyncClock.now() + c.clock.offsetMs)) {
            is SecureChannel.Verify.Fatal -> {
                val code = if (!c.receivedAuth) ErrorCodes.AUTH_FAILED else v.code
                c.sendPlain(ErrorMsg(code = code))
                if (!c.receivedAuth) {
                    // Keys differ: every retry fails the same way, so stop
                    // dialling it and say so once, not every 10 s.
                    val pid = c.peerId
                    if (pid == null || authBlocked.add(pid)) {
                        _messages.tryEmit("«${c.peerName}»: ошибка проверки ключа — сопрягите заново")
                    }
                }
                closeConn(c)
            }
            is SecureChannel.Verify.Stale -> logger.w(TAG, "stale frame from ${c.peerName} ts=${v.ts}")
            is SecureChannel.Verify.Ok -> {
                val inner = SyncProtocol.parseObject(v.payload) ?: return
                val t = inner.str("t")
                if (!c.receivedAuth) {
                    if (t != "auth") { c.sendPlain(ErrorMsg(code = ErrorCodes.AUTH_FAILED)); closeConn(c); return }
                    c.receivedAuth = true
                    if (c.sentAuth) onReady(c)
                    return
                }
                dispatch(c, t, inner)
            }
        }
    }

    private fun onReady(c: PeerConnection) {
        if (c.phase == PeerConnection.Phase.READY) return
        c.phase = PeerConnection.Phase.READY
        val pid = c.peerId ?: return
        logger.i(TAG, "ready with ${c.peerName} ($pid) client=${c.isClient}")
        // Authenticated: the keys match again, and the name now comes from a
        // peer that proved it holds the pairing key.
        authBlocked.remove(pid)
        c.peerName?.let { store.rename(pid, it) }
        // Tie-break (docs 3.2): keep the link whose client id is smaller.
        val same = conns.filter { it.phase == PeerConnection.Phase.READY && it.peerId == pid }
        if (same.size > 1) {
            val winner = same.minWithOrNull(compareBy<PeerConnection> { it.clientId(myId) ?: "" }.thenByDescending { it.createdAt })!!
            same.filter { it !== winner }.forEach { loser ->
                loser.sendSigned(ErrorMsg(code = ErrorCodes.DUPLICATE_CONNECTION))
                closeConn(loser)
            }
            if (winner !== c) return
        }
        c.sendSigned(SubscribeMsg(on = true))
        if (_followingPeerId.value == pid) c.sendSigned(FollowMsg(on = true))
        scope.launch(serial) {
            repeat(4) {
                if (c.isClosed) return@launch
                c.sendSigned(PingMsg(t0 = SyncClock.now()))
                delay(250)
            }
            nextPingAt[c] = SyncClock.now() + 20_000L
        }
        publish()
        evaluateRunState()
    }

    private suspend fun dispatch(c: PeerConnection, t: String?, o: JsonObject) {
        val recvAt = SyncClock.now()
        when (t) {
            "ping" -> c.sendSigned(PongMsg(t0 = o.long("t0") ?: 0L, t1 = recvAt, t2 = SyncClock.now()))
            "pong" -> {
                val t0 = o.long("t0"); val t1 = o.long("t1"); val t2 = o.long("t2")
                if (t0 != null && t1 != null && t2 != null) c.clock.addSample(t0, t1, t2, recvAt)
            }
            "subscribe" -> {
                c.peerSubscribed = o.bool("on") ?: true
                if (c.peerSubscribed) sendState(c, "reply")
            }
            "follow" -> {
                val on = o.bool("on") ?: false
                c.peerFollowsMe = on
                if (on) {
                    c.peerSubscribed = true
                    sendState(c, "reply")
                    val pid = c.peerId
                    if (pid != null && _followingPeerId.value == pid) {
                        // Mutual follow (both pressed "Следовать" at once, or a
                        // peer sent `lead` without ending its own follow first).
                        // Each side would mirror the other forever. Tie-break
                        // (docs 6.9): the ordinally larger deviceId stops
                        // following; both apply it, so one direction survives.
                        if (myId > pid) {
                            stopFollowInternal(notifyLeader = true)
                            _messages.tryEmit("«${c.peerName}» тоже включил синхронизацию — теперь вы ведёте")
                        }
                    } else {
                        _messages.tryEmit("«${c.peerName}» слушает вместе с вами")
                    }
                }
                publish(); evaluateRunState()
            }
            "lead" -> onLead(c, o)
            "state" -> onState(c, o)
            "cmd" -> onCmd(c, o)
            "play_queue" -> onPlayQueue(c, o)
            "handoff_pull" -> onHandoffPull(c, o)
            "result" -> {
                val ref = o.str("ref")
                val msg = ref?.let { pendingOk.remove(it) }
                if (o.bool("ok") == true) {
                    msg?.let { _messages.tryEmit(it) }
                } else {
                    _messages.tryEmit(o.str("message")?.takeIf { it.isNotBlank() } ?: ErrorCodes.describe(o.str("code")))
                }
            }
            "error" -> onError(c, o.str("code"), o.str("message"))
            "bye" -> closeConn(c)
            "auth" -> Unit
            else -> o.str("id")?.let { c.sendSigned(ResultMsg(ref = it, ok = false, code = ErrorCodes.UNKNOWN_TYPE)) }
        }
    }

    private fun onError(c: PeerConnection, code: String?, message: String?) {
        if (pairingConn === c) {
            if (code == ErrorCodes.PAIR_BAD_PIN && c.isPairRequester) {
                _pairing.value = PairingUi.EnterPin(c.peerName ?: "устройство", "Неверный PIN, попробуйте ещё раз")
                return
            }
            pairingConn = null
            _pairing.value = PairingUi.Failed(ErrorCodes.describe(code))
            closeConn(c)
            return
        }
        logger.w(TAG, "peer error from ${c.peerName}: $code $message")
        var notify = code != ErrorCodes.DUPLICATE_CONNECTION
        if (code == ErrorCodes.NOT_PAIRED || code == ErrorCodes.AUTH_FAILED) {
            // The peer rejects our key; redialling can't fix that. Block
            // auto-connect and toast only the first time.
            val pid = c.peerId ?: c.expectedPeerId
            if (pid != null && !authBlocked.add(pid)) notify = false
        }
        if (notify) _messages.tryEmit("«${c.peerName ?: "устройство"}»: ${ErrorCodes.describe(code)}")
        if (code in FATAL_CODES) closeConn(c)
    }

    private suspend fun onState(c: PeerConnection, o: JsonObject) {
        val pid = c.peerId ?: return
        val trackObj = o.get("track")?.takeIf { it.isJsonObject }?.asJsonObject
        val rawTrack = trackObj?.let {
            TrackDto(
                id = it.str("id") ?: "",
                title = it.str("title"),
                artist = it.str("artist"),
                durationMs = it.long("durationMs"),
                coverUrl = it.str("coverUrl")
            )
        }
        // Anything but a VK "<owner>_<audio>" id (local:, garbage) is display
        // only: blank it so no later path feeds it to playTrack, Room or a
        // cover cache key, and treat it exactly like a local track.
        val playable = rawTrack != null && SyncProtocol.isRemotePlayableId(rawTrack.id)
        val track = if (rawTrack == null || playable) rawTrack else rawTrack.copy(id = "")
        nowPlaying[pid] = RemoteNowPlaying(
            track = track,
            localTrack = (o.bool("localTrack") ?: false) || (rawTrack != null && !playable),
            playing = o.bool("playing") ?: false,
            positionMs = o.long("positionMs") ?: 0L,
            atMs = o.long("atMs") ?: (SyncClock.now() + c.clock.offsetMs),
            receivedAtMs = SyncClock.now(),
            queueIndex = o.int("queueIndex") ?: -1,
            queueLength = o.int("queueLength") ?: 0,
            outLatencyMs = (o.long("outLatencyMs") ?: 0L).coerceIn(0L, SyncProtocol.MAX_OUT_LATENCY_MS.toLong())
        )
        publish()
        if (_followingPeerId.value == pid) runFollow()
    }

    private suspend fun onCmd(c: PeerConnection, o: JsonObject) {
        val id = o.str("id")
        val b = bridge
        if (b == null) {
            id?.let { c.sendSigned(ResultMsg(ref = it, ok = false, code = ErrorCodes.NOT_READY)) }
            return
        }
        val action = o.str("action")
        val pos = o.long("positionMs")
        val ok = withContext(Dispatchers.Main) {
            when (action) {
                CmdMsg.PLAY -> { b.play(); true }
                CmdMsg.PAUSE -> { b.pause(); true }
                CmdMsg.TOGGLE -> { b.togglePlayPause(); true }
                CmdMsg.NEXT -> { b.next(); true }
                CmdMsg.PREV -> { b.previous(); true }
                CmdMsg.SEEK -> if (pos != null && pos >= 0) { b.seekTo(pos); true } else false
                else -> false
            }
        }
        id?.let { c.sendSigned(ResultMsg(ref = it, ok = ok, code = if (ok) null else ErrorCodes.BAD_REQUEST)) }
    }

    private suspend fun onPlayQueue(c: PeerConnection, o: JsonObject) {
        val id = o.str("id")
        val b = bridge
        if (b == null) {
            id?.let { c.sendSigned(ResultMsg(ref = it, ok = false, code = ErrorCodes.NOT_READY)) }
            return
        }
        val arr = o.get("tracks")?.takeIf { it.isJsonArray }?.asJsonArray
        val tracks = arr?.mapNotNull { el ->
            val t = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            TrackDto(t.str("id") ?: "", t.str("title"), t.str("artist"), t.long("durationMs"), t.str("coverUrl"))
        }.orEmpty()
        val sanitized = QueueWindow.sanitize(tracks, o.int("index") ?: 0)
        if (sanitized == null) {
            id?.let { c.sendSigned(ResultMsg(ref = it, ok = false, code = ErrorCodes.LOCAL_TRACK, message = ErrorCodes.describe(ErrorCodes.LOCAL_TRACK))) }
            _messages.tryEmit(ErrorCodes.describe(ErrorCodes.LOCAL_TRACK))
            return
        }
        val (list, index) = sanitized
        var pos = o.long("positionMs") ?: 0L
        if (o.bool("live") == true) {
            val atMs = o.long("atMs")
            if (atMs != null) pos += ((SyncClock.now() + c.clock.offsetMs) - atMs).coerceAtLeast(0L)
        }
        // A handoff/remote play replaces what we mirror — leave follow mode.
        if (_followingPeerId.value != null) stopFollowInternal(notifyLeader = true)
        // Rows let restoreLastPlaybackState and onMediaItemTransition find
        // these tracks later; insert-only so cached rows keep their files.
        runCatching {
            trackDao.insertAllIfAbsent(list.map {
                TrackEntity(id = it.id, title = it.title ?: "Unknown Title", artist = it.artist ?: "Unknown Artist",
                    duration = it.durationMs ?: 0L, coverUrl = it.coverUrl ?: "", streamUrl = "")
            })
        }
        val objs = list.map { it.toTrackObject() }
        withContext(Dispatchers.Main) { b.playQueue(objs, index, pos.coerceAtLeast(0L), true) }
        id?.let { c.sendSigned(ResultMsg(ref = it, ok = true)) }
        if (o.str("reason") == "handoff") _messages.tryEmit("Воспроизведение продолжено с «${c.peerName}»")
    }

    private suspend fun onHandoffPull(c: PeerConnection, o: JsonObject) {
        val id = o.str("id") ?: c.nextCommandId()
        val b = bridge
        val snap = snapshotOnMain()
        if (b == null || snap == null) {
            c.sendSigned(ResultMsg(ref = id, ok = false, code = ErrorCodes.NOT_READY)); return
        }
        if (snap.track == null) {
            c.sendSigned(ResultMsg(ref = id, ok = false, code = ErrorCodes.NOTHING_PLAYING)); return
        }
        val msg = buildPlayQueue(snap, "handoff", null)
        if (msg == null) {
            c.sendSigned(ResultMsg(ref = id, ok = false, code = ErrorCodes.LOCAL_TRACK, message = ErrorCodes.describe(ErrorCodes.LOCAL_TRACK)))
            return
        }
        withContext(Dispatchers.Main) { b.pause() }
        c.sendSigned(msg)
        c.sendSigned(ResultMsg(ref = id, ok = true))
        _messages.tryEmit("Воспроизведение передано на «${c.peerName}»")
    }

    /** Queue window that fits one 64 KB line; null when the current track is local:. */
    private fun buildPlayQueue(snap: LocalPlayback, reason: String, id: String?): PlayQueueMsg? {
        val queue = snap.queue.ifEmpty { listOfNotNull(snap.track) }
        val idx = if (snap.queueIndex in queue.indices && queue[snap.queueIndex].id == snap.track?.id) snap.queueIndex
            else queue.indexOfFirst { it.id == snap.track?.id }.coerceAtLeast(0)
        var max = SyncProtocol.MAX_QUEUE_TRACKS
        while (max >= 1) {
            val (tracks, i) = QueueWindow.build(queue, idx, max, minOf(SyncProtocol.QUEUE_BEFORE, max / 3)) ?: return null
            val pos = snap.positionMs + if (snap.playing) (SyncClock.now() - snap.sampledAtMs) else 0L
            val msg = PlayQueueMsg(id = id, reason = reason, tracks = tracks, index = i,
                positionMs = pos.coerceAtLeast(0L), atMs = SyncClock.now(), live = false)
            // Signed envelope roughly doubles escaping overhead; leave headroom.
            if (SyncProtocol.toJson(msg).toByteArray(Charsets.UTF_8).size < 40_000) return msg
            max /= 2
        }
        return null
    }

    // ── Pairing ─────────────────────────────────────────────────────────────

    private fun beginPairRequest(c: PeerConnection) {
        pairingConn = c
        c.channel = null
        c.pairRequesterNonce = SyncCrypto.randomHex(16)
        c.sendPlain(PairRequestMsg(nonce = c.pairRequesterNonce!!))
        _pairing.value = PairingUi.Working("Ожидание кода от «${c.peerName}»…")
    }

    private fun onPairRequest(c: PeerConnection, o: JsonObject) {
        val nonce = o.str("nonce")
        if (c.peerId == null || nonce.isNullOrBlank() || c.phase == PeerConnection.Phase.READY) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.BAD_REQUEST)); closeConn(c); return
        }
        // Pairing-handshake version gate (docs section 4): an old peer sends no
        // `pv`, a future one sends a different number — both are refused cleanly
        // instead of failing proofs against an incompatible code format.
        if (o.int("pv") != SyncProtocol.PAIRING_VERSION) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_INCOMPATIBLE)); closeConn(c); return
        }
        if (!foreground) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_REJECTED)); closeConn(c); return
        }
        val busy = pairingConn
        if (busy != null && busy !== c && !busy.isClosed) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_BUSY)); closeConn(c); return
        }
        // The peer lost its key (or wants a fresh one): drop our auth attempt.
        c.channel = null
        c.sentAuth = false
        c.receivedAuth = false
        c.phase = PeerConnection.Phase.UNAUTH
        c.isPairRequester = false
        c.pairRequesterNonce = nonce
        val responder = PairingResponder(
            myId = myId, requesterId = c.peerId!!, requesterNonce = nonce, nowMs = SyncClock.now()
        )
        c.pairResponderNonce = responder.responderNonce
        c.pairResponder = responder
        pairingConn = c
        _pairing.value = PairingUi.ShowPin(c.peerName ?: "Устройство", responder.code!!)
        c.sendPlain(PairChallengeMsg(nonce = responder.responderNonce))
    }

    private fun onPairChallenge(c: PeerConnection, o: JsonObject) {
        if (!c.isPairRequester || pairingConn !== c) return
        if (o.int("pv") != SyncProtocol.PAIRING_VERSION) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_INCOMPATIBLE))
            _pairing.value = PairingUi.Failed("На «${c.peerName}» другая версия EMO — обновите приложение")
            pairingConn = null
            c.burnPairingState()
            closeConn(c); return
        }
        c.pairResponderNonce = o.str("nonce") ?: return
        _pairing.value = PairingUi.EnterPin(c.peerName ?: "устройство")
    }

    private suspend fun onPairConfirm(c: PeerConnection, o: JsonObject) {
        val responder = c.pairResponder
        val pid = c.peerId
        val proof = o.str("proof")
        if (pairingConn !== c || responder == null || pid == null || proof == null) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.BAD_REQUEST)); return
        }
        if (responder.isExpired(SyncClock.now())) {
            c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_EXPIRED))
            _pairing.value = PairingUi.Failed("Код сопряжения устарел — начните сопряжение заново")
            pairingConn = null
            c.burnPairingState()
            closeConn(c); return
        }
        withContext(Dispatchers.Default) { responder.deriveKey() }
        // PBKDF2 takes ~100 ms+ off [serial]: the user may have cancelled, the
        // code expired or the link dropped meanwhile. Don't store a key (or
        // count an attempt) for a pairing that no longer exists.
        if (pairingConn !== c || c.isClosed) return
        when (responder.check(proof, SyncClock.now())) {
            PairCheck.BAD_CODE -> c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_BAD_PIN))
            PairCheck.LOCKED -> {
                // 3rd wrong proof: code AND session burned in memory (PairingResponder).
                c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_LOCKED))
                _pairing.value = PairingUi.Failed("На «${c.peerName}» трижды введён неверный код")
                pairingConn = null
                c.burnPairingState()
                closeConn(c)
            }
            PairCheck.EXPIRED -> {
                c.sendPlain(ErrorMsg(code = ErrorCodes.PAIR_EXPIRED))
                _pairing.value = PairingUi.Failed("Код сопряжения устарел — начните сопряжение заново")
                pairingConn = null
                c.burnPairingState()
                closeConn(c)
            }
            PairCheck.OK -> {
                // check() already burned the code (1 success = code spent); the key
                // survives — it becomes the pairing key.
                val key = responder.key!!
                store.save(PairedDevice(pid, c.peerName ?: "Устройство", c.peerPlatform, key.toHex()))
                authBlocked.remove(pid)
                c.sendPlain(PairOkMsg(proof = responder.okProof()))
                c.pairResponder = null
                pairingConn = null
                // K-27: show the key fingerprint so the user can verify they
                // paired with the real device, not a spoofed beacon's owner.
                _pairing.value = PairingUi.Done(
                    c.peerName ?: "Устройство",
                    SyncCrypto.pairFingerprint(key, myId, pid)
                )
                startAuth(c, key)
                publish()
            }
        }
    }

    private fun onPairOk(c: PeerConnection, o: JsonObject) {
        val key = c.pairPendingKey
        val pid = c.peerId
        val proof = o.str("proof")
        if (pairingConn !== c || key == null || pid == null || proof == null) return
        if (!SyncCrypto.constantTimeEquals(SyncCrypto.okProof(key, pid), proof.lowercase())) {
            _pairing.value = PairingUi.Failed("Устройство не подтвердило ключ")
            pairingConn = null
            c.burnPairingState()
            closeConn(c); return
        }
        store.save(PairedDevice(pid, c.peerName ?: "Устройство", c.peerPlatform, key.toHex()))
        authBlocked.remove(pid)
        pairingConn = null
        c.isPairRequester = false
        c.pairPendingKey = null
        // K-27: same fingerprint the responder shows — the user compares them.
        _pairing.value = PairingUi.Done(
            c.peerName ?: "Устройство",
            SyncCrypto.pairFingerprint(key, myId, pid)
        )
        startAuth(c, key)
        publish()
    }

    // ── Follow mode ─────────────────────────────────────────────────────────

    private suspend fun runFollow(): Unit = followMutex.withLock {
        val leaderId = _followingPeerId.value ?: return@withLock
        val fs = followSync ?: return@withLock
        val c = readyConnFor(leaderId) ?: return@withLock
        val b = bridge ?: return@withLock
        val snap = snapshotOnMain() ?: return@withLock
        // The snapshot suspended: the session may have ended or restarted, and
        // a fresher leader state may have landed — read it only now.
        if (followSync !== fs || _followingPeerId.value != leaderId) return@withLock
        val np = nowPlaying[leaderId] ?: return@withLock
        val now = SyncClock.now()
        val localPos = snap.positionMs + if (snap.playing) (now - snap.sampledAtMs) else 0L
        val decision = fs.decide(
            FollowSync.Leader(np.track, np.localTrack, np.playing, np.positionMs, np.atMs, np.outLatencyMs),
            FollowSync.Local(
                trackId = snap.track?.id,
                playing = snap.playing,
                loading = snap.loading,
                positionMs = localPos,
                playWhenReady = snap.playWhenReady,
                durationMs = snap.track?.duration ?: 0L,
                outLatencyMs = outLatencyMs().toLong()
            ),
            now,
            c.clock.offsetMs
        )
        if (decision.isNoop) return@withLock
        decision.stop?.let { reason ->
            stopFollowInternal(notifyLeader = true)
            _messages.tryEmit(
                when (reason) {
                    // Unplugged headphones / focus loss / notification pause:
                    // re-playing would fight the user, so leave the session.
                    FollowSync.Stop.LOCAL_PAUSE -> "Слушать вместе остановлено"
                    FollowSync.Stop.SWITCH_FAILED -> "Не удалось загрузить трек — слушать вместе остановлено"
                }
            )
            return@withLock
        }
        if (decision.localTrackBlocked) {
            val key = np.track?.title ?: ""
            if (lastBlockedNotice != key) {
                lastBlockedNotice = key
                _messages.tryEmit(ErrorCodes.describe(ErrorCodes.LOCAL_TRACK))
            }
        } else {
            lastBlockedNotice = null
        }
        val sw = decision.switchTrack
        if (sw != null) {
            runCatching {
                trackDao.insertAllIfAbsent(listOf(TrackEntity(id = sw.id, title = sw.title ?: "Unknown Title",
                    artist = sw.artist ?: "Unknown Artist", duration = sw.durationMs ?: 0L, coverUrl = sw.coverUrl ?: "", streamUrl = "")))
            }
        }
        try {
            withContext(Dispatchers.Main) {
                if (sw != null) {
                    b.playQueue(listOf(sw.toTrackObject()), 0, decision.seekTo ?: 0L, decision.setPlaying ?: true)
                } else {
                    decision.seekTo?.let { b.seekTo(it) }
                    when (decision.setPlaying) {
                        true -> b.play()
                        false -> b.pause()
                        null -> Unit
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Called from the leader's reader loop: a player hiccup must not
            // tear down the connection. A failed switch is retried with backoff.
            logger.w(TAG, "follow: applying decision failed", e)
        }
    }

    /** Shared by "Следовать" and an accepted `lead`. Caller checked [bridge] and the link. */
    private suspend fun startFollowInternal(c: PeerConnection) {
        val pid = c.peerId ?: return
        _followingPeerId.value?.takeIf { it != pid }?.let { stopFollowInternal(notifyLeader = true) }
        if (_followingPeerId.value == pid) return
        followSync = FollowSync()
        lastBlockedNotice = null
        _followingPeerId.value = pid
        c.sendSigned(FollowMsg(on = true))
        nextPingAt[c] = 0L
        publish()
        evaluateRunState()
        runFollow()
    }

    private fun stopFollowInternal(notifyLeader: Boolean) {
        val prev = _followingPeerId.value ?: return
        _followingPeerId.value = null
        followSync = null
        lastBlockedNotice = null
        if (notifyLeader) readyConnFor(prev)?.sendSigned(FollowMsg(on = false))
        publish()
        evaluateRunState()
    }

    // ── UI actions ──────────────────────────────────────────────────────────

    /**
     * While following, the local transport buttons steer the LEADER; its
     * resulting state then drives us. Returns true when forwarded.
     */
    fun forwardIfFollowing(action: String, positionMs: Long? = null): Boolean {
        val leader = _followingPeerId.value ?: return false
        val c = readyConnFor(leader) ?: return false
        c.sendSigned(CmdMsg(id = c.nextCommandId(), action = action, positionMs = positionMs))
        return true
    }

    fun connectManual(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        val host: String
        val port: Int
        val idx = trimmed.lastIndexOf(':')
        if (idx > 0 && trimmed.count { it == ':' } == 1) {
            host = trimmed.substring(0, idx)
            port = trimmed.substring(idx + 1).toIntOrNull() ?: SyncProtocol.TCP_PORT
        } else {
            host = trimmed
            port = SyncProtocol.TCP_PORT
        }
        scope.launch(serial) {
            evaluateRunState()
            val c = connect(host, port, null, forPairing = false)
            if (c == null) _messages.tryEmit("Не удалось подключиться к $host:$port")
        }
    }

    fun startPairing(deviceId: String) {
        scope.launch(serial) {
            val existing = conns.firstOrNull { it.peerId == deviceId && !it.isClosed && it.phase == PeerConnection.Phase.UNAUTH }
            if (existing != null) {
                existing.isPairRequester = true
                beginPairRequest(existing)
                return@launch
            }
            val d = discovered[deviceId]
            val host = d?.host ?: conns.firstOrNull { it.peerId == deviceId }?.remoteHost
            val port = d?.tcpPort ?: SyncProtocol.TCP_PORT
            if (host == null) {
                _pairing.value = PairingUi.Failed("Устройство не в сети")
                return@launch
            }
            _pairing.value = PairingUi.Working("Подключение…")
            val c = connect(host, port, deviceId, forPairing = true)
            if (c == null) _pairing.value = PairingUi.Failed("Не удалось подключиться")
        }
    }

    fun submitPin(input: String) {
        // Normalize BEFORE any KDF: trim, drop '-'/' ', uppercase, validate the
        // 8-char alphabet (docs section 4). The derived key must be fed this form.
        val code = SyncCrypto.normalizePairCode(input)
        scope.launch(serial) {
            val c = pairingConn ?: return@launch
            val nR = c.pairRequesterNonce ?: return@launch
            val nS = c.pairResponderNonce ?: return@launch
            val pid = c.peerId ?: return@launch
            if (code == null) {
                _pairing.value = PairingUi.EnterPin(c.peerName ?: "устройство", "Код — 8 символов из алфавита без 0/1/I/O")
                return@launch
            }
            _pairing.value = PairingUi.Working("Проверка кода…")
            val key = withContext(Dispatchers.Default) { SyncCrypto.deriveKey(code, myId, pid, nR, nS) }
            // Same as onPairConfirm: pairing may have been cancelled during PBKDF2.
            if (pairingConn !== c || c.isClosed) return@launch
            c.pairPendingKey?.fill(0)
            c.pairPendingKey = key
            c.sendPlain(PairConfirmMsg(proof = SyncCrypto.confirmProof(key, myId)))
        }
    }

    fun cancelPairing() {
        scope.launch(serial) {
            pairingConn?.let { c ->
                c.sendPlain(ByeMsg())
                pairingConn = null
                closeConn(c)
            }
            _pairing.value = PairingUi.Idle
        }
    }

    fun dismissPairingResult() {
        val st = _pairing.value
        if (st is PairingUi.Done || st is PairingUi.Failed) _pairing.value = PairingUi.Idle
    }

    fun unpair(deviceId: String) {
        scope.launch(serial) {
            if (_followingPeerId.value == deviceId) stopFollowInternal(notifyLeader = true)
            store.remove(deviceId)
            authBlocked.remove(deviceId)
            conns.filter { it.peerId == deviceId }.forEach {
                if (it.phase == PeerConnection.Phase.READY) it.sendSigned(ByeMsg())
                closeConn(it)
            }
            nowPlaying.remove(deviceId)
            publish()
        }
    }

    fun sendCommand(deviceId: String, action: String, positionMs: Long? = null) {
        scope.launch(serial) {
            val c = readyConnFor(deviceId) ?: run { _messages.tryEmit("Нет связи с устройством"); return@launch }
            c.sendSigned(CmdMsg(id = c.nextCommandId(), action = action, positionMs = positionMs))
        }
    }

    /** "Продолжить здесь": the peer pauses and hands us its queue + position. */
    fun continueHere(deviceId: String) {
        scope.launch(serial) {
            val c = readyConnFor(deviceId) ?: run { _messages.tryEmit("Нет связи с устройством"); return@launch }
            if (_followingPeerId.value == deviceId) stopFollowInternal(notifyLeader = true)
            c.sendSigned(HandoffPullMsg(id = c.nextCommandId()))
        }
    }

    /** "Отправить туда": we pause and the peer continues our queue. */
    fun sendThere(deviceId: String) {
        scope.launch(serial) {
            val c = readyConnFor(deviceId) ?: run { _messages.tryEmit("Нет связи с устройством"); return@launch }
            val b = bridge ?: return@launch
            val snap = snapshotOnMain() ?: return@launch
            if (snap.track == null) { _messages.tryEmit("Сейчас ничего не играет"); return@launch }
            val id = c.nextCommandId()
            val msg = buildPlayQueue(snap, "handoff", id)
            if (msg == null) { _messages.tryEmit(ErrorCodes.describe(ErrorCodes.LOCAL_TRACK)); return@launch }
            if (_followingPeerId.value != null) stopFollowInternal(notifyLeader = true)
            withContext(Dispatchers.Main) { b.pause() }
            pendingOk[id] = "Отправлено на «${c.peerName}»"
            c.sendSigned(msg)
        }
    }

    fun setFollow(deviceId: String, on: Boolean) {
        scope.launch(serial) {
            if (!on) {
                if (_followingPeerId.value == deviceId) stopFollowInternal(notifyLeader = true)
                return@launch
            }
            val c = readyConnFor(deviceId) ?: run { _messages.tryEmit("Нет связи с устройством"); return@launch }
            if (c.peerFollowsMe) {
                _messages.tryEmit("«${c.peerName}» уже слушает вместе с вами")
                return@launch
            }
            if (bridge == null) { _messages.tryEmit("Плеер ещё не готов"); return@launch }
            startFollowInternal(c)
        }
    }

    /**
     * "Вести": ask the peer to follow US (docs 6.10). Any number of peers may
     * follow one leader; `on = false` ends that peer's follow.
     */
    fun setLead(deviceId: String, on: Boolean) {
        scope.launch(serial) {
            val c = readyConnFor(deviceId) ?: run { _messages.tryEmit("Нет связи с устройством"); return@launch }
            if (on) {
                // Reversing the direction: end our own follow of it first, on
                // the same ordered link, so the peer never sees a mutual follow.
                if (_followingPeerId.value == deviceId) stopFollowInternal(notifyLeader = true)
                if (c.peerFollowsMe) {
                    _messages.tryEmit("«${c.peerName}» уже слушает вместе с вами")
                    return@launch
                }
            } else if (!c.peerFollowsMe) {
                return@launch
            }
            c.sendSigned(LeadMsg(id = c.nextCommandId(), on = on))
        }
    }

    /** Incoming `lead` (docs 6.10): auto-accepted from a paired, authenticated peer. */
    private suspend fun onLead(c: PeerConnection, o: JsonObject) {
        val pid = c.peerId ?: return
        val ref = o.str("id")
        fun reply(ok: Boolean, code: String? = null) {
            ref?.let { c.sendSigned(ResultMsg(ref = it, ok = ok, code = code, message = code?.let { k -> ErrorCodes.describe(k) })) }
        }
        if (o.bool("on") != true) {
            if (_followingPeerId.value == pid) {
                stopFollowInternal(notifyLeader = true)
                _messages.tryEmit("«${c.peerName}» завершил совместное прослушивание")
            }
            reply(true)
            return
        }
        if (_followingPeerId.value == pid) { reply(true); return }
        if (bridge == null) { reply(false, ErrorCodes.NOT_READY); return }
        if (c.peerFollowsMe && myId > pid) {
            // It still follows us. Accepting would be a mutual follow that the
            // 6.9 tie-break resolves by US (the larger id) stopping at once —
            // so refuse up front and keep the existing direction.
            reply(false, ErrorCodes.MUTUAL_FOLLOW)
            return
        }
        // If it still follows us and we are the smaller id, accept: our
        // `follow on` makes the peer (larger id) drop its side per 6.9.
        startFollowInternal(c)
        if (_followingPeerId.value == pid) {
            _messages.tryEmit("«${c.peerName}» ведёт воспроизведение")
            reply(true)
        } else {
            reply(false, ErrorCodes.NOT_READY)
        }
    }

    // ── Output latency (docs 6.5 `outLatencyMs`) ────────────────────────────

    val latencyTrimMs: StateFlow<Int> get() = store.latencyTrimMs

    /** "Задержка звука": user trim on top of [autoLatencyMs]; pushed to peers at once. */
    fun setLatencyTrim(ms: Int) {
        store.setLatencyTrim(ms)
        // Followers realign now instead of at the next 2 s heartbeat; when we
        // follow, onLocalStateChanged also re-runs our own alignment.
        onLocalStateChanged("change")
    }

    @Volatile private var btCheckedAtMs = Long.MIN_VALUE / 2
    @Volatile private var btOutput = false

    /**
     * Automatic part of our output latency. Deliberately minimal: a fixed
     * allowance while a Bluetooth output is connected (A2DP/LE buffering is
     * the only large, common contributor); everything else is left to the
     * user trim. Cached briefly because heartbeats ask every 2 s.
     */
    fun autoLatencyMs(): Int {
        val now = SyncClock.now()
        if (now - btCheckedAtMs > 5_000L) {
            btOutput = bluetoothOutputConnected()
            btCheckedAtMs = now
        }
        return if (btOutput) BT_OUTPUT_ALLOWANCE_MS else 0
    }

    fun outLatencyMs(): Int =
        (autoLatencyMs() + store.latencyTrimMs.value).coerceIn(0, SyncProtocol.MAX_OUT_LATENCY_MS)

    private fun bluetoothOutputConnected(): Boolean = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
            d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= 31 &&
                    (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET || d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
    }.getOrDefault(false)

    // ── Discovery callback / UI model ───────────────────────────────────────

    private fun onBeacon(dev: DiscoveredDevice) {
        val prev = discovered.put(dev.deviceId, dev)
        // No store.rename: beacons are unauthenticated (onReady renames).
        if (prev == null || prev.host != dev.host || prev.name != dev.name) publish()
    }

    private fun publish() {
        val ids = LinkedHashSet<String>()
        store.paired.value.forEach { ids.add(it.deviceId) }
        discovered.keys.forEach { ids.add(it) }
        conns.mapNotNullTo(ids) { it.peerId }
        val following = _followingPeerId.value
        val list = ids.map { id ->
            val p = store.paired.value.firstOrNull { it.deviceId == id }
            val d = discovered[id]
            val peerConns = conns.filter { it.peerId == id && !it.isClosed }
            val ready = peerConns.firstOrNull { it.phase == PeerConnection.Phase.READY }
            val any = ready ?: peerConns.firstOrNull()
            val link = when {
                ready != null -> LinkState.READY
                any != null && any.phase == PeerConnection.Phase.UNAUTH -> LinkState.CONNECTED
                any != null -> LinkState.CONNECTING
                d != null -> LinkState.DISCOVERED
                else -> LinkState.OFFLINE
            }
            SyncPeer(
                deviceId = id,
                name = any?.peerName ?: d?.name ?: p?.name ?: "Устройство",
                platform = any?.peerPlatform ?: d?.platform ?: p?.platform ?: "",
                host = d?.host ?: any?.remoteHost,
                port = d?.tcpPort,
                paired = p != null,
                link = link,
                nowPlaying = if (ready != null) nowPlaying[id] else null,
                iFollow = following == id,
                followsMe = ready?.peerFollowsMe == true,
                clockOffsetMs = ready?.clock?.takeIf { it.hasSamples }?.offsetMs,
                rttMs = ready?.clock?.rttMs
            )
        }.sortedWith(compareBy<SyncPeer>({ it.link != LinkState.READY }, { !it.paired }, { it.name.lowercase() }))
        _peers.value = list
    }

    private companion object {
        const val TAG = "LanSync"
        /** Pre-auth links per remote address (docs 3.3); authenticated links are unlimited. */
        const val MAX_PREAUTH_PER_HOST = 4
        /** Resource ceiling for pre-auth links from all addresses together. */
        const val MAX_PREAUTH_TOTAL = 64
        /** Typical A2DP / LE Audio buffering; the user trim covers the rest. */
        const val BT_OUTPUT_ALLOWANCE_MS = 200
        /** K-27: max clock hint accepted from an UNAUTHENTICATED hello.ts. */
        const val HELLO_SEED_CLAMP_MS = 5_000L
        val FATAL_CODES = setOf(
            ErrorCodes.BAD_JSON, ErrorCodes.FRAME_TOO_LARGE, ErrorCodes.UNSUPPORTED_VERSION, ErrorCodes.NOT_PAIRED,
            ErrorCodes.AUTH_FAILED, ErrorCodes.BAD_FRAME, ErrorCodes.BAD_MAC, ErrorCodes.REPLAY,
            ErrorCodes.DUPLICATE_CONNECTION
        )
    }
}
