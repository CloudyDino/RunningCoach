package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * What a load that [e] stopped says (QA-17): what went wrong in plain words, its HTTP status when there was one, and
 * what to do, never the request line ("GET /athlete/… failed after 5 attempts").
 */
internal fun loadErrorText(
    e: com.runningcoach.data.IntervalsApiException,
    session: com.runningcoach.app.AthleteSession,
): String = readLoadErrorText(e, session.client.oauth, session.athleteIds, session.athleteName)

/** What a load that [e] stopped says, as [readLoadErrorText] does for this device. */
internal fun loadErrorText(e: com.runningcoach.data.IntervalsApiException): String = readLoadErrorText(e)

/** Calls [action] for every athlete selected after now; the current athlete is the caller's to load. */
internal fun com.runningcoach.app.AthleteSession.onAthleteChange(
    scope: CoroutineScope,
    action: () -> Unit,
): Job = scope.launch { selectedAthleteId.drop(1).collect { action() } }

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

    override suspend fun athleteSettings(athleteId: String): AthleteSettings =
        session.services.prefsIo("read") { it.load().settings(athleteId) }

    override suspend fun updateAthleteSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AthleteSettings = session.services.prefsIo("use") { it.updateAthlete(athleteId, transform) }

    override fun loadErrorText(e: IntervalsApiException): String =
        readLoadErrorText(e, session.client.oauth, session.athleteIds, session.athleteName)
}

/** Settings → Time off and injuries for [session], its spans written through [availability]; loads log to its logger. */
internal fun TimeOffHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    availability: AvailabilityService = AvailabilityService(session),
    onChanged: () -> Unit = {},
): TimeOffHolder = TimeOffHolder(DesktopTimeOffSession(session, availability), scope, session.services.logger, onChanged)

/** [session]'s away periods in the preferences file. */
internal fun AwayPeriodsHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): AwayPeriodsHolder = AwayPeriodsHolder(DesktopTimeOffSession(session), scope, session.services.logger, onChanged)
