package com.katplus.app.ui.music

/**
 * K-17, Invariants 1–2: the Player must stay at [PLAYER_OFF] (our
 * `_repeatMode` flow drives `advanceQueue`), while external controllers (BT
 * head unit, Android Auto) set the PLAYER's repeat mode and must be mirrored
 * into our state. Forcing the player back to OFF fires one more
 * `onRepeatModeChanged(OFF)` — that echo used to clobber the external ALL/ONE
 * we had just mirrored ("repeat toggle does nothing" / car display desync).
 *
 * This tiny state machine recognises the echo and drops it. Pure Kotlin so
 * the interleavings are unit-testable without a Player.
 */
class RepeatMirror(
    private val playerOff: Int = PLAYER_OFF
) {
    /** External event from `Player.Listener.onRepeatModeChanged`. */
    data class Decision(
        /** Value to store into `_repeatMode` flow; null = don't touch it. */
        val mirrorValue: Int?,
        /** Whether the player must be forced back to OFF. */
        val forcePlayerOff: Boolean
    )

    private var echoArmed = false

    /**
     * @param playerRepeatMode the value the listener reported.
     */
    fun onPlayerRepeatChanged(playerRepeatMode: Int): Decision {
        if (echoArmed) {
            echoArmed = false
            if (playerRepeatMode == playerOff) {
                // Our own force-OFF echo — keep the external value we mirrored.
                return Decision(mirrorValue = null, forcePlayerOff = false)
            }
            // A real external change raced our write: fall through and mirror it.
        }
        return if (playerRepeatMode != playerOff) {
            echoArmed = true
            Decision(mirrorValue = playerRepeatMode, forcePlayerOff = true)
        } else {
            Decision(mirrorValue = playerOff, forcePlayerOff = false)
        }
    }

    companion object {
        /** androidx.media3.common.Player.REPEAT_MODE_OFF. */
        const val PLAYER_OFF = 0
    }
}
