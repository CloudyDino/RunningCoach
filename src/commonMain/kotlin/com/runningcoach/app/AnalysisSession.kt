package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** Account reads and preferences used by plan analysis, with dates in the athlete's calendar. */
interface AnalysisSession : VerificationSession {
    val analysisOwnerId: String
    override val verificationOwnerId: String get() = analysisOwnerId
    val analysisSelectedAthleteId: StateFlow<String>
    val analysisAthleteIds: List<String>

    fun analysisAthleteToday(plan: TrainingPlanDto): LocalDate?

    suspend fun analysisAthlete(): AthleteDto

    suspend fun analysisActivities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String> = emptySet(),
        athleteId: String = analysisSelectedAthleteId.value,
    ): List<RunActivity>

    suspend fun analysisActivitiesBefore(
        from: LocalDate,
        today: LocalDate,
    ): List<RunActivity>

    suspend fun analysisWellness(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessRecord>

    suspend fun analysisEventsWithLookback(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<CalendarEvent>
}

internal class AnalysisWindowActivities(
    val from: LocalDate,
    val listed: List<RunActivity>,
    val activities: List<RunActivity>,
) {
    val runs: List<RunActivity> get() = activities.filter { it.type in RUN_TYPES }
}

internal suspend fun AnalysisSession.analysisWindowActivities(
    athleteId: String,
    today: LocalDate,
    hardEffortIds: Set<String>,
): AnalysisWindowActivities {
    val from = mondayOnOrBefore(today).minus(LOOKBACK_WEEKS, DateTimeUnit.WEEK)
    val listed = analysisActivities(from, today, athleteId = athleteId)
    val detailIds = listed.filter { it.race || it.id in hardEffortIds }.map { it.id }.toSet()
    val activities = if (detailIds.isEmpty()) listed else analysisActivities(from, today, detailIds, athleteId)
    return AnalysisWindowActivities(from, listed, activities)
}

internal suspend fun AnalysisSession.analysisBasisActivities(
    athleteId: String,
    today: LocalDate,
): List<RunActivity> {
    val weeks = maxOf(LOOKBACK_WEEKS.toLong(), Analytics.ESTABLISHED_LOOKBACK_WEEKS)
    return analysisActivities(mondayOnOrBefore(today).minus(weeks, DateTimeUnit.WEEK), today, athleteId = athleteId)
}

internal suspend fun AnalysisSession.analysisCurrentThresholdAnchor(athleteId: String): AnchorCandidate? =
    analysisCurrentThresholdAnchor(athleteId, null)

internal suspend fun AnalysisSession.analysisCurrentThresholdAnchor(
    athleteId: String,
    planFolderId: Long?,
): AnchorCandidate? {
    val plan = verificationTrainingPlan(athleteId)
    val folderId = planFolderId ?: plan.trainingPlanId
    val resources = preferenceReadResources(athleteId, analysisOwnerId)
    val settings = verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }.settings(athleteId)
    if (folderId != null) {
        val folder = ownerFolders().singleOrNull { it.id == folderId }
        val shared =
            folder?.let {
                (PlanDetailsBlock.read(it.description, analysisOwnerId, athleteId, folderId) as? PlanDetailsRead.Found)
                    ?.record
                    ?.fitnessAnchor
                    ?.toCandidateOrNull()
            }
        if (shared != null) return shared
        if (planFolderId != null) return null
    }
    val today = verificationToday(plan)
    val window = analysisWindowActivities(athleteId, today, settings.hardEffortActivityIds)
    return currentAnchor(window.runs, settings, today)
}
