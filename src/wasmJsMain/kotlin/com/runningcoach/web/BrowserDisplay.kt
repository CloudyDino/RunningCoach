package com.runningcoach.web

import com.runningcoach.data.KeyValueStore
import com.runningcoach.ui.Units
import com.runningcoach.ui.theme.ThemeMode

/** The display choices this browser keeps in [storage] (its `localStorage`); removing local data clears them. */
internal class BrowserDisplay(
    private val storage: KeyValueStore,
) {
    /** The saved units; null when none are saved. Throws when the storage cannot be read. */
    fun units(): Units? = storage.get(UNITS_KEY)?.let { saved -> Units.entries.firstOrNull { it.name == saved } }

    /** The saved theme, else the system's; an unreadable storage gives the default too. */
    fun theme(): ThemeMode =
        try {
            storage.get(THEME_KEY)?.let { saved -> ThemeMode.entries.firstOrNull { it.name == saved } }
        } catch (e: Exception) {
            null
        } ?: ThemeMode.SYSTEM

    fun saveUnits(units: Units) = storage.set(UNITS_KEY, units.name)

    fun saveTheme(theme: ThemeMode) = storage.set(THEME_KEY, theme.name)

    /** Back to the defaults: the owner's own units from intervals.icu and the system theme. */
    fun clear() {
        storage.remove(UNITS_KEY)
        storage.remove(THEME_KEY)
    }

    companion object {
        const val UNITS_KEY = "runningcoach.display.units"
        const val THEME_KEY = "runningcoach.display.theme"
    }
}
