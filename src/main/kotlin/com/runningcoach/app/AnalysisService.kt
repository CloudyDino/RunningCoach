package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.CompletedWorkout
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** Days of calendar events read before today, so recently completed plan workouts are matched to their activities. */
private const val ANALYSIS_EVENTS_BACK_DAYS = 28L

/** Days of calendar events read after today. */
private const val ANALYSIS_EVENTS_AHEAD_DAYS = 366L

/**
 * What an Accept on the analysed folder needs: the read-back inputs (`VerificationScope.AfterAccept`), and the analysed
 * workouts, start date, settings and record, so an Accept after any of them changed is refused.
 */
data class AcceptContext(
    val folderId: Long,
    val method: TrainingMethod,
    val raceDate: LocalDate?,
    val expectedWorkoutCount: Int,
    val preEditLongRunFlagged: Int,
    val preEditStartDate: LocalDate?,
    val analysedWorkouts: List<PlanWorkout>,
    val analysedSettings: AthleteSettings = AthleteSettings(),
    val analysedRecord: PlanRecord? = null,
)

/** The settings an Accept must find unchanged: all but the rejected fingerprints, which only hide other suggestions. */
fun AthleteSettings.forAccept(): AthleteSettings = copy(rejectedFingerprints = emptySet())

/**
 * One analysis of [folderId] (null when none) among the owner's [folders]. [accept] is null with no folder or an unknown
 * method; without [fullyLabelled] (`WorkoutClassifier.isFullyLabelled`) every suggestion is advisory.
 */
data class AnalysisContext(
    val folders: List<FolderSnapshot>,
    val folderId: Long?,
    val methodKnown: Boolean,
    val suggestions: List<Suggestion>,
    val accept: AcceptContext?,
    val fullyLabelled: Boolean,
    val activeInjury: InjuryReport?,
)

