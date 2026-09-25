package com.katplus.app.data.eq

/**
 * One equalizer band. Stored as JSON inside [EqProfileEntity.bandsJson] and
 * [TrackEqOverrideEntity.bandsJson] so users can freely add / remove / move
 * bands to any frequency they want — the schema stays flat regardless of
 * how many bands the profile has.
 *
 * - [freqHz]   centre frequency in Hz
 * - [gainDb]   ±[MAX_GAIN_DB] gain
 * - [qFactor]  bandwidth ([Q_MIN]..[Q_MAX]); ~1.0 ≈ one-octave-wide bell
 */
data class EqBand(
    val freqHz: Float,
    val gainDb: Float,
    val qFactor: Float = 1.0f
) {
    companion object {
        const val MAX_GAIN_DB = 15f
        const val MIN_GAIN_DB = -15f
        const val Q_MIN = 0.4f
        const val Q_MAX = 4.0f

        /**
         * 10-band hi-fi default. Used as the seed for newly-created
         * profiles and as the seed for per-track overrides if no global
         * profile exists yet.
         */
        val DEFAULT_BANDS: List<EqBand> = listOf(
            EqBand(31f, 0f),
            EqBand(62f, 0f),
            EqBand(125f, 0f),
            EqBand(250f, 0f),
            EqBand(500f, 0f),
            EqBand(1000f, 0f),
            EqBand(2000f, 0f),
            EqBand(4000f, 0f),
            EqBand(8000f, 0f),
            EqBand(16000f, 0f)
        )
    }
}

/** Snapshot of what to apply to the audio session. Empty = bypass. */
data class EqSnapshot(val bands: List<EqBand>)
