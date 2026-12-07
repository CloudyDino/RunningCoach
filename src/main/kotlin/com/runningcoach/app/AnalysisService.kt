package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSchedule
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.CompletedWorkout
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RealignInput
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * Days of calendar events read before today, so recently completed plan workouts are matched to their activities; a
 * move's external-plan basis reads from as far back, so it sees the spans the analysis's basis sees.
 */
internal const val ANALYSIS_EVENTS_BACK_DAYS = 28L

/** The display units setting that shows distances in kilometres. */
private const val KILOMETRES = "KILOMETRES"

/** Days of calendar events read after today. */
internal const val ANALYSIS_EVENTS_AHEAD_DAYS = 366L

/**
 * What an Accept on the analysed folder needs: the read-back inputs (`VerificationScope.AfterAccept`), and the analysed
 * workouts, start date, settings and record, so an Accept after any of them changed is refused. [athleteBasis] is the
 * athlete's basis the analysis read, which a revised plan's record stores (SPEC AC 72), and [runsPerWeek] the weekly
 * runs rule 1 judged the plan by, which its levels are rebuilt with (AC 219).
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
    val athleteBasis: ProgressionBasis? = null,
    val runsPerWeek: Int = 1,
)

/** The settings an Accept must find unchanged: all but the rejected fingerprints, which only hide other suggestions. */
fun AthleteSettings.forAccept(): AthleteSettings = copy(rejectedFingerprints = emptySet())

/**
 * One analysis of [folderId] (null when none) among the owner's [folders]. [accept] is null with no folder or an unknown
 * method; without [fullyLabelled] (`WorkoutClassifier.isFullyLabelled`) every suggestion is advisory. [record] is the
 * folder's stored record, whose goal the plan view shows and edits; null for a folder the app has none for, which
 * therefore has nowhere to keep a goal. [today] is the athlete's today the analysis ran on. [realignableInput] is what
 * the analysis read, from which the Realign card realigns the plan (SPEC AC 133, 139), set only when the plan can be
 * realigned ([Realigner.realignable]). [appliedFolderId] is the athlete's applied plan as the analysis read it, null for none.
 * [calendar] is what it read of the athlete's calendar workouts that are not part of a plan, null with none from today;
 * their suggestions are among [suggestions] ([Suggestion.calendarWorkout]).
 */
data class AnalysisContext(
    val folders: List<FolderSnapshot>,
    val folderId: Long?,
    val methodKnown: Boolean,
    val suggestions: List<Suggestion>,
    val accept: AcceptContext?,
    val fullyLabelled: Boolean,
    val activeInjury: InjuryReport?,
    val record: PlanRecord? = null,
    val today: LocalDate,
    val realignableInput: AnalysisInput? = null,
    val appliedFolderId: Long? = null,
    val calendar: CalendarCheck? = null,
)

/**
 * What an analysis read of the athlete's calendar workouts that are not part of a plan (DOMAIN "Calendar workouts"):
 * [upcoming] of them from today, of which [unreadable] could not be read and were skipped, whether a plan is applied
 * beside them ([withPlan]), and the settings their suggestions rest on ([analysedSettings], [forAccept]), which an
 * Accept must find unchanged.
 */
data class CalendarCheck(
    val upcoming: Int,
    val unreadable: List<CalendarEvent>,
    val withPlan: Boolean,
    val analysedSettings: AthleteSettings,
)

/**
 * The activities of the [LOOKBACK_WEEKS] window ending [today], from the Monday of its oldest week so that week is
 * complete: [listed] as listed, and [activities] with the recorded intervals of every race and marked hard effort, whose
 * recoveries an anchor leaves out.
 */
internal class WindowActivities(
    val from: LocalDate,
    val listed: List<RunActivity>,
    val activities: List<RunActivity>,
) {
    val runs: List<RunActivity> get() = activities.filter { it.type in RUN_TYPES }
}

