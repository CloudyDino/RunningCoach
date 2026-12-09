package com.runningcoach.ui

import com.runningcoach.app.AvailabilityService
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * What Settings → Time off and injuries and the calendar's span editor need of a connected session, on desktop and in
 * the browser: the selected athlete, the athlete's own today, their calendar events, the app-kept settings that hold
 * away periods and injury reports (desktop's preferences file, the browser's own record), and the availability writes.
 */
interface TimeOffSession {
    val selectedAthleteId: StateFlow<String>
    val selectionEpoch: Long

    /** Whether the credential is OAuth, which words read failures differently. */
    val oauth: Boolean

    /** Writes the athlete's sick, injured and holiday events. */
    val availability: AvailabilityService

    /** Today in the selected athlete's `/training-plan` timezone. */
    suspend fun today(): LocalDate

    /** Today before the athlete's timezone has been read. */
    fun fallbackToday(): LocalDate

    /** [athleteId]'s events whose covered range overlaps [from] through [to], however long before it they began. */
    suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent>

    /** Marked report candidates only, bounded by date and filtered to injury/illness categories by the API. */
    suspend fun injuryEvents(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = eventsOverlapping(from, to, athleteId).filter { it.category == "INJURED" || it.category == "SICK" }

    /** [athleteId]'s app-kept settings; a failure throws [com.runningcoach.app.PreferencesException]. */
    suspend fun athleteSettings(athleteId: String): AthleteSettings

    /** Stores [transform] of [athleteId]'s app-kept settings and returns them; a failure throws [com.runningcoach.app.PreferencesException]. */
    suspend fun updateAthleteSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AthleteSettings

    /** What a load that [e] stopped says. */
    fun loadErrorText(e: IntervalsApiException): String

    /**
     * A stable identity for a new entry's create, kept by its editor across every save and Check again, so a browser
     * create can be recovered after a reload; null where creates are not journalled (desktop).
     */
    fun newCreateIntent(): String? = null
}

/** Calls [action] for every athlete selected after now; the current athlete is the caller's to load. */
internal fun TimeOffSession.onAthleteChange(
    scope: CoroutineScope,
    action: () -> Unit,
): Job = scope.launch { selectedAthleteId.drop(1).collect { action() } }
