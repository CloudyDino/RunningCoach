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
 * The phone classes of a window: [phone] below [Breakpoints.Phone] wide, [short] below [Breakpoints.Short] tall and
 * wider than tall, as a phone held sideways. Neither can occur at the desktop app's minimum window (640×600), so phone
 * layouts never change a desktop render.
 */
data class WindowClass(
    val phone: Boolean,
    val short: Boolean,
) {
    /** A phone-sized frame: the bottom bar (or, when [short], a compact rail) instead of the sidebar. */
    val compact: Boolean get() = phone || short

    companion object {
        /**
         * The class of a window of [size] that the on-screen keyboard has made [keyboardResize] shorter: its height is
         * counted without the keyboard, so typing never turns a phone held upright into a short window and swaps its
         * frame, and its field's focus with it.
         */
        fun of(
            size: DpSize,
            keyboardResize: Dp = NoInset,
        ): WindowClass {
            val height = size.height + keyboardResize
            return WindowClass(size.width < Breakpoints.Phone, height < Breakpoints.Short && size.width > height)
        }
    }
}

/** The [WindowClass] of [LocalWindowSize], its height counted without the keyboard ([LocalScreenInsets]). */
val windowClass: WindowClass
    @Composable @ReadOnlyComposable
    get() = WindowClass.of(LocalWindowSize.current, LocalScreenInsets.current.keyboardResize)

/**
 * Space the browser keeps clear around the page: the safe area at each edge (a notch, the home indicator) and the
 * on-screen [keyboard] over the bottom of the window; and [keyboardResize], how much shorter the keyboard made the
 * window itself where the browser resizes the page for it (Android's `resizes-content`), which takes nothing more off
 * the page but tells [WindowClass] the window's height without the keyboard. All are zero outside a phone browser.
 */
data class ScreenInsets(
    val top: Dp = NoInset,
    val bottom: Dp = NoInset,
    val start: Dp = NoInset,
    val end: Dp = NoInset,
    val keyboard: Dp = NoInset,
    val keyboardResize: Dp = NoInset,
)

private val NoInset = 0.dp

/** The browser's [ScreenInsets]; the desktop has none. */
val LocalScreenInsets = compositionLocalOf { ScreenInsets() }
