package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate

/**
 * The desktop's [AthleteSummaries]: every listed athlete's week read from [session]. [pendingWritable] is the writable
 * suggestions each athlete's last analysis left, which flag that athlete (SPEC AC 101, 102).
 */
class AthleteSummariesHolder(
    private val session: AthleteSession,
    scope: CoroutineScope,
    pendingWritable: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap()),
) {
    private val summariesOf =
        AthleteSummaries(scope, { session.athleteIds }, session.athletes, pendingWritable, ::weekOf, session.services.logger)

    /** The summary of each listed athlete whose week has been read; an athlete removed from the list has none. */
    val summaries: StateFlow<Map<String, AthleteSummary>> = summariesOf.summaries

    /** Reads this week's progress for every listed athlete again. */
    fun load(): Job = summariesOf.load()

    /** [athleteId]'s progress through this week's planned workouts, null with no plan applied. */
    private suspend fun weekOf(athleteId: String): WeekProgress? {
        val plan = session.trainingPlan(athleteId)
        val folderId = plan.trainingPlanId ?: return null
        val today = session.today(plan).toKotlinLocalDate()
        val monday = mondayOnOrBefore(today)
        val runs = session.activities(monday.toJavaLocalDate(), today.toJavaLocalDate(), athleteId = athleteId)
        val events = session.eventsOverlapping(monday.toJavaLocalDate(), monday.plusWeeks(1).minusDays(1).toJavaLocalDate(), athleteId)
        return athleteWeekProgress(folderId, today, runs, events)
    }
}
