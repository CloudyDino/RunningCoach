package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.runningcoach.app.AppEvents

/** How many changes [events] has told of since this composition began, for screens that read again after each. */
@Composable
internal fun rememberChangeCount(events: AppEvents): Int {
    var count by remember(events) { mutableIntStateOf(0) }
    DisposableEffect(events) {
        val stop = events.subscribe { count++ }
        onDispose { stop() }
    }
    return count
}
