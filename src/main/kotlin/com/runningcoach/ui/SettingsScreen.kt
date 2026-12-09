package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/**
 * The shared [SettingsPage] for [connect]'s session, with the selected athlete's time off and injuries when [timeOff] is
 * given; nothing else locks it but the session's writes.
 */
@Composable
fun SettingsScreen(
    connect: ConnectHolder,
    display: DisplayHolder,
    timeOff: TimeOffHolder? = null,
) {
    val state by connect.state.collectAsState()
    val session = state.session ?: return
    SettingsPage(connect, session, display, DesktopChrome, LockState(emptyList()), timeOff?.let { holder -> { TimeOffSection(holder) } })
}
