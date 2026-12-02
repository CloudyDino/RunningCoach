package com.runningcoach.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.runningcoach.app.AppServices
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.formatMinSec
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

/** The unit distances and paces are shown in. */
enum class Units(
    val distanceLabel: String,
    private val metres: Double,
) {
    MILES("mi", METERS_PER_MILE),
    KILOMETRES("km", 1000.0),
    ;

    /** [distanceM] as a number in this unit. */
    fun of(distanceM: Double): Double = distanceM / metres

    /** [distanceM] in this unit, one decimal place, without the label. */
    fun distance(distanceM: Double): String = formatOneDecimal(distanceM / metres)

    /** [distanceM] with its label, for example `7.4 mi`. */
    fun distanceWithUnit(distanceM: Double): String = "${distance(distanceM)} $distanceLabel"

    /** A sec/mi pace as `m:ss /mi` or `m:ss /km`. */
    fun pace(secPerMi: Double): String = "${formatMinSec((secPerMi * metres / METERS_PER_MILE).roundToLong())} /$distanceLabel"
}

val LocalUnits = staticCompositionLocalOf { Units.MILES }

/** The saved display choices. */
data class DisplayState(
    val units: Units = Units.MILES,
    val theme: ThemeMode = ThemeMode.SYSTEM,
)

/** Reads and saves [DisplayState] in the preferences file; an unreadable file keeps the defaults. */
class DisplayHolder(
    private val services: AppServices,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(DisplayState())
    val state: StateFlow<DisplayState> = mutableState.asStateFlow()

    fun load(): Job =
        scope.launch {
            val prefs = prefs("read") { it.load() } ?: return@launch
            mutableState.value = prefs.display.toState()
        }

    fun setUnits(units: Units): Job = save(state.value.copy(units = units))

    fun setTheme(theme: ThemeMode): Job = save(state.value.copy(theme = theme))

    private fun save(next: DisplayState): Job {
        mutableState.value = next
        return scope.launch { prefs("save") { p -> p.update { it.copy(display = DisplayPrefs(next.units.name, next.theme.name)) } } }
    }

    /** Display choices are not worth interrupting anyone for: a preferences failure is logged and the defaults stay. */
    private suspend fun <T : Any> prefs(
        verb: String,
        block: (PreferencesStore) -> T,
    ): T? =
        try {
            services.prefsIo(verb, block)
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
