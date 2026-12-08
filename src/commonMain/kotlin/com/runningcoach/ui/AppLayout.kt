package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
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

    /** Below this width a window is a [WindowClass.phone]; the desktop app's minimum window is wider. */
    val Phone = 600.dp

    /** Below this height a window is [WindowClass.short], as a phone held sideways; the desktop's minimum is taller. */
    val Short = 480.dp
}

/** The window's current width, for layout decisions below the shell. */
val LocalWindowWidth = compositionLocalOf { 1280.dp }

/**
 * The window's current size. The browser shell and the preview provide it; where nothing does, it is a desktop-sized
 * window, so neither [WindowClass.phone] nor [WindowClass.short] applies.
 */
val LocalWindowSize = compositionLocalOf { DpSize(DesktopWidth, DesktopHeight) }

private val DesktopWidth = 1280.dp
private val DesktopHeight = 800.dp

/**
 * The phone classes of a window: [phone] below [Breakpoints.Phone] wide, [short] below [Breakpoints.Short] tall. Neither
 * can occur at the desktop app's minimum window (640×600), so phone layouts never change a desktop render.
 */
data class WindowClass(
    val phone: Boolean,
    val short: Boolean,
) {
    /** A phone-sized frame: the bottom bar (or, when [short], a compact rail) instead of the sidebar. */
    val compact: Boolean get() = phone || short

    companion object {
        fun of(size: DpSize): WindowClass = WindowClass(size.width < Breakpoints.Phone, size.height < Breakpoints.Short)
    }
}

/** The [WindowClass] of [LocalWindowSize]. */
val windowClass: WindowClass
    @Composable @ReadOnlyComposable
    get() = WindowClass.of(LocalWindowSize.current)

/**
 * Space the browser keeps clear around the page: the safe area at each edge (a notch, the home indicator) and the
 * on-screen [keyboard] over the bottom of the window. All are zero outside a phone browser.
 */
data class ScreenInsets(
    val top: Dp = NoInset,
    val bottom: Dp = NoInset,
    val start: Dp = NoInset,
    val end: Dp = NoInset,
    val keyboard: Dp = NoInset,
)

private val NoInset = 0.dp

/** The browser's [ScreenInsets]; the desktop has none. */
val LocalScreenInsets = compositionLocalOf { ScreenInsets() }
