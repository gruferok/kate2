package com.katplus.app.data.eq

import android.media.audiofx.DynamicsProcessing
import android.os.Build
import com.katplus.app.data.log.AppLogger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wraps Android's [DynamicsProcessing] (API 28+) so the rest of the app
 * speaks in [EqSnapshot] rather than ChannelConfig boilerplate. One engine
 * per audio session; we (re-)attach when [com.katplus.app.service.MusicPlaybackService]
 * tells us a new [audioSessionId] is in flight.
 *
 * When [DynamicsProcessing] is unavailable (API < 28 or vendor-disabled),
 * methods become no-ops. We accept that older devices simply don't get the EQ —
 * the alternative would be falling back to the stock 5-band
 * [android.media.audiofx.Equalizer], which can't honor arbitrary frequencies.
 */
@Singleton
class EqualizerEngine @Inject constructor(
    private val appLogger: AppLogger
) {
    @Volatile private var dp: DynamicsProcessing? = null
    @Volatile private var currentSessionId: Int = 0
    @Volatile private var configuredBandCount: Int = 0
    @Volatile private var configuredChannelCount: Int = 0
    @Volatile private var lastSnapshot: EqSnapshot = EqSnapshot(EqBand.DEFAULT_BANDS)
    @Volatile private var enabled: Boolean = true

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 28

    /**
     * Bind the engine to a new ExoPlayer audio session. Idempotent only when
     * BOTH session id AND configured band count match what we'd build now.
     * Otherwise tears the processor down and rebuilds — DynamicsProcessing
     * can't change band count after construction.
     */
    fun attach(audioSessionId: Int) {
        if (!isSupported()) {
            appLogger.w(TAG, "attach skipped: API ${Build.VERSION.SDK_INT} < 28")
            return
        }
        if (audioSessionId == 0) {
            appLogger.w(TAG, "attach skipped: session=0 (ExoPlayer hasn't allocated one yet)")
            return
        }
        val targetBands = lastSnapshot.bands.size.takeIf { it > 0 } ?: EqBand.DEFAULT_BANDS.size
        if (audioSessionId == currentSessionId && dp != null && configuredBandCount == targetBands) {
            return
        }
        release()
        // Stereo first; if the device's audio renderer rejects channelCount=2
        // for this session, fall back to mono (some pre-API-29 vendor builds).
        if (!tryBuild(audioSessionId, targetBands, channels = 2)) {
            tryBuild(audioSessionId, targetBands, channels = 1)
        }
    }

    private fun tryBuild(audioSessionId: Int, targetBands: Int, channels: Int): Boolean {
        return try {
            val cfg = DynamicsProcessing.Config.Builder(
                /* variant = */ 0,
                /* channelCount = */ channels,
                /* preEqInUse = */ true,
                /* preEqBandCount = */ targetBands,
                /* mbcInUse = */ false,
                /* mbcBandCount = */ 0,
                /* postEqInUse = */ false,
                /* postEqBandCount = */ 0,
                /* limiterInUse = */ false
            ).build()
            // Priority 0, our session.
            val processor = DynamicsProcessing(0, audioSessionId, cfg)
            dp = processor
            currentSessionId = audioSessionId
            configuredBandCount = targetBands
            configuredChannelCount = channels
            // Push current shape onto the freshly-built processor BEFORE
            // enabling, then enable — this order matters on some vendor
            // builds where setEnabled(true) latches the current band state.
            applyInternal(lastSnapshot)
            processor.setEnabled(shouldProcess(lastSnapshot))
            appLogger.i(
                TAG,
                "attached session=$audioSessionId bands=$targetBands channels=$channels enabled=$enabled"
            )
            true
        } catch (t: Throwable) {
            appLogger.w(
                TAG,
                "DynamicsProcessing build failed (session=$audioSessionId bands=$targetBands ch=$channels)",
                t
            )
            dp = null
            currentSessionId = 0
            configuredBandCount = 0
            configuredChannelCount = 0
            false
        }
    }

    /**
     * Push a new EQ shape onto the current session. Empty bands = effectively
     * bypass. If the snapshot has a different band count than what the
     * processor was built for, rebuild — DP can't change band count in place.
     */
    fun apply(snapshot: EqSnapshot) {
        lastSnapshot = snapshot
        val needsRebuild = snapshot.bands.isNotEmpty() &&
            snapshot.bands.size != configuredBandCount &&
            currentSessionId != 0
        if (needsRebuild) {
            // Force the rebuild path in attach() by clearing dp first so the
            // idempotent check below it doesn't short-circuit on us.
            val session = currentSessionId
            release()
            attach(session)
            return
        }
        applyInternal(snapshot)
    }

    /** Master toggle. When false the engine bypasses regardless of snapshot. */
    fun setEnabled(on: Boolean) {
        enabled = on
        try {
            dp?.setEnabled(shouldProcess(lastSnapshot))
            appLogger.i(TAG, "setEnabled $on (session=$currentSessionId, dp=${dp != null})")
        } catch (t: Throwable) {
            appLogger.w(TAG, "setEnabled failed", t)
        }
    }

    fun release() {
        try {
            dp?.setEnabled(false)
            dp?.release()
        } catch (_: Throwable) { /* already released */ }
        dp = null
        currentSessionId = 0
        configuredBandCount = 0
        configuredChannelCount = 0
    }

    /**
     * Master toggle AND a non-flat curve. Empty bands are NOT treated as flat:
     * applyInternal leaves the processor's previous shape in place for them,
     * so bypassing there would silently drop a configured curve.
     */
    private fun shouldProcess(snapshot: EqSnapshot): Boolean =
        enabled && !(snapshot.bands.isNotEmpty() &&
            snapshot.bands.all { kotlin.math.abs(it.gainDb) < FLAT_EPSILON_DB })

    private fun applyInternal(snapshot: EqSnapshot) {
        val processor = dp ?: return
        val bands = snapshot.bands
        if (bands.isEmpty()) {
            // Empty snapshot doesn't mean "disable" — it means "nothing
            // configured yet". Master toggle handles real disable.
            return
        }
        if (bands.size != configuredBandCount) {
            // Caller forgot to rebuild — defensive; apply() should have caught this.
            appLogger.w(
                TAG,
                "applyInternal mismatch configured=$configuredBandCount requested=${bands.size}"
            )
            return
        }
        try {
            val preEq = DynamicsProcessing.Eq(
                /* enabled = */ true,
                /* inUse = */ true,
                /* bandCount = */ bands.size
            )
            for ((i, b) in bands.withIndex()) {
                val band = DynamicsProcessing.EqBand(
                    /* enabled = */ true,
                    /* cutoffFrequency = */ b.freqHz,
                    /* gain = */ b.gainDb.coerceIn(EqBand.MIN_GAIN_DB, EqBand.MAX_GAIN_DB)
                )
                preEq.setBand(i, band)
            }
            processor.setPreEqAllChannelsTo(preEq)
            // Re-affirm enabled state after configuration — some vendor
            // implementations clear enabled when re-pushing the EQ block.
            // A flat curve is bypassed (enabled=false) rather than processed:
            // it's audibly identical, but a live DynamicsProcessing keeps the
            // effect chain crunching every buffer and blocks offload paths,
            // which costs battery for nothing. Non-flat apply re-enables.
            processor.setEnabled(shouldProcess(snapshot))
            appLogger.i(
                TAG,
                "applied ${bands.size} bands (max gain=${bands.maxOf { it.gainDb }} min=${bands.minOf { it.gainDb }}) session=$currentSessionId"
            )
        } catch (t: Throwable) {
            appLogger.w(
                TAG,
                "EQ apply failed (configured=$configuredBandCount requested=${bands.size} ch=$configuredChannelCount)",
                t
            )
        }
    }

    private companion object {
        const val TAG = "EqualizerEngine"
        /** Below this every band is inaudible; treat the curve as flat and bypass. */
        const val FLAT_EPSILON_DB = 0.05f
    }
}
