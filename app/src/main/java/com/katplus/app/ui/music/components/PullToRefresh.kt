package com.katplus.app.ui.music.components

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll

/**
 * Thin wrapper around Material3's [PullToRefreshContainer] that ties the
 * indicator to an upstream `isRefreshing` flag (typically a ViewModel
 * StateFlow). The user gesture triggers [onRefresh] once; the indicator
 * stays visible until [isRefreshing] flips back to false.
 *
 * History:
 * - Earlier version used a two-way startRefresh/endRefresh dance against
 *   `state.isRefreshing` and got stuck because Material3 1.2.x doesn't
 *   propagate the retract animation reliably when both sides flip the flag
 *   out of phase. The current version only ever calls `endRefresh`.
 * - The `PullToRefreshContainer` composable in Material3 1.2 renders its
 *   background circle at offset=0 / scale=1 by default — that left a
 *   featureless gray disc parked over the screen header when the list
 *   hadn't been pulled. We gate the container's composition on the actual
 *   activity state (gesture in progress OR upstream refreshing) so the
 *   widget only enters the tree while it has something to show.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val state = rememberPullToRefreshState()

    // Rising edge — user just released the gesture past the trigger threshold.
    LaunchedEffect(state.isRefreshing) {
        if (state.isRefreshing) onRefresh()
    }

    // Retract once upstream signals completion.
    LaunchedEffect(isRefreshing) {
        if (!isRefreshing && state.isRefreshing) state.endRefresh()
    }

    Box(modifier = modifier.nestedScroll(state.nestedScrollConnection)) {
        content()
        // Only mount the indicator while the GESTURE is active or a
        // gesture-triggered refresh is in flight. Don't react to upstream
        // `isRefreshing` here — auto-load on screen open also flips that to
        // true, and we don't want the indicator to park itself in the header
        // every time the user just navigates to a tab. The gesture path
        // already drives `state.isRefreshing` and our LaunchedEffect retracts
        // it via `endRefresh()` once upstream completes.
        if (state.verticalOffset > 0f || state.isRefreshing) {
            PullToRefreshContainer(
                state = state,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }
}
