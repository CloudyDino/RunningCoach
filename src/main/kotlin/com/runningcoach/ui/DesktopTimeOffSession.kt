package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import kotlinx.datetime.LocalDate

/** Time off on desktop: [session]'s reads, and away periods and injury reports in the preferences file. */
internal class DesktopTimeOffSession(
    private val session: AthleteSession,
    override val availability: AvailabilityService = AvailabilityService(session),
) : TimeOffSession {
    override val selectedAthleteId get() = session.selectedAthleteId
    override val selectionEpoch get() = session.selectionEpoch
    override val oauth get() = session.client.oauth

    override suspend fun today(): LocalDate = session.today()

    override fun fallbackToday(): LocalDate = session.deviceToday()

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = session.reads.eventsOverlapping(from, to, athleteId)

    override suspend fun injuryEvents(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = session.analysisInjuryEvents(from, to, athleteId)

    override suspend fun injuryEvents(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = session.analysisInjuryEvents(from, to, athleteId)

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
): TimeOffHolder = TimeOffHolder(DesktopTimeOffSession(session), scope, session.services.logger, onChanged)

/** [session]'s away periods in the preferences file. */
internal fun AwayPeriodsHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): AwayPeriodsHolder = AwayPeriodsHolder(DesktopTimeOffSession(session), scope, session.services.logger, onChanged)
