package com.runningcoach.ui

import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The display choices in effect. */
data class DisplayState(
    val units: Units = Units.MILES,
    val theme: ThemeMode = ThemeMode.SYSTEM,
)

/** What a [DisplayStore] holds: [units] null until chosen; [error] what to show when they could not be read. */
data class SavedDisplay(
    val units: Units? = null,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val error: String? = null,
)

/** Where this device keeps the display choices: the desktop's preferences file, a browser's own storage. */
interface DisplayStore {
    /** Where a failed save says it failed: "in this browser". */
    val place: String

    /** The saved choices, read at once so the first frame has the saved theme (SPEC AC 103). */
    fun load(): SavedDisplay

    /** Saves [units] (none chosen when null) and [theme]; throws when they could not be saved. */
    suspend fun save(
        units: Units?,
        theme: ThemeMode,
    )
}

/** A display choice that could not be read or saved, to show beside the choices. */
data class DisplayErrors(
    val units: String? = null,
    val theme: String? = null,
)

/**
 * The display choices of this device, from [store]. Until units are chosen they follow the connected owner's
 * intervals.icu preference ([followOwnerUnits]). A choice shows once saved; one that could not be saved stays as it was,
 * with the reason in [errors]. Removing all local data ([cleared]) goes back to the defaults.
 */
class DisplayHolder(
    private val store: DisplayStore,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    cleared: Flow<Int> = emptyFlow(),
) {
    private val mutableState = MutableStateFlow(DisplayState())
    val state: StateFlow<DisplayState> = mutableState.asStateFlow()
    private val mutableErrors = MutableStateFlow(DisplayErrors())
    val errors: StateFlow<DisplayErrors> = mutableErrors.asStateFlow()

    /** Whether units were chosen on this device, so the owner's own no longer apply. */
    var unitsChosen = false
        private set

    init {
        read()
        scope.launch { cleared.drop(1).collect { read() } }
    }

    private fun read() {
        val saved = store.load()
        unitsChosen = saved.units != null
        mutableState.value = DisplayState(saved.units ?: Units.MILES, saved.theme)
        mutableErrors.value = DisplayErrors(units = saved.error)
    }

    fun setUnits(units: Units): Job =
        save(units, state.value.theme) {
            unitsChosen = true
            mutableState.update { it.copy(units = units) }
            mutableErrors.update { it.copy(units = null) }
        }

    fun setTheme(theme: ThemeMode): Job =
        save(units = null, theme) {
            mutableState.update { it.copy(theme = theme) }
            mutableErrors.update { it.copy(theme = null) }
        }

    private fun save(
        units: Units?,
        theme: ThemeMode,
        saved: () -> Unit,
    ): Job =
        scope.launch {
            try {
                store.save(units ?: state.value.units.takeIf { unitsChosen }, theme)
                saved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(e.message.orEmpty())
                mutableErrors.update {
                    if (units != null) {
                        it.copy(units = "Could not save distance units ${store.place}.")
                    } else {
                        it.copy(theme = "Could not save the theme ${store.place}.")
                    }
                }
            }
        }

    /** The owner's intervals.icu [preference], used until units are chosen here; it was read, so any failure to is past. */
    fun followOwnerUnits(preference: String?) {
        if (!unitsChosen) {
            mutableState.update { it.copy(units = preferredUnits(preference)) }
            clearOwnerUnitsUnread()
        }
    }

    /** The owner's units could not be read: until units are chosen, say so beside them. */
    fun ownerUnitsUnread() {
        if (!unitsChosen) mutableErrors.update { it.copy(units = OWNER_UNITS_UNREAD) }
    }

    /**
     * A session starts, perhaps another account's: the last one's owner's units, and any failure to read them, no longer
     * apply; until this one's are read, unchosen units are the default.
     */
    fun sessionStarted() {
        if (!unitsChosen) mutableState.update { it.copy(units = DisplayState().units) }
        clearOwnerUnitsUnread()
    }

    private fun clearOwnerUnitsUnread() = mutableErrors.update { if (it.units == OWNER_UNITS_UNREAD) it.copy(units = null) else it }

    private companion object {
        const val OWNER_UNITS_UNREAD = "Could not read your distance units from intervals.icu; choose them here."
    }
}
