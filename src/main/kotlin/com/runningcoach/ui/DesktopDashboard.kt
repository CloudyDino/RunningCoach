package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow

/**
 * The desktop's Dashboard for [session]: its preferences file, an unreadable one read as empty, with no stored ceiling or
 * plan record (logged); the shared shell reloads it after an [com.runningcoach.app.AppEvent], not a write-gate tick.
 */
fun DashboardHolder(
    session: AthleteSession,
    scope: CoroutineScope,
): DashboardHolder =
    DashboardHolder(
        session,
        scope,
        { _, _ ->
            try {
                session.services.prefsIo("read") { it.load() }
            } catch (e: PreferencesException) {
                session.services.logger("Dashboard preferences unreadable: ${e.message}")
                AppPreferences()
            }
        },
        emptyFlow(),
        { loadErrorText(it, session) },
        session.services.logger,
    )
