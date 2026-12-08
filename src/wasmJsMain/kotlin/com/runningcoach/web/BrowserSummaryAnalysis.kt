package com.runningcoach.web

import com.runningcoach.app.AnalysisSession
import com.runningcoach.app.PreferencesServices
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.ScopedPreferencesAccess

/**
 * [calendar]'s analysis for the Dashboard's suggestions card and the sidebar count, read-only: a browser with no record
 * yet analyses as the desktop does with a fresh preferences file, with no local settings and no plan records, so its plan
 * suggestions are not writable (AC 63). Every write refuses; an existing record is read as the analysis always reads it.
 */
internal class BrowserSummaryAnalysis(
    private val calendar: BrowserCalendarSession,
    private val record: BrowserRecordPresence,
) : AnalysisSession by calendar {
    private val stored = calendar.verificationPreferences.preferences as ScopedPreferencesAccess

    override val verificationPreferences =
        object : PreferencesServices {
            override val preferences =
                object : ScopedPreferencesAccess {
                    override suspend fun load() = if (record.missing()) empty() else stored.load()

                    override suspend fun loadScoped(resources: Set<String>) =
                        if (record.missing()) empty() else stored.loadScoped(resources)

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = refuse()

                    override suspend fun updateScoped(
                        resources: Set<String>,
                        transform: (AppPreferences) -> AppPreferences,
                    ): AppPreferences = refuse()
                }
        }

    private fun empty() = AppPreferences(ownerAthleteId = calendar.ownerId)

    private fun refuse(): Nothing = throw PreferencesAccessException("The suggestions summary only reads; open Suggestions to make changes")
}
