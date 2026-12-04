package com.runningcoach.ui

import androidx.compose.ui.input.key.Key
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