/** [athleteId]'s [WindowActivities] ending [today], with the intervals of races and of [hardEffortIds]. */
internal suspend fun AthleteSession.windowActivities(
    athleteId: String,
    today: LocalDate,
    hardEffortIds: Set<String>,
): WindowActivities {
    val from = mondayOnOrBefore(today).minusWeeks(LOOKBACK_WEEKS.toLong())
    val listed = activities(from, today, athleteId = athleteId)
    val detailIds = listed.filter { it.race || it.id in hardEffortIds }.map { it.id }.toSet()
    val activities = if (detailIds.isEmpty()) listed else activities(from, today, detailIds, athleteId)
    return WindowActivities(from, listed, activities)
}

/**
 * The default fitness anchor as of [today] among [runs] and [settings]' marked hard efforts and hand-entered results:
 * the one selection the analysis and the threshold write both make.
 */
internal fun currentAnchor(
    runs: List<RunActivity>,
    settings: AthleteSettings,
    today: LocalDate,
): AnchorCandidate? = AnchorSelector.defaultAnchor(anchorCandidates(runs, settings, today), today)

/** The fitness anchors as of [today] among [runs] and [settings]' marked hard efforts and hand-entered results. */
internal fun anchorCandidates(
    runs: List<RunActivity>,
    settings: AthleteSettings,
    today: LocalDate,
): List<AnchorCandidate> =
    AnchorSelector.candidates(runs, settings.hardEffortActivityIds, settings.manualRaceResults.map(DtoMapping::manualRace), today)

/** The athlete's own volume ceiling in [unit], metres or seconds; null for the default. */
internal fun AthleteSettings.ceiling(unit: VolumeUnit): Double? =
    when (unit) {
        VolumeUnit.DISTANCE_M -> volumeCeilingMeters
        VolumeUnit.TIME_SEC -> volumeCeilingSeconds
    }

/** These settings with the volume ceiling in [unit] set to [value]; null removes it, so the default applies. */
internal fun AthleteSettings.withCeiling(
    unit: VolumeUnit,
    value: Double?,
): AthleteSettings =
    when (unit) {
        VolumeUnit.DISTANCE_M -> copy(volumeCeilingMeters = value)
        VolumeUnit.TIME_SEC -> copy(volumeCeilingSeconds = value)
    }

/** The method this record names, null for a name the app does not know. */
val PlanRecord.methodId: MethodId? get() = MethodId.entries.firstOrNull { it.name == method }

/**
 * What this record says its plan was built from, for realigning it (SPEC AC 133); null for a plan that is not realigned:
 * one not built here, a Post-race plan, a Race plan without its race, or one recorded before its run days were, which
 * therefore offers no Realign action anywhere.
 */
val PlanRecord.realignInput: RealignInput?
    get() {
        if (external || planType == PlanType.POST_RACE.name) return null
        val days = runDays ?: return null
        val longRun = longRunDay ?: return null
        val race = raceDistanceMeters.takeIf { goalRaceDate != null }
        if (planType == PlanType.RACE.name && race == null) return null
        return RealignInput(
            race,
            days.map(DayOfWeek::valueOf).toSet(),
            DayOfWeek.valueOf(longRun),
            peakCeiling,
            downWeekEvery,
            buildPeakWeek,
        )
    }

/**
 * What the Realign card realigns the plan [generated] records from, for [athleteId] under [ownerId] (SPEC AC 133, 226,
 * 227): its [realignInput], when [Realigner.realignable] says the plan, [applied] or not, is realigned for them; else null.
 * The analysis, and so the automatic card and an Away card's Realign action, and the Plan screen's action all ask it.
 */
internal fun realignInput(
    generated: PlanRecord?,
    applied: Boolean,
    athleteId: String,
    ownerId: String,
): RealignInput? =
    generated?.realignInput?.takeIf {
        Realigner.realignable(DtoMapping.planIntent(generated).planType, revisable(generated, applied, athleteId, ownerId))
    }

/** Whether this record names [athleteId] and [ownerId], those its plan was built here for (SPEC AC 61). */
fun PlanRecord.builtFor(
    athleteId: String,
    ownerId: String,
): Boolean = this.athleteId == athleteId && this.ownerId == ownerId

/**
 * Whether the plan [generated] records, built here, may be revised or realigned for [athleteId] under [ownerId]: only
 * the athlete's [applied] plan, built for them (SPEC AC 61).
 */
