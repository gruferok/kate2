package com.katplus.app.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Bridge between [MusicPlaybackService] (where Bluetooth AVRCP / Android Auto
 * commands land via the MediaSession callback) and [com.katplus.app.ui.music.MusicViewModel]
 * (which owns the real play queue). ExoPlayer only knows about the currently-
 * playing item — there's no native "next" for it to advance to — so we
 * intercept skip commands in the service and re-route them to the VM.
 *
 * The flow is replay-0 / buffer-1 with DROP_OLDEST so a flurry of taps from
 * a head unit doesn't queue up stale commands; only the latest survives.
 */
object MediaCommandBus {
    sealed class Command {
        object Next : Command()
        object Previous : Command()
        /** Notification shade tapped the repeat button → cycle off/all/one. */
        object CycleRepeat : Command()
    }

    /**
     * Number of live MusicViewModels collecting [commands]. A counter, not a
     * boolean: when the Activity is recreated the NEW VM's init can run before
     * the OLD VM's onCleared, and with a single flag that late "false" would
     * win — HeadlessQueueController would then act alongside the live VM and
     * every skip would be handled twice.
     */
    private val liveVmCount = AtomicInteger(0)

    /**
     * True while at least one live MusicViewModel is collecting [commands].
     * When the task is swiped away the Activity (and the VM with its
     * viewModelScope collector) dies while [MusicPlaybackService] deliberately
     * stays alive — commands then land on [HeadlessQueueController], which
     * acts ONLY while this is false so a command is never handled twice.
     */
    val vmHandlesCommands: Boolean
        get() = liveVmCount.get() > 0

    /** Called from MusicViewModel's init block. */
    fun onVmCreated() {
        liveVmCount.incrementAndGet()
    }

    /** Called from MusicViewModel.onCleared. Clamped so a stray call can't go negative. */
    fun onVmCleared() {
        liveVmCount.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    // replay=0 is mandatory for [Command.CycleRepeat]: replay=1 caused the bus
    // to re-deliver the last-emitted command every time MusicViewModel.init's
    // collector started (rotation, process recreate, even fresh subscriber),
    // spontaneously cycling the repeat mode by one step on every recreate.
    // The trade-off: a BT/AVRCP Next/Previous tap that lands during the
    // ~200-800ms window between Service start and the VM collector wiring up
    // is lost — that's a rare edge case versus the user-visible repeat bug.
    // extraBufferCapacity=1 + DROP_OLDEST still collapses a head-unit tap
    // flurry to the latest command.
    private val _commands = MutableSharedFlow<Command>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val commands: SharedFlow<Command> = _commands.asSharedFlow()

    fun emit(command: Command) {
        _commands.tryEmit(command)
    }

    /**
     * Reverse channel: the ViewModel publishes the current repeat mode here
     * so the playback Service can update the notification's custom layout
     * (which icon to render for the repeat button). 0=off, 1=all, 2=one to
     * match Player.REPEAT_MODE_* constants.
     */
    private val _repeatState = kotlinx.coroutines.flow.MutableStateFlow(0)
    val repeatState: kotlinx.coroutines.flow.StateFlow<Int> = _repeatState

    fun publishRepeatState(mode: Int) {
        _repeatState.value = mode
    }
}
