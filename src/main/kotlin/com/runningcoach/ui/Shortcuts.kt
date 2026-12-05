package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/** What a keyboard shortcut does (DESIGN "Keyboard shortcuts"). */
sealed interface Shortcut {
    /** ⌘1–⌘5: open [tab]. */
    data class Go(
        val tab: AppTab,
    ) : Shortcut

    /** ⌘R: read the current page again. */
    data object Refresh : Shortcut

    /** ⌘/: show or hide the list of shortcuts. */
    data object ToggleHelp : Shortcut

    /** Esc: close the shortcut list, else the calendar's move preview or picker, else its drawer. */
    data object Close : Shortcut

    /** ← and → on the Calendar. */
    data object PreviousMonth : Shortcut

    data object NextMonth : Shortcut

    /** T on the Calendar. */
    data object Today : Shortcut

    /** J and K on Suggestions: move the focus to the next or previous row. */
    data object NextRow : Shortcut

    data object PreviousRow : Shortcut

    /** A on Suggestions: open the focused row's card, to review it before accepting; it never writes. */
    data object ReviewRow : Shortcut

    /** R on Suggestions: reject the focused row. */
    data object RejectRow : Shortcut
}

/**
 * A key going down: [command] is ⌘ on macOS and Ctrl elsewhere; [other] is any other modifier but Shift (Alt, and Ctrl
 * on macOS or ⌘ elsewhere), which no shortcut uses.
 */
data class KeyPress(
    val key: Key,
    val command: Boolean = false,
    val shift: Boolean = false,
    val other: Boolean = false,
)

/** Whether the app runs on macOS, where shortcuts take ⌘ rather than Ctrl. */
val isMac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac")

/** [this] key event as a [KeyPress], ⌘ counting as the command key on macOS ([mac]) and Ctrl elsewhere. */
fun KeyEvent.toPress(mac: Boolean = isMac): KeyPress =
    KeyPress(
        key,
        command = if (mac) isMetaPressed else isCtrlPressed,
        shift = isShiftPressed,
        other = isAltPressed || (if (mac) isCtrlPressed else isMetaPressed),
    )

private val TAB_KEYS = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five)

/**
 * The shortcut [press] stands for on [tab] (DESIGN "Keyboard shortcuts"): ⌘1–⌘5 open the pages in sidebar order, ⌘R
 * refreshes, ⌘/ toggles the list; Esc closes the open list ([helpOpen]) or the calendar's drawer; ←, → and T step the
 * Calendar; J, K, A and R work the Suggestions list. Single keys never fire while a text field has focus ([textFocused]),
 * nor with a modifier held; null for any other key. While a dialog or sheet is open ([dialogOpen]) no key is a shortcut,
 * so nothing behind it changes and Esc reaches the dialog, which it closes.
 */
fun shortcutFor(
    press: KeyPress,
    tab: AppTab,
    textFocused: Boolean,
    helpOpen: Boolean = false,
    dialogOpen: Boolean = false,
): Shortcut? {
    if (press.other || dialogOpen) return null
    if (press.command) {
        val index = TAB_KEYS.indexOf(press.key)
        return when {
            index >= 0 -> Shortcut.Go(AppTab.entries[index])
            press.key == Key.R -> Shortcut.Refresh
            press.key == Key.Slash -> Shortcut.ToggleHelp
            else -> null
        }
    }
    if (press.shift) return null
    if (press.key == Key.Escape) return Shortcut.Close.takeIf { helpOpen || tab == AppTab.CALENDAR }
    if (textFocused) return null
    return when (tab) {
        AppTab.CALENDAR ->
            when (press.key) {
                Key.DirectionLeft -> Shortcut.PreviousMonth
                Key.DirectionRight -> Shortcut.NextMonth
                Key.T -> Shortcut.Today
                else -> null
            }
        AppTab.SUGGESTIONS ->
            when (press.key) {
                Key.J -> Shortcut.NextRow
                Key.K -> Shortcut.PreviousRow
                Key.A -> Shortcut.ReviewRow
                Key.R -> Shortcut.RejectRow
                else -> null
            }
        else -> null
    }
}

/**
 * The row [step] rows on from [current] in [order], held at either end; with no row focused (or one no longer listed),
 * J starts at the first row and K at the last. Null for an empty list.
 */
fun stepRow(
    order: List<String>,
    current: String?,
    step: Int,
): String? {
    if (order.isEmpty()) return null
    val at = order.indexOf(current)
    if (at < 0) return if (step > 0) order.first() else order.last()
    return order[(at + step).coerceIn(0, order.lastIndex)]
}

/** The row to focus once [removed] leaves [order]: the one after it, else the one before it; null when none is left. */
fun rowAfterRemoving(
    order: List<String>,
    removed: String,
): String? {
    val at = order.indexOf(removed)
    if (at < 0) return null
    return order.getOrNull(at + 1) ?: order.getOrNull(at - 1)
}

/** A line of the shortcut list: its [keys], each shown as a key, and [what] they do. */
data class ShortcutLine(
    val keys: List<String>,
    val what: String,
)

/** The command key's name on this platform: ⌘ on macOS ([mac]), else Ctrl. */
fun commandKey(mac: Boolean = isMac): String = if (mac) "⌘" else "Ctrl"

/** The shortcut list, as ⌘/ shows it. */
fun shortcutLines(mac: Boolean = isMac): List<ShortcutLine> {
    val command = commandKey(mac)
    return listOf(
        ShortcutLine(listOf(command, "1–5"), AppTab.entries.joinToString { it.title }),
        ShortcutLine(listOf(command, "R"), "Refresh this page"),
        ShortcutLine(listOf("←", "→", "T"), "Calendar: previous, next month, today"),
        ShortcutLine(listOf("J", "K"), "Suggestions: next, previous"),
        ShortcutLine(listOf("A", "R"), "Suggestions: review to accept, reject"),
        ShortcutLine(listOf("Esc"), "Close a panel or dialog"),
        ShortcutLine(listOf(command, "/"), "Show or hide this list"),
    )
}

/**
 * The shell's shortcut state, shared with its pages: whether the shortcut list is open ([helpOpen]), and the current
 * page's handler for its own keys ([screen]), such as the Suggestions list's J, K, A and R.
 */
class ShortcutState {
    var helpOpen by mutableStateOf(false)

    /** The current page's own keys; true when it handled the shortcut. */
    var screen: ((Shortcut) -> Boolean)? = null
}

/** The shell's [ShortcutState]; null outside the connected shell, where no page header shows the hint. */
val LocalShortcuts = staticCompositionLocalOf<ShortcutState?> { null }

/**
 * Passes the window's key events to the shell, which registers its [handler]: `Window(onPreviewKeyEvent = …)` sees every
 * key, whatever has focus, so the shortcuts work app-wide.
 */
class ShortcutRouter {
    internal var handler: ((KeyPress) -> Boolean)? = null

    /** Handles [event] as it goes down; true when it was a shortcut. */
    fun onKeyEvent(event: KeyEvent): Boolean = event.type == KeyEventType.KeyDown && press(event.toPress())

    /** Handles [press]; true when it was a shortcut. */
    fun press(press: KeyPress): Boolean = handler?.invoke(press) ?: false
}
