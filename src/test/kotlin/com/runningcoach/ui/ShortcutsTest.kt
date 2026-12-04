package com.runningcoach.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.runningcoach.ui.components.OpenDialogs
import com.runningcoach.ui.components.TextFocus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The keyboard shortcuts' key → action mapping and the Suggestions list's row stepping (DESIGN "Keyboard shortcuts"). */
class ShortcutsTest {
    private fun on(
        tab: AppTab,
        key: Key,
        command: Boolean = false,
        textFocused: Boolean = false,
        helpOpen: Boolean = false,
    ) = shortcutFor(KeyPress(key, command = command), tab, textFocused, helpOpen)

    @Test
    fun `command 1 to 5 open the pages in sidebar order, and command R and slash work on every page, even while typing`() {
        val digits = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five)
        assertEquals(AppTab.entries.map { Shortcut.Go(it) }, digits.map { on(AppTab.SETTINGS, it, command = true, textFocused = true) })
        for (tab in AppTab.entries) {
            assertEquals(Shortcut.Refresh, on(tab, Key.R, command = true, textFocused = true))
            assertEquals(Shortcut.ToggleHelp, on(tab, Key.Slash, command = true))
        }
        assertNull(on(AppTab.DASHBOARD, Key.Six, command = true))
        assertNull(shortcutFor(KeyPress(Key.One, command = true, other = true), AppTab.DASHBOARD, textFocused = false))
    }

    @Test
    fun `arrows and T step the calendar, and J, K, A and R work the suggestions, on their own pages only`() {
        assertEquals(Shortcut.PreviousMonth, on(AppTab.CALENDAR, Key.DirectionLeft))
        assertEquals(Shortcut.NextMonth, on(AppTab.CALENDAR, Key.DirectionRight))
        assertEquals(Shortcut.Today, on(AppTab.CALENDAR, Key.T))
        assertEquals(
            listOf(Shortcut.NextRow, Shortcut.PreviousRow, Shortcut.ReviewRow, Shortcut.RejectRow),
            listOf(Key.J, Key.K, Key.A, Key.R).map { on(AppTab.SUGGESTIONS, it) },
        )
        assertNull(on(AppTab.SUGGESTIONS, Key.T))
        assertNull(on(AppTab.CALENDAR, Key.J))
        assertNull(on(AppTab.GENERATE, Key.R))
        assertNull(shortcutFor(KeyPress(Key.J, shift = true), AppTab.SUGGESTIONS, textFocused = false))
    }

    @Test
    fun `single keys never fire while a text field has focus`() {
        listOf(Key.J, Key.K, Key.A, Key.R).forEach { assertNull(on(AppTab.SUGGESTIONS, it, textFocused = true)) }
        listOf(Key.DirectionLeft, Key.DirectionRight, Key.T).forEach { assertNull(on(AppTab.CALENDAR, it, textFocused = true)) }
    }

    @Test
    fun `while a dialog or sheet is open no key is a shortcut, Esc included, so it reaches the dialog`() {
        val keys = listOf(Key.J, Key.K, Key.A, Key.R, Key.Escape)
        for (tab in AppTab.entries) {
            keys.forEach { assertNull(shortcutFor(KeyPress(it), tab, textFocused = false, dialogOpen = true), "$tab $it") }
            assertNull(shortcutFor(KeyPress(Key.R, command = true), tab, textFocused = false, dialogOpen = true))
            assertNull(shortcutFor(KeyPress(Key.One, command = true), tab, textFocused = false, dialogOpen = true))
            assertNull(shortcutFor(KeyPress(Key.Slash, command = true), tab, textFocused = false, helpOpen = true, dialogOpen = true))
        }
    }

    @Test
    fun `a dialog counts as open from its first composition until its last one is gone`() {
        val dialogs = OpenDialogs()
        dialogs.enter()
        dialogs.enter()
        dialogs.leave()
        assertTrue(dialogs.open)
        dialogs.leave()
        assertFalse(dialogs.open)
        dialogs.leave()
        dialogs.enter()
        assertTrue(dialogs.open, "an extra leave never goes below none")
    }

    @Test
    fun `typing counts until the last focused input lets go, and never below none`() {
        val focus = TextFocus()
        focus.enter()
        focus.enter()
        focus.leave()
        assertTrue(focus.focused)
        focus.leave()
        assertFalse(focus.focused)
        focus.leave()
        focus.enter()
        assertTrue(focus.focused, "an extra leave never goes below none")
    }

    // KeyEvent's test constructor is marked internal to Compose UI; the app's own mapping is what is under test.
    @OptIn(InternalComposeUiApi::class)
    @Test
    fun `the command key is Meta on macOS and Ctrl elsewhere, and the other one or Alt is a modifier no shortcut takes`() {
        fun press(
            mac: Boolean,
            meta: Boolean = false,
            ctrl: Boolean = false,
            alt: Boolean = false,
            shift: Boolean = false,
        ) = KeyEvent(
            Key.R,
            KeyEventType.KeyDown,
            isMetaPressed = meta,
            isCtrlPressed = ctrl,
            isAltPressed = alt,
            isShiftPressed = shift,
        ).toPress(mac)

        assertEquals(KeyPress(Key.R, command = true), press(mac = true, meta = true))
        assertEquals(KeyPress(Key.R, other = true), press(mac = true, ctrl = true))
        assertEquals(KeyPress(Key.R, command = true), press(mac = false, ctrl = true))
        assertEquals(KeyPress(Key.R, other = true), press(mac = false, meta = true))
        assertEquals(KeyPress(Key.R, other = true), press(mac = true, alt = true))
        assertEquals(KeyPress(Key.R, shift = true), press(mac = false, shift = true))
        // Ctrl+1 on a Mac switches no page.
        assertNull(shortcutFor(KeyEvent(Key.One, KeyEventType.KeyDown, isCtrlPressed = true).toPress(mac = true), AppTab.DASHBOARD, false))
    }

    @Test
    fun `Esc closes the open list anywhere, and the drawer on the calendar`() {
        assertEquals(Shortcut.Close, on(AppTab.GENERATE, Key.Escape, textFocused = true, helpOpen = true))
        assertEquals(Shortcut.Close, on(AppTab.CALENDAR, Key.Escape))
        assertNull(on(AppTab.GENERATE, Key.Escape))
    }

    @Test
    fun `J and K step through the rows, held at the ends, and a rejected row hands its focus on`() {
        val rows = listOf("a", "b", "c")
        assertEquals("a", stepRow(rows, null, 1))
        assertEquals("c", stepRow(rows, null, -1))
        assertEquals("b", stepRow(rows, "a", 1))
        assertEquals("c", stepRow(rows, "c", 1))
        assertEquals("a", stepRow(rows, "a", -1))
        assertEquals("a", stepRow(rows, "gone", 1))
        assertNull(stepRow(emptyList(), null, 1))

        assertEquals("c", rowAfterRemoving(rows, "b"))
        assertEquals("b", rowAfterRemoving(rows, "c"))
        assertNull(rowAfterRemoving(listOf("a"), "a"))
    }

    @Test
    fun `the list names the platform's command key`() {
        assertEquals(listOf("⌘", "1–5"), shortcutLines(mac = true).first().keys)
        assertEquals(listOf("Ctrl", "R"), shortcutLines(mac = false)[1].keys)
    }
}
