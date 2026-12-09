package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.prefsIo
import com.runningcoach.app.todayFor
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate

/** Time off on desktop: [session]'s reads, and away periods and injury reports in the preferences file. */
internal class DesktopTimeOffSession(
    private val session: AthleteSession,
) : TimeOffSession {
    override val selectedAthleteId get() = session.selectedAthleteId
    override val selectionEpoch get() = session.selectionEpoch
    override val oauth get() = session.client.oauth
    override val availability = AvailabilityService(session)

    override suspend fun today(): LocalDate = session.today().toKotlinLocalDate()

    override fun fallbackToday(): LocalDate = todayFor(null, session.services.clock).toKotlinLocalDate()

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = session.eventsOverlapping(from.toJavaLocalDate(), to.toJavaLocalDate(), athleteId)

    override suspend fun injuryEvents(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = session.analysisInjuryEvents(from, to)

    override suspend fun athleteSettings(athleteId: String): AthleteSettings =
        session.services.prefsIo("read") { it.load().settings(athleteId) }

    override suspend fun updateAthleteSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AthleteSettings = session.services.prefsIo("use") { it.updateAthlete(athleteId, transform) }

    override fun loadErrorText(e: IntervalsApiException): String = loadErrorText(e, session)
}

/** Settings → Time off and injuries for [session]. */
internal fun TimeOffHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): TimeOffHolder = TimeOffHolder(DesktopTimeOffSession(session), scope, onChanged)

/** [session]'s away periods in the preferences file. */
internal fun AwayPeriodsHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): AwayPeriodsHolder = AwayPeriodsHolder(DesktopTimeOffSession(session), scope, onChanged)
