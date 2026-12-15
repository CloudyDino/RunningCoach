package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.loadScoped
import com.runningcoach.data.updateScoped
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.CalendarSchedule
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.CompletedWorkout
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.methodFor
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * Days of calendar events read before today, so recently completed plan workouts are matched to their activities; a
 * move's external-plan basis reads from as far back, so it sees the spans the analysis's basis sees.
 */
internal const val ANALYSIS_EVENTS_BACK_DAYS = 28L

/** Days of calendar events read after today. */
internal const val ANALYSIS_EVENTS_AHEAD_DAYS = 366L

/** The plan links of another folder remain calendar load, never completions of the plan being analysed. */
internal fun workoutIdsByEvent(
    folderId: Long?,
    events: List<CalendarEvent>,
    moved: Map<Long, Long>,
): Map<Long, Long> =
    moved +
        events
            .filter { folderId != null && it.planFolderId == folderId }
            .mapNotNull { event -> event.planWorkoutId?.let { event.id to it } }

/** Assembles the rules engine's input for the selected athlete from intervals.icu, with GET requests only (AC 95). */
class AnalysisService(
    private val session: AnalysisSession,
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
        val athleteId = session.analysisSelectedAthleteId.value
        val planDto = session.verificationTrainingPlan(athleteId)
        val today = session.verificationToday(planDto)
        val folders = session.ownerFolders()
        val targetFolderId = folderId ?: planDto.trainingPlanId
        val folder =
            targetFolderId
                ?.let { id -> folders.filter { it.id == id }.singleOrNull() }
                ?.takeIf { it.athleteId == session.analysisOwnerId }
        val resources =
            preferenceReadResources(athleteId, session.analysisOwnerId, folder?.id) +
                analysisAvailabilityReservation(athleteId, today)
        val prefs = session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        val settings = prefs.settings(athleteId)
        val storedRecord = folder?.let { prefs.plans[it.id.toString()] }
        val foreignRecord =
            storedRecord?.takeIf {
                it.folderId == folder.id && !it.builtFor(athleteId, session.analysisOwnerId)
            }
        val localRecord =
            folder?.let { f ->
                storedRecord?.takeIf { it.folderId == f.id && it.ownerId == session.analysisOwnerId && it.athleteId == athleteId }
                    ?: methodOverride?.takeIf { foreignRecord == null }?.let { storeMethod(f.id, athleteId, it) }
            }
        val record =
            folder?.let { f ->
                PlanDetailsBlock.withSharedDetails(localRecord, f.description, session.analysisOwnerId, athleteId, f.id)
            }
        if (localRecord != null && record != null) {
            persistSharedDetailsBaseline(session.verificationPreferences, localRecord, record)
        }
        val classificationRecord = record ?: foreignRecord
        val methodId = classificationRecord?.methodId ?: methodOverride
        val method = classificationRecord?.trainingMethod ?: methodOverride?.let(::methodFor) ?: record.trainingMethod

        val window = session.analysisWindowActivities(athleteId, today, settings.hardEffortActivityIds)
        val from = window.from
        val listed = window.listed
        val activities = window.activities
        val runs = window.runs
        val wellness = session.analysisWellness(today.minus(LOOKBACK_WEEKS, DateTimeUnit.WEEK), today)
        val eventsFrom = today.minus(ANALYSIS_EVENTS_BACK_DAYS, DateTimeUnit.DAY)
        val eventsTo = today.plus(ANALYSIS_EVENTS_AHEAD_DAYS, DateTimeUnit.DAY)
        val reportHistoryFrom = today.minus(InjuryCalendarReport.MAX_REPORT_AGE_DAYS, DateTimeUnit.DAY)
        val ordinaryRead = session.analysisEventsWithLookback(eventsFrom, eventsTo)
        val reportRead = session.analysisInjuryEvents(reportHistoryFrom, today, athleteId)
        val read = (ordinaryRead + reportRead).distinctBy { it.id }
        val events = CalendarEventRanges.overlapping(read, eventsFrom, eventsTo)
        val awaySpans = DtoMapping.awaySpans(settings.awayPeriods)
        // Rule 0 counts SICK and INJURED days back to the activity window's start, so its spans reach that far.
        val calendarSpans =
            (
                EventSpans.spans(CalendarEventRanges.overlapping(read, from, eventsTo)) +
                    EventSpans.spans(read.filter { InjuryCalendarReport.isReport(it.externalId) })
            ).distinctBy { it.eventId } + awaySpans
        val athlete = session.analysisAthlete()

        // Current fitness, only for advice about the athlete (the threshold pace setting); the plan is read by its labels.
        val localEffort = currentAnchor(runs, settings, today)
        val planAnchorRecord = record?.fitnessAnchor
        val planAnchor = planAnchorRecord?.toCandidateOrNull()
        val planVdot = planAnchorRecord?.vdot
        val currentVdot = localEffort?.let(AnchorSelector::anchorVdot)
        val projectedPlanAnchor = planAnchor?.takeIf { planAnchorRecord?.projected == true }
        val newerEffort =
            planAnchorRecord
                ?.takeIf { projectedPlanAnchor != null }
                ?.let { anchorRecord ->
                    anchorCandidates(runs, settings, today)
                        .filter { it.date > LocalDate.parse(anchorRecord.date) }
                        .let { AnchorSelector.defaultAnchor(it, today) }
                }
        val workouts = folder?.let { session.folderWorkouts(it.id) }.orEmpty()
        val fullyLabelled = WorkoutClassifier.isFullyLabelled(workouts)
        val storedRaceDate = record?.goalRaceDate?.let(LocalDate::parse)
        val plan = folder?.let { classify(it, workouts, record, method) }
        // Threshold advice and writes retain the athlete's current anchor. Realign alone carries a stored projected
        // anchor until a newer real effort supersedes it.
        val anchor =
            localEffort ?: record?.takeIf { it.pacesEstimated }?.let {
                val floor = DtoMapping.runSportSettings(athlete)?.let(DtoMapping::thresholdHrFloor)
                AnchorSelector.easyRunEstimate(runs, settings.hardEffortActivityIds, today, floor)
            }
        val realignAnchor = if (projectedPlanAnchor != null) newerEffort ?: projectedPlanAnchor else anchor
        val realignAnchorProjected = projectedPlanAnchor != null && realignAnchor == projectedPlanAnchor
        val raceDate =
            storedRaceDate ?: plan
                ?.workouts
                ?.filter { it.kind == WorkoutKind.RACE }
                ?.minOfOrNull { it.date }
        val runsPerWeek = runsPerWeek(record, plan)
        val unit = method.volumeUnit
        val applied = folder != null && folder.id == planDto.trainingPlanId
        val ceiling = planCeiling(settings, unit, plan, applied, record)
        // A run pairs with its event's workout: by the event's plan link, or for an event a move left without one, by the
        // plan record's map of this athlete's moved events (move SPEC AC 133).
        val moved = MovedEvents.of(record, folder?.id, session.analysisOwnerId, athleteId, events)
        val workoutIdByEvent = workoutIdsByEvent(folder?.id, events, moved)
        val completed =
            activities.mapNotNull { a ->
                a.pairedEventId?.let(workoutIdByEvent::get)?.let { CompletedWorkout(it, a.startDateLocal.date) }
            }

        val injuryReports = sharedInjuryReports(settings, read, today)
        // Spans of the whole read, so those before the analysis window still cover the weeks current volume counts.
        // The past year's biggest week looks back further than the lookback.
        val athleteBasis =
            historyBasis(
                listed + session.analysisActivitiesBefore(from, today),
                today,
                unit,
                settings,
                read,
                injuryReports,
            )
        // A generated plan is judged by the basis it was built from and the intent it was built with, not by history read since.
        val generated = record?.takeUnless { it.external }
        val revisionRecord = generated ?: foreignRecord?.takeUnless { it.external }
        val planBasis = generated?.basis?.let(DtoMapping::progressionBasis)
        val planIntent = generated?.let(DtoMapping::planIntent) ?: PlanIntent.NONE
        // A revision replaces the athlete's applied plan, so only that plan, built here for them, is revised (SPEC AC 61).
        val revisable = revisable(revisionRecord, applied, athleteId, session.analysisOwnerId)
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
                anchorProjected = false,
                anchorName = anchor?.activityId?.let { id -> runs.firstOrNull { it.id == id }?.name },
                realignAnchor = realignAnchor,
                realignAnchorProjected = realignAnchorProjected,
                thresholdSettingsId = DtoMapping.runSportSettings(athlete)?.id,
                thresholdAnchorFolderId = null,
                planIntent = planIntent,
                revisable = revisable,
                // Only the applied plan built here for this athlete is realigned, as only it is revised.
                realignInput = realignInput(generated, applied, athleteId, session.analysisOwnerId),
                acceptedDeviations = record?.let(DtoMapping::acceptedDeviations).orEmpty(),
            )
        // Loose calendar workouts are judged beside the applied plan, or with none; another folder picked is judged alone.
        val judgesCalendar = folder == null || applied
        val distanceUnit = record?.planUnit ?: session.analysisDistanceUnit()
        val scheduleOf = { evts: List<CalendarEvent> ->
            if (judgesCalendar) {
                CalendarWorkouts.schedule(
                    evts,
                    today,
                    eventsTo,
                    moved.keys,
                    method,
                    (if (applied && planAnchor != null) planVdot else currentVdot)?.let(method::bands),
                    distanceUnit,
                )
            } else {
                null
            }
        }
        val schedule = scheduleOf(events)
        val withPlan = planDto.trainingPlanId != null
        val calendarCeiling = if (applied) ceiling else settings.ceiling(unit)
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
        val suggestions =
            if (calendarSuggestions.isEmpty()) {
                planSuggestions
            } else {
                (planSuggestions + calendarSuggestions).sortedWith(
                    RulesEngine.displayOrder,
                )
            }
        val accept =
            if (folder == null || plan == null || (methodId == null && foreignRecord == null)) {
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
                    analysedRecord = record ?: foreignRecord,
                    athleteBasis = athleteBasis,
                    runsPerWeek = runsPerWeek,
                    analysedToday = today,
                )
            }
        val activeInjury = RulesEngine.activeInjury(input)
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
                calendar =
                    schedule?.let {
                        CalendarCheck(it.upcoming, it.unreadable, withPlan, settings.forAccept(), planDto.trainingPlanId, today)
                    },
            )
        return context to edited
    }

    /**
     * Whether the selected athlete [athleteId]'s applied plan can be realigned, as an analysis of it finds ([realignInput]):
     * built here for them, of type Race, Base or Maintenance, with its run days recorded (SPEC AC 226, 227). Throws
     * [PreferencesException] when the preferences file cannot be read.
     */
    suspend fun realignable(athleteId: String): Boolean {
        val applied = session.verificationTrainingPlan(athleteId).trainingPlanId ?: return false
        val resources = preferenceReadResources(athleteId, session.analysisOwnerId, applied)
        val prefs = session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        val generated = prefs.plans[applied.toString()]?.takeUnless { it.external }
        return realignInput(generated, applied = true, athleteId, session.analysisOwnerId) != null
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
        if (folderId == null) return prefs.settings(athleteId).volumeCeilingMeters
        val local = prefs.plans[folderId.toString()]
        val matchingFolders = session.ownerFolders().filter { it.id == folderId }
        val folder = matchingFolders.singleOrNull() ?: return prefs.settings(athleteId).volumeCeilingMeters
        if (folder.athleteId != session.analysisOwnerId) return null
        val ownedLocal =
            local?.takeIf { it.folderId == folderId && it.ownerId == session.analysisOwnerId && it.athleteId == athleteId }
        val record = PlanDetailsBlock.withSharedDetails(ownedLocal, folder.description, session.analysisOwnerId, athleteId, folder.id)
        val method = record.trainingMethod
        if (method.volumeUnit != VolumeUnit.DISTANCE_M) return null
        val plan = classify(folder, workouts, record, method)
        return planCeiling(prefs.settings(athleteId), method.volumeUnit, plan, applied = true, record)
    }

    /** Stores [method] as folder [folderId]'s record, so later analyses and verifications use it; the folder stays external. */
    private suspend fun storeMethod(
        folderId: Long,
        athleteId: String,
        method: MethodId,
    ): PlanRecord? {
        val record =
            PlanRecord(
                folderId = folderId,
                ownerId = session.analysisOwnerId,
                athleteId = athleteId,
                method = method.name,
                origin = PlanOrigin.EXTERNAL,
            )
        var stored: PlanRecord? = null
        session.verificationPreferences.preferencesIo("use") {
            it.updateScoped(preferenceReadResources(athleteId, session.analysisOwnerId, folderId)) { p ->
                val key = folderId.toString()
                val current = p.plans[key]
                if (current != null &&
                    (current.folderId != folderId || !current.builtFor(athleteId, session.analysisOwnerId))
                ) {
                    p
                } else {
                    stored = record
                    p.copy(plans = p.plans + (key to record))
                }
            }
        }
        return stored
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
        ): AnalysedPlan = classifyPlan(folder, workouts, record, method)
    }
}
