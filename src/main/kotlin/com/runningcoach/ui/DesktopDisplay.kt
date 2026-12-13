package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsBlocking
import com.runningcoach.app.prefsIo
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * The display choices in the preferences file. An unreadable file reads as the defaults, its failure logged: display
 * choices are not worth interrupting anyone for. The file is small local JSON, read at once (SPEC AC 103).
 */
internal class PreferencesDisplayStore(
    private val services: AppServices,
) : DisplayStore {
    override val place = "on this computer"

    override fun load(): SavedDisplay =
        try {
            services.prefsBlocking("read") { it.load() }.display.let { saved ->
                SavedDisplay(
                    Units.entries.firstOrNull { it.name == saved.units },
                    ThemeMode.entries.firstOrNull { it.name == saved.theme } ?: ThemeMode.SYSTEM,
                    FormDisplay.entries.firstOrNull { it.name == saved.formDisplay } ?: FormDisplay.FOLLOW_INTERVALS,
                )
            }
        } catch (e: PreferencesException) {
            services.logger("Could not read the preferences file: ${e::class.simpleName}")
            SavedDisplay()
        }

    override suspend fun save(
        units: Units?,
        theme: ThemeMode,
        formDisplay: FormDisplay,
    ) {
        services.prefsIo("save") { p ->
            p.update { it.copy(display = DisplayPrefs(units?.name, theme.name, formDisplay.name)) }
        }
    }
}

/** The desktop's display choices in [services]' preferences file; a logout removing all local data resets them. */
fun DisplayHolder(
    services: AppServices,
    scope: CoroutineScope,
    cleared: Flow<Int> = emptyFlow(),
): DisplayHolder = DisplayHolder(PreferencesDisplayStore(services), scope, services.logger, cleared)
