package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.ui.components.Hairline
import java.nio.file.Path

/**
 * Account (replace key, log out), coached athletes (add, remove), the selected athlete's time off and injuries when
 * [timeOff] is given, display (units, theme), the AI placeholder and about.
 */
@Composable
fun SettingsScreen(
    connect: ConnectHolder,
    display: DisplayHolder,
    timeOff: TimeOffHolder? = null,
) {
    val state by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    val session = state.session ?: return
    val ids by session.athletes.collectAsState()
    val writing by session.writes.inFlight.collectAsState()
    // Below the Expanded width each section's title sits above its controls.
    val stacked = LocalWindowWidth.current < Breakpoints.Expanded
    Page("Settings") {
        Section("Account", "Your connected intervals.icu account.", stacked) {
            AccountSection(connect, state, session.ownerId, writing = writing.isNotEmpty())
        }
        Hairline()
        Section(
            "Athletes",
            "Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.",
            stacked,
        ) {
            AthleteRows(connect, state, session.ownerId, ids) { it !in writing }
        }
        Hairline()
        timeOff?.let { holder ->
            // One line (COR-8).
            Section("Time off and injuries", "Time off from intervals.icu and this app.", stacked) {
                TimeOffSection(holder)
            }
            Hairline()
        }
        Section("Display", null, stacked) {
            DisplayChoices(displayState.units, displayState.theme, display::setUnits, display::setTheme)
        }
        AiAndAboutSections(stacked, homeRelative(defaultAppDataDir()))
    }
}

/** [path] with the user's home directory shown as `~`, so the About line names no user. */
private fun homeRelative(path: Path): String {
    val home = Path.of(System.getProperty("user.home"))
    return if (path.startsWith(home)) Path.of("~").resolve(home.relativize(path)).toString() else path.toString()
}
