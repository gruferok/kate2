package com.katplus.app.service

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Singleton manager to propagate playback errors from the MusicPlaybackService to the UI.
 */
object PlaybackErrorManager {
    private val _errorFlow = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val errorFlow = _errorFlow.asSharedFlow()

    fun notifyError(message: String) {
        _errorFlow.tryEmit(message)
    }
}
