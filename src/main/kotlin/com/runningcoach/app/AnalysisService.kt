package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.CompletedWorkout
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.methodFor
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** Days of calendar events read before today, so recently completed plan workouts are matched to their activities. */
private const val ANALYSIS_EVENTS_BACK_DAYS = 28L

/** Days of calendar events read after today. */
private const val ANALYSIS_EVENTS_AHEAD_DAYS = 366L

/**
 * What an Accept on the analysed folder needs: the inputs to verify the folder afterwards
 * (`VerificationScope.AfterAccept`), and the folder's [analysedWorkouts] and [preEditStartDate], the athlete's
 * [analysedSettings] and the folder's [analysedRecord] as analysed, so an Accept after any of them changed is refused
 * instead of writing an edit built on the old inputs.
 */
data class AcceptContext(
    val folderId: Long,
    val method: TrainingMethod,
    val anchorVdot: Double?,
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
 * One analysis: the owner's [folders], the analysed [folderId] (null when none), whether the folder's method is known,
 * and the ordered [suggestions]. [accept] is null when nothing can be accepted: no folder, or its method is unknown.
 * [paceZonesKnown] is true when the plan's own anchor, [planAnchorVdot], is known: stored for the folder (at creation
 * or chosen by the user from [anchorChoices] or by hand), or the anchor candidate whose bands the plan's paces carry
 * exactly (`WorkoutClassifier.pacesMatchBands`); the plan is then analysed against it. Otherwise quality sessions may
 * read as easy runs, quality checks may be incomplete, and no workout edit is writable. [activeInjury] is the latest unresolved injury report.
 */
data class AnalysisContext(
    val folders: List<FolderSnapshot>,
    val folderId: Long?,
    val methodKnown: Boolean,
    val suggestions: List<Suggestion>,
    val accept: AcceptContext?,
    val paceZonesKnown: Boolean,
    val activeInjury: InjuryReport?,
    val planAnchorVdot: Double?,
    val anchorChoices: List<Double>,
)

/** Assembles the rules engine's input for the selected athlete from intervals.icu, with GET requests only (AC 95). */
class AnalysisService(
    private val session: AthleteSession,
) {
    /**
     * Analyses the owner's folder [folderId], by default the selected athlete's applied plan when the owner has it.
     * The method is the folder's [PlanRecord] method, else [methodOverride], which is then stored as the folder's
     * record; with neither, suggestions use Daniels but are not writable (AC 63). Throws on a failed request or an
     * unreadable preferences file.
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

        // From the Monday of the oldest lookback week, so the default ceiling's oldest week is complete.
        val from = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(LOOKBACK_WEEKS.toLong())
        val listed = session.activities(from, today)
        val detailIds = listed.filter { it.race || it.id in settings.hardEffortActivityIds }.map { it.id }.toSet()
        val activities = if (detailIds.isEmpty()) listed else session.activities(from, today, detailIds)
        val runs = activities.filter { it.type in RUN_TYPES }
        val wellness = session.wellness(today.minusWeeks(LOOKBACK_WEEKS.toLong()), today)
        val events = session.events(today.minusDays(ANALYSIS_EVENTS_BACK_DAYS), today.plusDays(ANALYSIS_EVENTS_AHEAD_DAYS))
        val athlete = session.athlete()

        val candidates =
            AnchorSelector.candidates(runs, settings.hardEffortActivityIds, settings.manualRaceResults.map(DtoMapping::manualRace), today)
        val defaultAnchor = AnchorSelector.defaultAnchor(candidates)
        // Current fitness, for advice about the athlete rather than the plan (the threshold pace setting).
        val currentVdot = defaultAnchor?.let(AnchorSelector::anchorVdot)
        val anchorChoices =
            (listOfNotNull(defaultAnchor) + candidates.sortedByDescending { it.date })
                .distinct()
                .map(AnchorSelector::anchorVdot)
        val workouts = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        // The plan is judged against the anchor its paces were written from: the one stored for the folder (at
        // creation, or chosen by the user), else the default anchor or the newest candidate whose bands every paced
        // step carries exactly. Without one, no zone can be trusted and every edit is advisory.
        val anchors = session.services.planAnchors
        val storedAnchor = folder?.let { f -> withContext(session.services.ioDispatcher) { anchors.anchorOf(f.id) } }
        val planAnchorVdot =
            storedAnchor?.takeIf { bandsOrNull(method, it) != null }
                ?: anchorChoices.firstOrNull { vdot ->
                    val candidateBands = bandsOrNull(method, vdot)
                    candidateBands != null && workouts.all { WorkoutClassifier.pacesMatchBands(it, candidateBands) }
                }
        val paceZonesKnown = planAnchorVdot != null
        val anchorVdot = planAnchorVdot ?: currentVdot
        val bands = bandsOrNull(method, anchorVdot)
        val storedRaceDate = record?.raceDate?.let(LocalDate::parse)
        val plan = folder?.let { WorkoutClassifier.classify(it, workouts, method, bands, storedRaceDate) }
        val raceDate = storedRaceDate ?: plan?.workouts?.filter { it.kind == WorkoutKind.RACE }?.minOfOrNull { it.date }
        // An empty folder has no runs to share a week's volume between; one keeps the per-run division defined.
        val runsPerWeek = record?.runsPerWeek ?: plan?.let { p -> (0 until p.weekCount).maxOfOrNull { p.week(it).size } } ?: 1
        val storedCeiling =
            when (method.volumeUnit) {
                VolumeUnit.DISTANCE_M -> settings.volumeCeilingMeters
                VolumeUnit.TIME_SEC -> settings.volumeCeilingSeconds
            }
        // Without a completed week of runs there is no ceiling to hold the plan to, rather than a ceiling of zero.
        val ceiling = storedCeiling ?: Analytics.defaultVolumeCeiling(runs, today, method.volumeUnit).takeIf { it > 0.0 }
        val workoutIdByEvent = events.mapNotNull { e -> e.planWorkoutId?.let { e.id to it } }.toMap()
        val completed =
            activities.mapNotNull { a ->
                a.pairedEventId?.let(workoutIdByEvent::get)?.let { CompletedWorkout(it, a.startDateLocal.toLocalDate()) }
            }

        val injuryReports = settings.injuryReports.map(DtoMapping::injuryReport)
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
                    paceZonesKnown = paceZonesKnown,
                ),
            )
        val accept =
            if (folder == null || plan == null || methodId == null) {
                null
            } else {
                AcceptContext(
                    folderId = folder.id,
                    method = method,
                    anchorVdot = anchorVdot,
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
            paceZonesKnown = paceZonesKnown,
            activeInjury = activeInjury,
            planAnchorVdot = planAnchorVdot,
            anchorChoices = anchorChoices,
        )
    }

    /** Stores [method] as folder [folderId]'s record, so later analyses and verifications use it. */
    private suspend fun storeMethod(
        folderId: Long,
        athleteId: String,
        method: MethodId,
    ): PlanRecord {
        val record = PlanRecord(folderId = folderId, ownerId = session.ownerId, athleteId = athleteId, method = method.name)
        withContext(session.services.ioDispatcher) {
            session.services.prefs.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
        }
        return record
    }
}
