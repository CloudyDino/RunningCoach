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

/** What an Accept on the analysed folder needs to verify the folder afterwards (`VerificationScope.AfterAccept`). */
data class AcceptContext(
    val folderId: Long,
    val method: TrainingMethod,
    val anchorVdot: Double?,
    val raceDate: LocalDate?,
    val expectedWorkoutCount: Int,
    val preEditLongRunFlagged: Int,
    val preEditStartDate: LocalDate?,
)

/**
 * One analysis: the owner's [folders], the analysed [folderId] (null when none), whether the folder's method is known,
 * and the ordered [suggestions]. [accept] is null when nothing can be accepted: no folder, or its method is unknown.
 * Without [paceZonesKnown] (no fitness anchor, or no bands for it) every step counts as easy, so no workout edit is
 * writable. [activeInjury] is the latest unresolved injury report read for this analysis.
 */
data class AnalysisContext(
    val folders: List<FolderSnapshot>,
    val folderId: Long?,
    val methodKnown: Boolean,
    val suggestions: List<Suggestion>,
    val accept: AcceptContext?,
    val paceZonesKnown: Boolean = true,
    val activeInjury: InjuryReport? = null,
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
        val anchorVdot = AnchorSelector.defaultAnchor(candidates)?.let(AnchorSelector::anchorVdot)
        val bands = bandsOrNull(method, anchorVdot)
        val storedRaceDate = record?.raceDate?.let(LocalDate::parse)
        val plan = folder?.let { WorkoutClassifier.classify(it, session.folderWorkouts(it.id), method, bands, storedRaceDate) }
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
        val analysed =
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
                    anchorVdot = anchorVdot,
                    thresholdPaceSetting = DtoMapping.thresholdPaceSecPerMi(athlete),
                    raceDate = raceDate,
                    completedWorkouts = completed,
                    rejectedFingerprints = settings.rejectedFingerprints,
                ),
            )
        // Without bands a quality session classifies as easy, so an edit built on that reading must not be written.
        val suggestions =
            if (bands != null) analysed else analysed.map { s -> if (s.targetWorkoutId != null) s.copy(writable = false) else s }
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
                )
            }
        val activeInjury = injuryReports.filter { it.active }.maxByOrNull { it.startDate }
        return AnalysisContext(folders, folder?.id, methodId != null, suggestions, accept, bands != null, activeInjury)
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
