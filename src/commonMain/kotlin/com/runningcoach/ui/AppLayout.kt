package com.runningcoach.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.AppIcons

/** Top-level pages shown once connected, in sidebar order. */
enum class AppTab(
    val title: String,
    val icon: ImageVector,
) {
    DASHBOARD("Dashboard", AppIcons.Dashboard),
    CALENDAR("Calendar", AppIcons.Calendar),
    GENERATE("Plan", AppIcons.Plan),
    SUGGESTIONS("Suggestions", AppIcons.Suggestions),
    SETTINGS("Settings", AppIcons.Settings),
}

/** Window width classes at which layouts change; each use says what changes there. See the design spec. */
object Breakpoints {
    val Compact = 640.dp
    val Medium = 900.dp
    val Expanded = 1000.dp
    val Wide = 1180.dp
}

/** The window's current width, for layout decisions below the shell. */
val LocalWindowWidth = compositionLocalOf { 1280.dp }
