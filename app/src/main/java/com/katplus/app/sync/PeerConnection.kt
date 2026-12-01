package com.katplus.app.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.BufferedInputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FrameTooLargeException : IOException("frame too large")

/**
 * Reads one '\n'-terminated UTF-8 line of at most [max] bytes. Returns null at
 * EOF. Bounded so a hostile peer can't make us buffer an endless line.
 */
fun readLineLimited(input: InputStream, max: Int = SyncProtocol.MAX_LINE_BYTES): String? {
    val buf = ByteArrayOutputStream(256)
    while (true) {
        val b = input.read()
        if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
        if (b == '\n'.code) break
        if (buf.size() >= max) throw FrameTooLargeException()
        buf.write(b)
    }
    var s = buf.toString(Charsets.UTF_8.name())
    if (s.endsWith("\r")) s = s.dropLast(1)
    return s
}

/**
 * One TCP link to a peer. Transport + per-connection protocol state; the
 * message semantics live in [LanSyncManager]. Writes go through a channel so
 * signing order == wire order and the caller never blocks on a slow socket.
 */
class PeerConnection(
    val socket: Socket,
    val isClient: Boolean,
    val myNonce: String = SyncCrypto.randomHex(16)
) {
    enum class Phase { HANDSHAKE, UNAUTH, AUTHENTICATING, READY, CLOSED }

    @Volatile var phase: Phase = Phase.HANDSHAKE
    @Volatile var peerId: String? = null
    @Volatile var peerName: String? = null
    @Volatile var peerPlatform: String? = null
    @Volatile var peerNonce: String? = null
    /** deviceId we dialled (client side) — known before the peer's hello arrives. */
    @Volatile var expectedPeerId: String? = null
    @Volatile var channel: SecureChannel? = null
    @Volatile var sentAuth = false
    @Volatile var receivedAuth = false
    @Volatile var peerSubscribed = false
    @Volatile var peerFollowsMe = false
    val clock = ClockSync()
    val lastReceivedAt = AtomicLong(SyncClock.now())
    val createdAt: Long = SyncClock.now()

    // Pairing state (either role).
    @Volatile var pairRequesterNonce: String? = null
    @Volatile var pairResponderNonce: String? = null
    /** Responder role: the code + its TTL/lockout state (docs section 4). */
    @Volatile var pairResponder: PairingResponder? = null
    @Volatile var pairPendingKey: ByteArray? = null
    @Volatile var isPairRequester = false

    /** Drops every pairing secret this link holds (burn after lockout/expiry/cancel). */
    fun burnPairingState() {
        pairResponder?.burnAll()
        pairResponder = null
        pairPendingKey?.fill(0)
        pairPendingKey = null
    }

    val remoteHost: String? get() = socket.inetAddress?.hostAddress

    val sid: String?
        get() {
            val pn = peerNonce ?: return null
            return if (isClient) myNonce + pn else pn + myNonce
        }

    /** Client deviceId of this link — used for the duplicate-connection tie-break. */
    fun clientId(myId: String): String? = if (isClient) myId else peerId

    private val outbox = Channel<String>(capacity = 256)
    private val closed = AtomicBoolean(false)
    private var writerJob: Job? = null
    private val cmdCounter = AtomicLong(0)
    private val bufferedInput: BufferedInputStream by lazy { socket.getInputStream().buffered() }

    fun nextCommandId(): String = "a${cmdCounter.incrementAndGet()}"

    fun startWriter(scope: CoroutineScope) {
        writerJob = scope.launch(Dispatchers.IO) {
            try {
                val out = socket.getOutputStream().buffered()
                try {
                    for (line in outbox) {
                        out.write(line.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                        // Flush when the queue drains so a burst goes out in one segment.
                        if (outbox.isEmpty) out.flush()
                    }
                } finally {
                    // close() closes the outbox right after enqueueing the final
                    // error/bye line; the loop then ends with that line still in
                    // the BufferedOutputStream, and close() drops the socket 200 ms
                    // later. Push it out now or the peer never learns why.
                    runCatching { out.flush() }
                }
            } catch (_: Exception) {
                close()
            }
        }
    }

    fun sendPlain(msg: Any) {
        if (closed.get()) return
        outbox.trySend(SyncProtocol.toJson(msg))
    }

    /** Signs and enqueues atomically so seq order matches wire order. */
    fun sendSigned(msg: Any) {
        val ch = channel ?: return
        if (closed.get()) return
        synchronized(this) {
            val frame = ch.sign(SyncProtocol.toJson(msg), SyncClock.now())
            outbox.trySend(SyncProtocol.toJson(frame))
        }
    }

    /** Signed when a channel exists, plain otherwise (pre-auth errors). */
    fun sendError(code: String, message: String? = null) {
        val m = ErrorMsg(code = code, message = message)
        if (channel != null && phase == Phase.READY) sendSigned(m) else sendPlain(m)
    }

    fun readLine(): String? = readLineLimited(bufferedInput)

    val isClosed: Boolean get() = closed.get()

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        phase = Phase.CLOSED
        outbox.close()
        // Give the writer a moment to push a final error/bye line.
        closeScheduler.schedule({ runCatching { socket.close() } }, 200, TimeUnit.MILLISECONDS)
    }

    private companion object {
        val closeScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "lan-sync-close").apply { isDaemon = true }
        }
    }
}
