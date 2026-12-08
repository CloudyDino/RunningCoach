package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsBlocking
import com.runningcoach.app.prefsIo
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** The saved display choices. */
data class DisplayState(
    val units: Units = Units.MILES,
    val theme: ThemeMode = ThemeMode.SYSTEM,
)

/**
 * Reads and saves [DisplayState] in the preferences file; an unreadable file keeps the defaults. The saved choices are
 * read on construction, so the first frame, the launch screen included, has the saved theme (SPEC AC 103); the file is
 * small local JSON.
 */
class DisplayHolder(
    private val services: AppServices,
    private val scope: CoroutineScope,
    cleared: Flow<Int> = emptyFlow(),
) {
    private val mutableState = MutableStateFlow(stored())
    val state: StateFlow<DisplayState> = mutableState.asStateFlow()

    init {
        // A logout that removed all local data reset the preferences file, so the display goes back to its defaults.
        scope.launch { cleared.drop(1).collect { mutableState.value = stored() } }
    }

    private fun stored(): DisplayState = logged { services.prefsBlocking("read") { it.load() } }?.display?.toState() ?: DisplayState()

    fun setUnits(units: Units): Job = save(state.value.copy(units = units))

    fun setTheme(theme: ThemeMode): Job = save(state.value.copy(theme = theme))

    private fun save(next: DisplayState): Job {
        mutableState.value = next
        return scope.launch {
            logged { services.prefsIo("save") { p -> p.update { it.copy(display = DisplayPrefs(next.units.name, next.theme.name)) } } }
        }
    }

    /** Display choices are not worth interrupting anyone for: a preferences failure is logged and the defaults stay. */
    private inline fun <T : Any> logged(io: () -> T): T? =
        try {
            io()
        } catch (e: PreferencesException) {
            services.logger(e.message.orEmpty())
            null
        }

    private fun DisplayPrefs.toState() =
        DisplayState(
            units = Units.entries.firstOrNull { it.name == units } ?: Units.MILES,
            theme = ThemeMode.entries.firstOrNull { it.name == theme } ?: ThemeMode.SYSTEM,
        )
}