internal fun revisable(
    generated: PlanRecord?,
    applied: Boolean,
    athleteId: String,
    ownerId: String,
): Revisable =
    when {
        generated == null -> Revisable.NOT_BUILT_HERE
        !applied -> Revisable.NOT_APPLIED
        !generated.builtFor(athleteId, ownerId) -> Revisable.OTHER_ATHLETE
        else -> Revisable.YES
    }

/** The method a plan with this record is read under: the one it names, else Daniels, also with no record. */
val PlanRecord?.trainingMethod: TrainingMethod get() = this?.methodId?.let(::methodFor) ?: DanielsMethod()

/**
 * The unit a plan with this record is written in (QA-6): the one it names, else miles, the unit of every plan written
 * before units were stored, of an external plan and with no record.
 */
val PlanRecord?.planUnit: DistanceUnit get() =
    this?.distanceUnit?.let { u -> DistanceUnit.entries.firstOrNull { it.name == u } }
        ?: DistanceUnit.MI

/**
 * Whether a plan with this record measures its volume with walks counted ([com.runningcoach.domain.AnalysedPlan.walksCounted],
 * COR-1): unless the record says its plan was sized in running distance, as every plan generated since QA-24 is. A plan
 * written before, an external plan and one with no record count them, as they were sized or are read.
 */
val PlanRecord?.walksCountedIn: Boolean get() = this?.walksCounted != false

/**
 * The weekly runs [plan]'s rules judge it at: [record]'s, else its busiest week's count. An empty folder has no runs to
 * share a week's volume between; one keeps the per-run division defined.
 */
internal fun runsPerWeek(
    record: PlanRecord?,
    plan: AnalysedPlan?,
): Int = (record?.runsPerWeek ?: plan?.let { p -> (0 until p.weekCount).maxOfOrNull { p.week(it).size } } ?: 1).coerceAtLeast(1)

/**
 * The ceiling rule 1 holds [plan] to, in [unit]. As the analysis reads it (SPEC AC 147): [settings]' override, else for
 * the [applied] plan the peak its [record] stores, else that plan's highest week; a plan that is not applied sets none.
 * A plan's own checks ([asBuilt]: the plan builder's, and a move's rule table, move SPEC AC 56) hold a generated plan to
 * the ceiling it was built under, its record's stored peak, applied or not and whatever the override; an external plan,
 * or a generated one whose record predates stored peaks, is held to the analysis's (move SPEC AC 64).
 */
internal fun planCeiling(
    settings: AthleteSettings,
    unit: VolumeUnit,
    plan: AnalysedPlan?,
    applied: Boolean,
    record: PlanRecord?,
    asBuilt: Boolean = false,
): Double? =
    record?.takeIf { asBuilt && !it.external }?.peakCeiling
        ?: Analytics.effectiveCeiling(settings.ceiling(unit), plan?.takeIf { applied }, record?.peakCeiling)

/**
 * The athlete's progression basis in [unit] as of [today], as the analysis builds it (AC 40, 43, 56, 150): from the runs
 * among [activities], which reach back the [Analytics.ESTABLISHED_LOOKBACK_WEEKS] weeks before it ([basisActivities]),
 * [settings]' in-app injury reports and away periods, and the SICK, INJURED and HOLIDAY spans of [events].
 */
internal fun historyBasis(
    activities: List<RunActivity>,
    today: LocalDate,
    unit: VolumeUnit,
    settings: AthleteSettings,
    events: List<CalendarEvent>,
): ProgressionBasis =
    Analytics.volumeBasis(
        activities.filter { it.type in RUN_TYPES },
        today,
        unit,
        settings.injuryReports.map(DtoMapping::injuryReport),
        EventSpans.spans(events) + DtoMapping.awaySpans(settings.awayPeriods),
    )

/**
 * [athleteId]'s activities [historyBasis] reads as of [today]: those the analysis reads, its [LOOKBACK_WEEKS] window and
 * the [Analytics.ESTABLISHED_LOOKBACK_WEEKS] weeks before [today]'s week that `activitiesBefore` adds, in one read.
 */
