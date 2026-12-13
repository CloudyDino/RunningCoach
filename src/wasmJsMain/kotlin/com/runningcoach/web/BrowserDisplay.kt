package com.runningcoach.web

import com.runningcoach.data.KeyValueStore
import com.runningcoach.ui.DisplayStore
import com.runningcoach.ui.FormDisplay
import com.runningcoach.ui.SavedDisplay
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

    fun formDisplay(): FormDisplay =
        try {
            storage.get(FORM_DISPLAY_KEY)?.let { saved -> FormDisplay.entries.firstOrNull { it.name == saved } }
        } catch (e: Exception) {
            null
        } ?: FormDisplay.FOLLOW_INTERVALS

    fun saveUnits(units: Units) = storage.set(UNITS_KEY, units.name)

    fun saveTheme(theme: ThemeMode) = storage.set(THEME_KEY, theme.name)

    fun saveFormDisplay(formDisplay: FormDisplay) = storage.set(FORM_DISPLAY_KEY, formDisplay.name)

    /** Back to the defaults: the owner's own units and Form preference from intervals.icu and the system theme. */
    fun clear() {
        storage.remove(UNITS_KEY)
        storage.remove(THEME_KEY)
        storage.remove(FORM_DISPLAY_KEY)
    }

    companion object {
        const val UNITS_KEY = "runningcoach.display.units"
        const val THEME_KEY = "runningcoach.display.theme"
        const val FORM_DISPLAY_KEY = "runningcoach.display.form"
    }
}

/** The display choices in this browser's own storage, as [display] keeps them. */
internal class BrowserDisplayStore(
    private val display: BrowserDisplay,
) : DisplayStore {
    override val place = "in this browser"

    override fun load(): SavedDisplay =
        try {
            SavedDisplay(display.units(), display.theme(), display.formDisplay())
        } catch (e: Exception) {
            SavedDisplay(theme = display.theme(), error = "Could not read distance units from this browser.")
        }

    override suspend fun save(
        units: Units?,
        theme: ThemeMode,
        formDisplay: FormDisplay,
    ) {
        units?.let(display::saveUnits)
        display.saveTheme(theme)
        display.saveFormDisplay(formDisplay)
    }
}
