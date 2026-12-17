package com.runningcoach.ui

import androidx.compose.runtime.staticCompositionLocalOf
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun preferredUnits(preference: String?): Units = if (preference == "meters") Units.KILOMETRES else Units.MILES

/** Whether form uses the device's intervals.icu preference or a local override. */
enum class FormDisplay { FOLLOW_INTERVALS, PERCENT_OF_FITNESS, ABSOLUTE }

/** The shared effective choice used by the Dashboard and plan preview. */
val LocalFormAsPercent = staticCompositionLocalOf { false }

/** The display choices in effect. */
data class DisplayState(
    val units: Units = Units.MILES,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val formDisplay: FormDisplay = FormDisplay.FOLLOW_INTERVALS,
    val ownerFormAsPercent: Boolean = false,
) {
    val formAsPercent: Boolean
        get() =
            when (formDisplay) {
                FormDisplay.FOLLOW_INTERVALS -> ownerFormAsPercent
                FormDisplay.PERCENT_OF_FITNESS -> true
                FormDisplay.ABSOLUTE -> false
            }
}

/** What a [DisplayStore] holds: [units] null until chosen; [error] what to show when they could not be read. */
data class SavedDisplay(
    val units: Units? = null,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val formDisplay: FormDisplay = FormDisplay.FOLLOW_INTERVALS,
    val error: String? = null,
)

/** Where this device keeps the display choices: the desktop's preferences file, a browser's own storage. */
interface DisplayStore {
    /** Where a failed save says it failed: "in this browser". */
    val place: String

    /** The saved choices, read at once so the first frame has the saved theme (SPEC AC 103). */
    fun load(): SavedDisplay

    /** Saves [units] (none chosen when null), [theme] and [formDisplay]; throws when they could not be saved. */
    suspend fun save(
        units: Units?,
        theme: ThemeMode,
        formDisplay: FormDisplay,
    )
}

/** A display choice that could not be read or saved, to show beside the choices. */
data class DisplayErrors(
    val units: String? = null,
    val theme: String? = null,
    val form: String? = null,
)

/**
 * The display choices of this device, from [store]. Until units are chosen they follow the connected owner's
 * intervals.icu preference ([followOwnerUnits]). Form follows the owner's `icu_form_as_percent` preference until
 * overridden. A choice shows once saved; one that could not be saved stays as it was, with the reason in [errors].
 * Removing all local data ([cleared]) goes back to the defaults.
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
    private val saveMutex = Mutex()
    private var ownerFormPreferenceUnread = false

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
        ownerFormPreferenceUnread = false
        mutableState.value = DisplayState(saved.units ?: Units.MILES, saved.theme, saved.formDisplay)
        mutableErrors.value = DisplayErrors(units = saved.error)
    }

    fun setUnits(units: Units): Job =
        save(DisplayField.UNITS, {
            store.save(units, state.value.theme, state.value.formDisplay)
        }) {
            unitsChosen = true
            mutableState.update { it.copy(units = units) }
            mutableErrors.update { it.copy(units = null) }
        }

    fun setTheme(theme: ThemeMode): Job =
        save(DisplayField.THEME, {
            store.save(state.value.units.takeIf { unitsChosen }, theme, state.value.formDisplay)
        }) {
            mutableState.update { it.copy(theme = theme) }
            mutableErrors.update { it.copy(theme = null) }
        }

    fun setFormDisplay(formDisplay: FormDisplay): Job =
        save(DisplayField.FORM, {
            store.save(state.value.units.takeIf { unitsChosen }, state.value.theme, formDisplay)
        }) {
            mutableState.update { it.copy(formDisplay = formDisplay) }
            mutableErrors.update {
                it.copy(form = OWNER_FORM_UNREAD.takeIf { formDisplay == FormDisplay.FOLLOW_INTERVALS && ownerFormPreferenceUnread })
            }
        }

    private fun save(
        field: DisplayField,
        persist: suspend () -> Unit,
        saved: () -> Unit,
    ): Job =
        scope.launch {
            saveMutex.withLock {
                try {
                    persist()
                    saved()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Could not save display preferences: ${e::class.simpleName}")
                    mutableErrors.update {
                        when (field) {
                            DisplayField.UNITS -> it.copy(units = "Could not save distance units ${store.place}.")
                            DisplayField.THEME -> it.copy(theme = "Could not save the theme ${store.place}.")
                            DisplayField.FORM -> it.copy(form = "Could not save form display ${store.place}.")
                        }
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

    /** The owner's intervals.icu Form display preference, used until a device-local choice is saved. */
    fun followOwnerForm(asPercent: Boolean?) {
        ownerFormPreferenceUnread = false
        mutableState.update { it.copy(ownerFormAsPercent = asPercent == true) }
        clearOwnerFormUnread()
    }

    /** The owner's units could not be read: until units are chosen, say so beside them. */
    fun ownerUnitsUnread() {
        if (!unitsChosen) mutableErrors.update { it.copy(units = OWNER_UNITS_UNREAD) }
    }

    fun ownerFormUnread() {
        ownerFormPreferenceUnread = true
        if (state.value.formDisplay == FormDisplay.FOLLOW_INTERVALS) mutableErrors.update { it.copy(form = OWNER_FORM_UNREAD) }
    }

    /**
     * A session starts, perhaps another account's: the last one's owner's units, and any failure to read them, no longer
     * apply; until this one's are read, unchosen units are the default.
     */
    fun sessionStarted() {
        if (!unitsChosen) mutableState.update { it.copy(units = DisplayState().units) }
        ownerFormPreferenceUnread = false
        mutableState.update { it.copy(ownerFormAsPercent = false) }
        clearOwnerUnitsUnread()
        clearOwnerFormUnread()
    }

    private fun clearOwnerUnitsUnread() = mutableErrors.update { if (it.units == OWNER_UNITS_UNREAD) it.copy(units = null) else it }

    private fun clearOwnerFormUnread() = mutableErrors.update { if (it.form == OWNER_FORM_UNREAD) it.copy(form = null) else it }

    private companion object {
        enum class DisplayField { UNITS, THEME, FORM }

        const val OWNER_UNITS_UNREAD = "Could not read your distance units from intervals.icu; choose them here."
        const val OWNER_FORM_UNREAD = "Could not read your Form display preference from intervals.icu; choose it here."
    }
}