/** Assembles the rules engine's input for the selected athlete from intervals.icu, with GET requests only (AC 95). */
class AnalysisService(
    private val session: AthleteSession,
) {
    /**
     * Analyses the owner's folder [folderId], by default the athlete's applied plan. The method is the folder's record,
     * else [methodOverride] (then stored); with neither, suggestions use Daniels but are not writable (AC 63).
     */
    suspend fun analyse(
        folderId: Long?,
        methodOverride: MethodId?,
    ): AnalysisContext {
        val athleteId = session.selectedAthleteId.value
        val planDto = session.trainingPlan(athleteId)
        val today = session.today(planDto)
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == (folderId ?: planDto.trainingPlanId) }
        val prefs = withContext(session.services.ioDispatcher) { session.services.prefs.load() }
        val settings = prefs.athletes[athleteId] ?: AthleteSettings()
        val record = folder?.let { f -> prefs.plans[f.id.toString()] ?: methodOverride?.let { storeMethod(f.id, athleteId, it) } }
        val methodId = record?.let { r -> MethodId.entries.firstOrNull { it.name == r.method } }
        val method = methodId?.let(::methodFor) ?: DanielsMethod()

        // From the Monday of the oldest lookback week, so that week is complete.
        val from = mondayOnOrBefore(today).minusWeeks(LOOKBACK_WEEKS.toLong())
        val listed = session.activities(from, today)
        val detailIds = listed.filter { it.race || it.id in settings.hardEffortActivityIds }.map { it.id }.toSet()
        val activities = if (detailIds.isEmpty()) listed else session.activities(from, today, detailIds)
        val runs = activities.filter { it.type in RUN_TYPES }
        val wellness = session.wellness(today.minusWeeks(LOOKBACK_WEEKS.toLong()), today)
        val eventsFrom = today.minusDays(ANALYSIS_EVENTS_BACK_DAYS)
        val eventsTo = today.plusDays(ANALYSIS_EVENTS_AHEAD_DAYS)
        // Read further back so a span that started before the window still covers it; old single-day events are dropped.
        val read = session.events(eventsFrom.minusDays(EventSpans.READ_LOOKBACK_DAYS), eventsTo)
        val events = EventSpans.overlapping(read, eventsFrom, eventsTo)
        val athlete = session.athlete()

        val candidates =
            AnchorSelector.candidates(runs, settings.hardEffortActivityIds, settings.manualRaceResults.map(DtoMapping::manualRace), today)
        // Current fitness, only for advice about the athlete (the threshold pace setting); the plan is read by its labels.
        val currentVdot = AnchorSelector.defaultAnchor(candidates)?.let(AnchorSelector::anchorVdot)
        val workouts = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        val fullyLabelled = WorkoutClassifier.isFullyLabelled(workouts)
        val storedRaceDate = record?.raceDate?.let(LocalDate::parse)
        // The stored start marks a partial lead-in week, which rule 2 and the Accept's long-run check skip (SPEC AC 134).
        val requestedStartDate = record?.requestedStartDate?.let(LocalDate::parse)
        val plan = folder?.let { WorkoutClassifier.classify(it, workouts, method, storedRaceDate, requestedStartDate = requestedStartDate) }
        val raceDate = storedRaceDate ?: plan?.workouts?.filter { it.kind == WorkoutKind.RACE }?.minOfOrNull { it.date }
        // An empty folder has no runs to share a week's volume between; one keeps the per-run division defined.
        val runsPerWeek = record?.runsPerWeek ?: plan?.let { p -> (0 until p.weekCount).maxOfOrNull { p.week(it).size } } ?: 1
        val unit = method.volumeUnit
        val storedCeiling =
            when (unit) {
                VolumeUnit.DISTANCE_M -> settings.volumeCeilingMeters
                VolumeUnit.TIME_SEC -> settings.volumeCeilingSeconds
            }
        // The applied plan is held to the ceiling it was built under; a plan with none stored, to its own highest week.
        val applied = folder != null && folder.id == planDto.trainingPlanId
        val ceiling =
            Analytics.effectiveCeiling(
                override = storedCeiling,
                recordPeak = record?.peakCeiling?.takeIf { applied },
                externalMaxWeek = plan?.takeIf { applied }?.let { p -> (0 until p.weekCount).maxOfOrNull(p::weekVolume) },
            )
        val workoutIdByEvent = events.mapNotNull { e -> e.planWorkoutId?.let { e.id to it } }.toMap()
        val completed =
            activities.mapNotNull { a ->
                a.pairedEventId?.let(workoutIdByEvent::get)?.let { CompletedWorkout(it, a.startDateLocal.toLocalDate()) }
            }

        val injuryReports = settings.injuryReports.map(DtoMapping::injuryReport)
        // Spans of the whole read, so those before the analysis window still cover the weeks current volume counts.
        val readSpans = EventSpans.spans(read)
        val recentInjury = Analytics.recentInjury(injuryReports, readSpans, today)
        val suggestions =
            RulesEngine.analyse(
                AnalysisInput(
                    today = today,
                    plan = plan,
                    methodKnown = methodId != null,
                    runsPerWeek = runsPerWeek.coerceAtLeast(1),
                    volumeCeiling = ceiling,
                    activities = activities,
                    activitiesFrom = from,
                    wellness = wellness,
                    injuryReports = injuryReports,
                    anchorVdot = currentVdot,
                    thresholdPaceSetting = DtoMapping.thresholdPaceSecPerMi(athlete),
                    raceDate = raceDate,
                    completedWorkouts = completed,
                    rejectedFingerprints = settings.rejectedFingerprints,
                    fullyLabelled = fullyLabelled,
                    calendarSpans = EventSpans.spans(events),
                    establishedVolume = Analytics.establishedVolume(runs, today, unit).takeUnless { recentInjury },
                    recentLongestRun = Analytics.recentLongestRun(runs, today, unit),
                    perSessionStep = ProgressionRule.perSessionStep(unit, plan?.paces?.get(Zone.E)?.fastSecPerMi),
                    currentVolume = Analytics.currentVolume(runs, today, unit, readSpans, injuryReports),
                ),
            )
        val accept =
            if (folder == null || plan == null || methodId == null) {
                null
            } else {
                AcceptContext(
                    folderId = folder.id,
                    method = method,
                    raceDate = raceDate,
                    expectedWorkoutCount = plan.workouts.size,
                    preEditLongRunFlagged = WorkoutClassifier.longRunShareViolations(plan).size,
                    preEditStartDate = folder.startDate,
                    analysedWorkouts = workouts,
                    analysedSettings = settings.forAccept(),
                    analysedRecord = record,
                )
            }
        val activeInjury = injuryReports.filter { it.active }.maxByOrNull { it.startDate }
        return AnalysisContext(
            folders = folders,
            folderId = folder?.id,
            methodKnown = methodId != null,
            suggestions = suggestions,
            accept = accept,
            fullyLabelled = fullyLabelled,
            activeInjury = activeInjury,
        )
    }

    /** Stores [method] as folder [folderId]'s record, so later analyses and verifications use it; the folder stays external. */
    private suspend fun storeMethod(
        folderId: Long,
        athleteId: String,
        method: MethodId,
    ): PlanRecord {
        val record =
            PlanRecord(
                folderId = folderId,
                ownerId = session.ownerId,
                athleteId = athleteId,
                method = method.name,
                origin = PlanOrigin.EXTERNAL,
            )
        withContext(session.services.ioDispatcher) {
            session.services.prefs.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
        }
        return record
    }
}