internal suspend fun AthleteSession.basisActivities(
    athleteId: String,
    today: LocalDate,
): List<RunActivity> {
    val weeks = maxOf(LOOKBACK_WEEKS.toLong(), Analytics.ESTABLISHED_LOOKBACK_WEEKS)
    return activities(mondayOnOrBefore(today).minusWeeks(weeks), today, athleteId = athleteId)
}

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
    ): AnalysisContext = analysed(folderId, methodOverride, emptyList()).first

    /**
     * The selected athlete's calendar-workout suggestions (DOMAIN "Calendar workouts"), beside their applied plan, from an
     * analysis of it read now with GET requests only: first for the calendar as read, then for each of [edits] of its
     * events, as a move or deletion of a calendar workout would leave it. No rejection is applied, so the lists differ only
     * by the edits.
     */
    internal suspend fun calendarSuggestions(edits: List<(List<CalendarEvent>) -> List<CalendarEvent>>): List<List<Suggestion>> =
        analysed(null, null, edits).second

    /** [analyse] of [folderId], and the calendar-workout suggestions [calendarSuggestions] makes of [edits]. */
    private suspend fun analysed(
        folderId: Long?,
        methodOverride: MethodId?,
        edits: List<(List<CalendarEvent>) -> List<CalendarEvent>>,
    ): Pair<AnalysisContext, List<List<Suggestion>>> {
        val athleteId = session.selectedAthleteId.value
        val planDto = session.trainingPlan(athleteId)
        val today = session.today(planDto)
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == (folderId ?: planDto.trainingPlanId) }
        val prefs = session.services.prefsIo("read") { it.load() }
        val settings = prefs.settings(athleteId)
        val record = folder?.let { f -> prefs.plans[f.id.toString()] ?: methodOverride?.let { storeMethod(f.id, athleteId, it) } }
        val methodId = record?.methodId
        val method = record.trainingMethod

        val window = session.windowActivities(athleteId, today, settings.hardEffortActivityIds)
        val from = window.from
        val listed = window.listed
        val activities = window.activities
        val runs = window.runs
        val wellness = session.wellness(today.minusWeeks(LOOKBACK_WEEKS.toLong()), today)
        val eventsFrom = today.minusDays(ANALYSIS_EVENTS_BACK_DAYS)
        val eventsTo = today.plusDays(ANALYSIS_EVENTS_AHEAD_DAYS)
        val read = session.eventsWithLookback(eventsFrom, eventsTo)
        val events = EventSpans.overlapping(read, eventsFrom, eventsTo)
        val awaySpans = DtoMapping.awaySpans(settings.awayPeriods)
        // Rule 0 counts SICK and INJURED days back to the activity window's start, so its spans reach that far.
        val calendarSpans = EventSpans.spans(EventSpans.overlapping(read, from, eventsTo)) + awaySpans
        val athlete = session.athlete()

        // Current fitness, only for advice about the athlete (the threshold pace setting); the plan is read by its labels.
        val effort = currentAnchor(runs, settings, today)
        val currentVdot = effort?.let(AnchorSelector::anchorVdot)
        val workouts = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        val fullyLabelled = WorkoutClassifier.isFullyLabelled(workouts)
        val storedRaceDate = record?.goalRaceDate?.let(LocalDate::parse)
        val plan = folder?.let { classify(it, workouts, record, method) }
        // A plan built from paces estimated from the easy runs is realigned from the same estimate while there is still
        // no race or effort (batch A COR-1); the threshold card keeps to a real effort (it reads [currentVdot]).
        val anchor =
            effort ?: record?.takeIf { it.pacesEstimated }?.let {
                val floor = DtoMapping.runSportSettings(athlete)?.let(DtoMapping::thresholdHrFloor)
                AnchorSelector.easyRunEstimate(runs, settings.hardEffortActivityIds, today, floor)
            }
        val raceDate = storedRaceDate ?: plan?.workouts?.filter { it.kind == WorkoutKind.RACE }?.minOfOrNull { it.date }
        val runsPerWeek = runsPerWeek(record, plan)
        val unit = method.volumeUnit
        val applied = folder != null && folder.id == planDto.trainingPlanId
        val ceiling = planCeiling(settings, unit, plan, applied, record)
        // A run pairs with its event's workout: by the event's plan link, or for an event a move left without one, by the
        // plan record's map of this athlete's moved events (move SPEC AC 133).
        val moved = MovedEvents.of(record, folder?.id, session.ownerId, athleteId, events)
        val workoutIdByEvent = moved + events.mapNotNull { e -> e.planWorkoutId?.let { e.id to it } }
        val completed =
            activities.mapNotNull { a ->
                a.pairedEventId?.let(workoutIdByEvent::get)?.let { CompletedWorkout(it, a.startDateLocal.toLocalDate()) }
            }

        val injuryReports = settings.injuryReports.map(DtoMapping::injuryReport)
        // Spans of the whole read, so those before the analysis window still cover the weeks current volume counts.
        // Established volume looks back further than the lookback.
        val athleteBasis = historyBasis(listed + session.activitiesBefore(from, today), today, unit, settings, read)
        // A generated plan is judged by the basis it was built from and the intent it was built with, not by history read since.
        val generated = record?.takeUnless { it.external }
        val planBasis = generated?.basis?.let(DtoMapping::progressionBasis)
        val planIntent = generated?.let(DtoMapping::planIntent) ?: PlanIntent.NONE
        // A revision replaces the athlete's applied plan, so only that plan, built here for them, is revised (SPEC AC 61).
        val revisable = revisable(generated, applied, athleteId, session.ownerId)
        val input =
            AnalysisInput(
                today = today,
                plan = plan,
                methodKnown = methodId != null,
                runsPerWeek = runsPerWeek,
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
                calendarSpans = calendarSpans,
                athleteBasis = athleteBasis,
                planBasis = planBasis,
                goalTimeSec = record?.goalTimeSec,
                goalBeforeLayoff = record?.goalBeforeLayoff?.let(DtoMapping::goalBeforeLayoff),
                anchor = anchor,
                anchorName = anchor?.activityId?.let { id -> runs.firstOrNull { it.id == id }?.name },
                thresholdSettingsId = DtoMapping.runSportSettings(athlete)?.id,
                planIntent = planIntent,
                revisable = revisable,
                // Only the applied plan built here for this athlete is realigned, as only it is revised.
                realignInput = realignInput(generated, applied, athleteId, session.ownerId),
                acceptedDeviations = record?.let(DtoMapping::acceptedDeviations).orEmpty(),
            )
        // Loose calendar workouts are judged beside the applied plan, or with none; another folder picked is judged alone.
        val judgesCalendar = folder == null || applied
        val distanceUnit = record?.planUnit ?: if (prefs.display.units == KILOMETRES) DistanceUnit.KM else DistanceUnit.MI
        val scheduleOf = { evts: List<CalendarEvent> ->
            if (judgesCalendar) {
                CalendarWorkouts.schedule(evts, today, eventsTo, moved.keys, method, currentVdot?.let(method::bands), distanceUnit)
            } else {
                null
            }
        }
        val schedule = scheduleOf(events)
        val withPlan = planDto.trainingPlanId != null
        val calendarCeiling = if (applied) ceiling else settings.ceiling(unit)
        // Beside the applied plan its weeks are held to the plan's own rule 1 limits, never to a history walk.
        val planLimits = if (applied && plan != null) RulesEngine.planWeekLimits(input) else emptyMap()
        val calendarOf = { s: CalendarSchedule?, analysed: AnalysisInput ->
            s?.let { RulesEngine.analyseCalendar(it.analysisInput(analysed, calendarCeiling, planLimits), withPlan) }.orEmpty()
        }
        val calendarSuggestions = calendarOf(schedule, input)
        val unrejected = input.copy(rejectedFingerprints = emptySet())
        val edited =
            if (edits.isEmpty()) {
                emptyList()
            } else {
                listOf(calendarOf(schedule, unrejected)) +
                    edits.map { calendarOf(scheduleOf(it(events)), unrejected) }
            }
        val planSuggestions = RulesEngine.analyse(input)
        val merged = planSuggestions + calendarSuggestions
        val suggestions = if (calendarSuggestions.isEmpty()) planSuggestions else merged.sortedWith(RulesEngine.displayOrder)
        val accept =
            if (folder == null || plan == null || methodId == null) {
                null
            } else {
                AcceptContext(
                    folderId = folder.id,
                    method = method,
                    raceDate = raceDate,
                    expectedWorkoutCount = plan.workouts.size,
                    preEditLongRunFlagged = WorkoutClassifier.longRunShareViolations(plan, planIntent).size,
                    preEditStartDate = folder.startDate,
                    analysedWorkouts = workouts,
                    analysedSettings = settings.forAccept(),
                    analysedRecord = record,
                    athleteBasis = athleteBasis,
                    runsPerWeek = runsPerWeek,
                )
            }
        val activeInjury = injuryReports.filter { it.active }.maxByOrNull { it.startDate }
        val context =
            AnalysisContext(
                folders = folders,
                folderId = folder?.id,
                methodKnown = methodId != null,
                suggestions = suggestions,
                accept = accept,
                fullyLabelled = fullyLabelled,
                activeInjury = activeInjury,
                record = record,
                today = today,
                realignableInput = input.takeIf { it.realignInput != null },
                appliedFolderId = planDto.trainingPlanId,
                calendar = schedule?.let { CalendarCheck(it.upcoming, it.unreadable, withPlan, settings.forAccept()) },
            )
        return context to edited
    }

    /**
     * Whether the selected athlete [athleteId]'s applied plan can be realigned, as an analysis of it finds ([realignInput]):
     * built here for them, of type Race, Base or Maintenance, with its run days recorded (SPEC AC 226, 227). Throws
     * [PreferencesException] when the preferences file cannot be read.
     */
    suspend fun realignable(athleteId: String): Boolean {
        val applied = session.trainingPlan(athleteId).trainingPlanId ?: return false
        val prefs = session.services.prefsIo("read") { it.load() }
        val generated = prefs.plans[applied.toString()]?.takeUnless { it.external }
        return realignInput(generated, applied = true, athleteId, session.ownerId) != null
    }

    /**
     * [athleteId]'s effective ceiling (SPEC AC 147) for their applied plan, folder [folderId] with [workouts], in metres,
     * from [prefs] and the chain rule 1 uses, for the weekly distance chart (SPEC AC 105). The caller passes what it has
     * read already; only the folder's snapshot is read here. Null with no ceiling, or when the applied plan's method
     * counts weeks in time, which a distance chart cannot show.
     */
    suspend fun effectiveCeiling(
        athleteId: String,
        folderId: Long?,
        workouts: List<PlanWorkout>,
        prefs: AppPreferences,
    ): Double? {
        val record = folderId?.let { prefs.plans[it.toString()] }
        val method = record.trainingMethod
        if (method.volumeUnit != VolumeUnit.DISTANCE_M) return null
        val folder = folderId?.let { id -> session.ownerFolders().firstOrNull { it.id == id } }
        val plan = folder?.let { classify(it, workouts, record, method) }
        return planCeiling(prefs.settings(athleteId), method.volumeUnit, plan, applied = true, record)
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
        session.services.prefsIo("use") { it.update { p -> p.copy(plans = p.plans + (folderId.toString() to record)) } }
        return record
    }

    companion object {
        /**
         * [folder]'s [workouts] classified under [method] (by default [record]'s) with [record]'s goal race date and stored
         * start, which marks a partial lead-in week that rule 2 and the Accept's long-run check skip (SPEC AC 134), as an
         * external plan unless [record] is one RunningCoach generated, in [record]'s unit ([planUnit]) and measure
         * ([walksCountedIn]); the Dashboard reads
         * the applied plan the same way. A workout [record] lists as deleted is left out, even while its folder still
         * holds it (availability SPEC AC 111).
         */
        fun classify(
            folder: FolderSnapshot,
            workouts: List<PlanWorkout>,
            record: PlanRecord?,
            method: TrainingMethod = record.trainingMethod,
        ): AnalysedPlan =
            WorkoutClassifier.classify(
                folder,
                workouts.filterNot { it.id in record?.recordedDeletions.orEmpty() },
                method,
                record?.goalRaceDate?.let(LocalDate::parse),
                requestedStartDate = record?.requestedStartDate?.let(LocalDate::parse),
                external = record?.external ?: true,
                distanceUnit = record.planUnit,
                walksCounted = record.walksCountedIn,
            )
    }
}
