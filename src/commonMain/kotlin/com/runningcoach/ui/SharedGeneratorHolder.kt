package com.runningcoach.ui

import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.OTHER_SELECTED_ATHLETE
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.analysisWindowActivities
import com.runningcoach.app.anchorCandidates
import com.runningcoach.app.ceiling
import com.runningcoach.app.hasCeilingSetting
import com.runningcoach.app.preferenceReadResources
import com.runningcoach.app.preferencesIo
import com.runningcoach.app.withCeiling
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.data.loadScoped
import com.runningcoach.data.updateScoped
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.FitnessStartSource
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanReadiness
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.TrainingLoad
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.planWeeks
import com.runningcoach.ui.components.firstName
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.concurrent.Volatile

/**
 * Builds a plan for the selected athlete from the form, anchors and volume ceiling. Loading and previewing only read
 * from intervals.icu (AC 81); plan validation and generation run on [compute], never on the UI thread. [onWritten] runs
 * after a write that may have created anything in intervals.icu, a write stopped by a thrown failure included; then
 * [onApplied] too when it may have changed which plan the athlete has applied ([appliedBy]). Where this device's plan
 * history must first be checked, [historyReadyFor] names the athlete whose history is ready, and the holder loads only
 * once it names the selected one; with none, it loads for every athlete selected.
 */
open class SharedGeneratorHolder(
    private val session: GeneratorSession,
    private val writer: PlanWriter,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val onWritten: () -> Unit = {},
    private val onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
    private val planDetailsWriter: PlanDetailsWriter? = null,
    private val log: (String) -> Unit = {},
    private val historyReadyFor: Flow<String?>? = null,
    private val onPlanGenerated: () -> Unit = {},
) : GeneratorActions {
    private val mutableState = MutableStateFlow(GeneratorState())
    val state: StateFlow<GeneratorState> = mutableState.asStateFlow()
    private val pendingWrites = MutableStateFlow(0)
    val writeLaunches: StateFlow<Int> = pendingWrites.asStateFlow()
    private val mutableChanges = MutableStateFlow(0L)
    val changes: StateFlow<Long> = mutableChanges.asStateFlow()
    private val loads =
        PortableLoadRunner(scope, session::generatorLoadError, log) { loading, error ->
            // A load never hides the shown write's error; both are listed.
            val text = listOfNotNull(error, shownWrite?.error).joinToString("\n").ifEmpty { null }
            // A failed load builds no preview, so the readiness note waits for none.
            val failed = !loading && error != null
            if (failed) loadRunning = false
            mutableState.update { it.copy(loading = loading, error = text, planReadiness = it.planReadiness.takeUnless { failed }) }
        }

    /** What the last [load] read for the selected athlete; [LoadedInputs.EMPTY] until a load completes. */
    private var loaded = LoadedInputs.EMPTY

    /**
     * The prefilled fields the user has set since the athlete was selected (SPEC AC 189), which loads and edits then leave
     * as set; the goal follows the athlete's [goalDrafts] (AC 177).
     */
    private val touched = mutableSetOf<Prefill>()

    /**
     * A race distance picked while a load was reading the calendar, with its athlete: stored once that load knows the
     * upcoming race the pick was made under (SPEC AC 162).
     */
    private var pendingChoice: Pair<String, Double>? = null

    /** Bumped whenever the preview inputs or the athlete change, so a preview computed for older inputs is dropped. */
    private var inputVersion = 0L

    /**
     * Whether the inputs read by the last [load] are current: false from the moment a load starts until one succeeds,
     * so no preview is built from inputs a reload is replacing, or failed to replace.
     */
    private var inputsCurrent = true

    // Whether a load is reading the inputs; it schedules a preview of its own once it succeeds.
    private var loadRunning = false

    /**
     * The one computation of [GeneratorState.defaultCeiling] for the inputs as they stand; a newer one cancels it, and
     * only the latest ([defaultGeneration]) may write its result.
     */
    private var defaultJob: Job? = null
    private var defaultGeneration = 0L

    /** The owner's folder names read alongside the latest load ([takeNames]); null when unread. A newer load cancels it. */
    private var folderNames: Deferred<List<FolderSnapshot>?>? = null

    /** The preview scheduled by the last input change ([schedulePreview]); a newer change cancels it. */
    private var autoPreview: Job? = null

    /** The estimate-only projection for the current plan; field edits supersede only this work. */
    private var fitnessProjectionJob: Job? = null
    private var fitnessVersion = 0L

    /**
     * The folder name [result] took in the owner's library, so later default names avoid it; null when none did. Each
     * result names its own folder, so overlapping writes for different athletes each record theirs.
     */
    private fun written(result: CreateResult): String? =
        when (result) {
            is CreateResult.Success -> result.folderName
            is CreateResult.FolderExists -> result.name
            else -> null
        }

    /** A [plan] to write in [mode], built from the inputs at [inputVersion] for the selection at [selectionEpoch]. */
    private class Draft(
        val plan: GeneratedPlan,
        val mode: CreateMode,
        val inputVersion: Long,
        val selectionEpoch: Long,
        val startingFitnessText: String,
        val startingFatigueText: String,
        val startingFitness: Double?,
        val startingFatigue: Double?,
    )

    // A plan written through the replace prompt (AC 89, 90).
    private val planWrite =
        ReplaceWrite<Draft>(
            scope,
            session,
            { draft, athleteId, token ->
                // Refused, sending nothing, should the selection have changed between the ask and the write's start, even
                // back to the same athlete (C-G9); a write already started goes on for its athlete (AC 92).
                if (session.selectionEpoch != draft.selectionEpoch) {
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, OTHER_SELECTED_ATHLETE)
                } else {
                    writer.create(
                        draft.plan,
                        draft.mode,
                        athleteId,
                        token,
                        loaded.appliedRecord,
                        startingFitness = draft.startingFitness,
                        startingFatigue = draft.startingFatigue,
                    )
                }
            },
            { info -> mutableState.update { it.copy(replacePrompt = info) } },
            { athleteId, result, replaced ->
                written(result)?.let { name -> loaded = loaded.copy(takenNames = loaded.takenNames + name) }
                if (result is CreateResult.Success || result is CreateResult.Failure) noteWritten()
                if (result !is CreateResult.Busy || athleteId == session.selectedAthleteId.value) {
                    deliver(WriteOutcome(athleteId, result, null, replaced))
                }
                // A failed write may have left a partial folder of its name: the library is read again (QA-8).
                if (result is CreateResult.Failure) {
                    readFolderNames()?.let { folders ->
                        loaded = loaded.copy(takenNames = loaded.takenNames + folders.map { it.name })
                    }
                }
                if (result is CreateResult.Failure || result is CreateResult.FolderExists) renumberAfterFailure(athleteId)
            },
            { athleteId, failure ->
                // What was written is unknown.
                noteWritten()
                deliver(WriteOutcome(athleteId, null, "Creating the plan stopped: ${failure.message}. $CHECK_INTERVALS_MESSAGE"))
            },
            {
                shownWrite = null
                mutableState.update { it.copy(error = null, result = null, renamedTo = null) }
            },
            // Only Create and apply can change which plan is applied (RR-1).
            applies = { it.mode == CreateMode.CREATE_AND_APPLY },
            onApplied = onApplied,
        )

    /**
     * A finished write's result or error text, always shown under [athleteId] and never under another athlete, with the
     * plan the confirmed replace prompt named, which it [replaced] (null: none).
     */
    private class WriteOutcome(
        val athleteId: String,
        val result: CreateResult?,
        val error: String?,
        val replaced: ReplaceInfo? = null,
    )

    /** The outcome on screen now, until an edit, preview or new write dismisses it. */
    private var shownWrite: WriteOutcome? = null

    private fun noteWritten() {
        mutableChanges.update { it + 1 }
        onWritten()
    }

    private fun updateCeilingError(
        athleteId: String,
        error: String,
    ) {
        mutableState.update { current ->
            if (session.selectedAthleteId.value == athleteId) current.copy(error = error) else current
        }
    }

    /** Outcomes of athletes not selected now, shown when each is selected again. */
    private val unseenWrites = mutableMapOf<String, WriteOutcome>()

    /** The latest ceiling text typed for an athlete and unit; [editId] orders it against pending saves. */
    private class CeilingDraft(
        val input: String,
        val editId: Long,
    )

    /** Ceiling text typed for each athlete and unit, which wins over the stored value, even while blank or invalid. */
    private val ceilingDrafts = mutableMapOf<Pair<String, VolumeUnit>, CeilingDraft>()

    /**
     * Each athlete's typed or cleared goal text, kept for the session and never written to prefs, so switching back to an
     * athlete restores it (SPEC AC 177).
     */
    private val goalDrafts = mutableMapOf<String, String>()

    /** Serializes ceiling saves; only the latest edit per athlete and volume unit is written, and only when valid or blank. */
    private val ceilingSaves = Mutex()
    private var ceilingEdits = 0L

    // The selected athlete once their plan history is ready, where it must be checked first ([historyReadyFor]).
    @Volatile
    private var readyAthlete: String? = null

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }.collect { writing ->
                mutableState.update { it.copy(writing = writing) }
            }
        }
        scope.launch {
            val readyFor = historyReadyFor
            if (readyFor == null) {
                session.selectedAthleteId.drop(1).collect {
                    resetForSelection()
                    load()
                }
            } else {
                var shown = session.selectedAthleteId.value
                // Loaded each time the selected athlete's history becomes ready, never before (C-G3).
                combine(session.selectedAthleteId, readyFor) { selected, ready -> selected to (ready == selected) }
                    .distinctUntilChanged()
                    .collect { (selected, ready) ->
                        if (selected != shown) {
                            shown = selected
                            resetForSelection()
                        }
                        readyAthlete = selected.takeIf { ready }
                        if (ready) load()
                    }
            }
        }
    }

    /**
     * Reads the inputs again (time off or the calendar's spans changed elsewhere), once the selected athlete's plan
     * history is ready; until then the load that readiness starts reads them.
     */
    fun reload(): Job = if (historyReadyFor == null || readyAthlete == session.selectedAthleteId.value) load() else completedJob()

    /** Clears everything of the previous athlete; their write outcome waits for them. */
    private fun resetForSelection() {
        // Nothing still reading or computing for the previous athlete may fill in the new one's form.
        loads.cancel()
        folderNames?.cancel()
        folderNames = null
        autoPreview?.cancel()
        cancelFitnessProjection()
        defaultJob?.cancel()
        defaultJob = null
        defaultGeneration++
        // The previous athlete's anchors and ceiling never apply to the new selection; its write outcome waits for it.
        val selected = session.selectedAthleteId.value
        shownWrite?.takeIf { it.athleteId != selected }?.let { unseenWrites[it.athleteId] = it }
        val outcome = shownWrite?.takeIf { it.athleteId == selected } ?: unseenWrites.remove(selected)
        shownWrite = outcome
        val goal = goalDrafts[selected]
        mutableState.update {
            GeneratorState(
                writing = it.writing,
                result = outcome?.result,
                replaced = outcome?.replaced,
                error = outcome?.error,
                goalTime = goal.orEmpty(),
            )
        }
        // A pick still waiting for its load is stored as made: under no calendar race.
        pendingChoice?.takeIf { it.first != selected }?.let { (athleteId, distanceM) -> storeChoice(athleteId, distanceM, null) }
        pendingChoice = null
        loaded = LoadedInputs.EMPTY
        touched.clear()
        if (goal != null) touched += Prefill.GOAL
        inputVersion++
        planWrite.clear()
    }

    /**
     * Reads the selected athlete's activities, run history, calendar events (from [GeneratorDefaults.eventsFrom] through
     * [GeneratorDefaults.eventsThrough]), weekday availability, stored settings and the applied plan's record into
     * [loaded], then sets the anchors, start date and ceiling (the draft, else the stored value for the method's unit,
     * else blank for the default) and applies [GeneratorDefaults] to every untouched field. Calendar events that cannot be
     * read leave the spans out, with a note. The preview and any replace prompt are dropped as the load starts, as they
     * were built from the inputs it replaces, and none is built again until a load succeeds; then the preview rebuilds on
     * its own ([schedulePreview]). The owner's folder names, which only number the default plan name, are read alongside
     * and never hold the load up, its retries included ([takeNames]).
     */
    fun load(): Job {
        inputVersion++
        inputsCurrent = false
        loadRunning = true
        planWrite.clear()
        autoPreview?.cancel()
        cancelFitnessProjection()
        mutableState.update {
            // The preview the load schedules once it succeeds is coming for a Race form that reads (user decision 2026-12-08).
            it.copy(
                preview = null,
                validation = null,
                warning = null,
                checks = emptyList(),
                workoutLoads = emptyMap(),
                fitnessProjection = emptyList(),
                loadCalibration = null,
                replacePrompt = null,
                planReadiness = PlanReadinessState.Pending.takeIf { _ -> raceFormReads(it) },
            )
        }
        folderNames?.cancel()
        val names = scope.async { readFolderNames() }.also { folderNames = it }
        return loads.launch {
            val athleteId = session.selectedAthleteId.value
            val planDto = session.verificationTrainingPlan(athleteId)
            val day = session.generatorToday(planDto)
            val prefs = readPrefs(athleteId, planDto.trainingPlanId)
            val stored = prefs.settings(athleteId)
            val appliedLocal =
                planDto.trainingPlanId
                    ?.let { prefs.plans[it.toString()] }
                    ?.takeIf { it.ownerId == session.analysisOwnerId && it.athleteId == athleteId }
            val applied =
                planDto.trainingPlanId?.let { folderId ->
                    val matchingFolders = names.await()?.filter { it.id == folderId }
                    when {
                        matchingFolders == null -> appliedLocal
                        matchingFolders.size != 1 -> null
                        matchingFolders.single().athleteId != session.analysisOwnerId -> null
                        else ->
                            PlanDetailsBlock.withSharedDetails(
                                appliedLocal,
                                matchingFolders.single().description,
                                session.analysisOwnerId,
                                athleteId,
                                folderId,
                            )
                    }
                }
            val window = session.analysisWindowActivities(athleteId, day, stored.hardEffortActivityIds)
            val history = window.listed + session.analysisActivitiesBefore(window.from, day)
            // Through the plan's last day as the form stands, when that is past the longest plan from the default start.
            val through = GeneratorDefaults.eventsThrough(day, GeneratorRequest.lastDay(state.value, day))
            val requestedStart = state.value.startDate ?: PlanRequestValidator.defaultStartDate(day)
            val fitnessThrough = if (requestedStart > day) requestedStart.minus(1, DateTimeUnit.DAY) else day
            val wellnessThrough = maxOf(through, fitnessThrough)
            var wellnessAvailable = true
            val wellness =
                try {
                    session.analysisWellness(day.minus(FITNESS_WEEKS_BACK, DateTimeUnit.WEEK), wellnessThrough)
                } catch (e: IntervalsApiException) {
                    wellnessAvailable = false
                    session.generatorLog("${e::class.simpleName ?: "IntervalsApiException"} HTTP ${e.status ?: "none"}")
                    emptyList()
                }
            val events =
                try {
                    val eventsFrom = GeneratorDefaults.eventsFrom(day)
                    val reportHistoryFrom = day.minus(InjuryCalendarReport.MAX_REPORT_AGE_DAYS, DateTimeUnit.DAY)
                    val ordinaryRead = session.analysisEventsWithLookback(eventsFrom, through)
                    val reportRead = session.analysisInjuryEvents(reportHistoryFrom, day, athleteId)
                    val read = (ordinaryRead + reportRead).distinctBy { it.id }
                    (
                        CalendarEventRanges.overlapping(read, eventsFrom, through) +
                            read.filter { InjuryCalendarReport.isReport(it.externalId) }
                    ).distinctBy { it.id }
                } catch (e: IntervalsApiException) {
                    null
                }
            val movedEvents =
                events
                    ?.let {
                        MovedEvents.of(applied, planDto.trainingPlanId, session.analysisOwnerId, athleteId, it)
                    }.orEmpty()
            val profile = readAthlete()
            val weekdays =
                profile?.let {
                    DtoMapping.weekdayAvailability(it, session::generatorLog)
                }
            // A coached athlete's default plan name carries their first name.
            val coached = profile?.name?.let(::firstName)?.takeIf { it.isNotBlank() && athleteId != session.analysisOwnerId }
            val inputs =
                LoadedInputs
                    .of(
                        day,
                        stored,
                        history,
                        events,
                        through,
                        applied,
                        weekdays,
                        wellnessRecords = wellness,
                        wellnessAvailable = wellnessAvailable,
                        wellnessThrough = wellnessThrough,
                        appliedFolderId = planDto.trainingPlanId,
                        appliedMovedEvents = movedEvents,
                    ).copy(athleteFirstName = coached)
            // A load for an athlete no longer selected fills in nothing of the one now shown.
            if (athleteId != session.selectedAthleteId.value) return@launch
            loaded = inputs
            val runs = window.runs.sortedByDescending { it.startDateLocal }
            val candidates = anchorCandidates(runs, stored, day)
            inputVersion++
            // The anchors and ceiling may have changed, so an open replace prompt for the old preview is void.
            planWrite.clear()
            val hrFloor = profile?.let(DtoMapping::runSportSettings)?.let(DtoMapping::thresholdHrFloor)
            val previous = state.value
            val defaultAnchor =
                AnchorSelector.defaultAnchor(candidates, day)
                    ?: AnchorSelector.easyRunEstimate(runs, stored.hardEffortActivityIds, day, hrFloor)
            val keepProjectedChoice =
                previous.anchorEdited &&
                    previous.anchorProjected &&
                    previous.selectedAnchor != null &&
                    previous.baseAnchor?.let { it in candidates } == true
            val keepMeasuredChoice =
                previous.anchorEdited &&
                    !previous.anchorProjected &&
                    previous.selectedAnchor?.let { it in candidates } == true
            val keptBase = previous.baseAnchor?.takeIf { it in candidates }
            val baseAnchor =
                when {
                    keepProjectedChoice -> keptBase
                    keepMeasuredChoice -> previous.selectedAnchor
                    else -> defaultAnchor
                }
            val selectedAnchor =
                when {
                    keepProjectedChoice -> previous.selectedAnchor
                    keepMeasuredChoice -> previous.selectedAnchor
                    else -> defaultAnchor
                }
            mutableState.update {
                val form =
                    it.copy(
                        calendarNote = if (events == null) CALENDAR_UNREAD_NOTE else null,
                        preview = null,
                        validation = null,
                        warning = null,
                        checks = emptyList(),
                        workoutLoads = emptyMap(),
                        fitnessProjection = emptyList(),
                        loadCalibration = null,
                        defaultCeiling = null,
                        replacePrompt = null,
                        recentRuns = runs,
                        today = day,
                        hardEffortIds = stored.hardEffortActivityIds,
                        thresholdHrFloor = hrFloor,
                        candidates = candidates,
                        selectedAnchor = selectedAnchor,
                        baseAnchor = baseAnchor,
                        anchorEdited = keepProjectedChoice || keepMeasuredChoice,
                        anchorProjected = keepProjectedChoice,
                        projectedFigures = null,
                        ceiling = VolumeInput(ceilingFor(athleteId, it.method, stored, applied)),
                    )
                withNameErrors(GeneratorDefaults.apply(form, inputs, touched))
            }
            // A distance picked while this load read the calendar was picked under the race it found (SPEC AC 162).
            pendingChoice?.takeIf { it.first == athleteId }?.let { (_, distanceM) ->
                storeChoice(athleteId, distanceM, inputs.upcomingRace?.id)
            }
            pendingChoice = null
            inputsCurrent = true
            loadRunning = false
            refreshDefaultCeiling()
            schedulePreview()
            scope.launch { names.await()?.let { takeNames(names, it) } }
            // The form moved past the calendar read while this load ran: read it again.
            if (readsPastLoadedRanges(state.value)) scope.launch { load() }
        }
    }

    /**
     * Switches the method. The ceiling becomes the new unit's draft or stored value, else blank for that method's
     * default (AC 74); a typed current volume is kept only while the unit stays the same. Down weeks follow the method's
     * default until the user picks one (SPEC AC 85, [GeneratorDefaults.refresh]). The race distance and date stay as they
     * are, suggested or chosen: the race the runner aims at does not depend on the method (QA-2); the goal and the notes
     * follow the new method.
     */
    override fun setMethod(method: MethodId) = edit { withMethod(it, method) }

    private fun withMethod(
        form: GeneratorState,
        method: MethodId,
    ): GeneratorState {
        val sameUnit = methodFor(method).volumeUnit == methodFor(form.method).volumeUnit
        return form.copy(
            method = method,
            currentVolume = if (sameUnit) form.currentVolume else VolumeInput(),
            recentLongestRun = if (sameUnit) form.recentLongestRun else VolumeInput(),
            ceiling = VolumeInput(ceilingFor(session.selectedAthleteId.value, method, loaded.settings, loaded.appliedRecord)),
        )
    }

    /**
     * Writes the plan in [units]' unit, the display unit (QA-6): its titles, distance steps and paces. A change is an input
     * change, so the preview is built again in the new unit.
     */
    fun setUnits(units: Units) {
        if (units.distanceUnit != state.value.distanceUnit) edit { it.copy(distanceUnit = units.distanceUnit) }
    }

    /** Picks the plan type; every other type's fields stay as they are, to show again on switching back (SPEC AC 109). */
    override fun setPlanType(type: PlanType) = touch(Prefill.PLAN_TYPE) { it.copy(planType = type, handOff = null) }

    /** Picks the down-week interval, null for Off; method switches and reloads then keep it (SPEC AC 84, 85). */
    override fun setDownWeeks(every: Int?) {
        leave(PlanRequestValidator.FIELD_DOWN_WEEKS)
        touch(Prefill.DOWN_WEEKS) { it.copy(downWeekEvery = every) }
    }

    /**
     * Marks [field] (a `FIELD_` key) as left by the user, so its error shows from now on (DESIGN "Forms"). Text fields
     * call this as they lose focus; pickers, steppers and toggles are left as soon as they are set.
     */
    override fun leave(field: String) = mutableState.update { it.copy(formErrors = it.formErrors.leave(field)) }

    /** Sets a Base plan's full weeks as typed; blank stands for [PlanRequestValidator.DEFAULT_BASE_WEEKS]. */
    override fun setBaseWeeks(text: String) = edit { it.copy(baseWeeks = text) }

    /** Sets a Post-race plan's race run. */
    override fun setPostRaceDistance(distanceM: Double) = edit { it.copy(postRaceDistanceM = distanceM) }

    /** Sets a Post-race plan's race day; the start date becomes the later of the day after it and tomorrow (SPEC AC 108). */
    override fun setPostRaceDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_RACE_DAY)
        edit { it.copy(postRaceDate = date, startDate = dayAfter(date, it.today ?: date)) }
    }

    /**
     * Takes the [GeneratorState.handOff] after a recovery as a [type] plan, Maintenance or Base building (SPEC AC 130):
     * from its start date and with its method. Base building's target weekly volume is its V_race, kept as this
     * session's ceiling draft for that unit and never saved, so the athlete's stored ceiling stays as they set it (AC 82).
     */
    override fun handOff(type: PlanType): Job {
        val notice = state.value.handOff ?: return completedJob()
        val vRace = notice.vRace?.takeIf { type == PlanType.BASE }
        if (vRace != null) {
            // The latest edit id: a save still pending for a typed ceiling stays current and is written as typed.
            ceilingDrafts[session.selectedAthleteId.value to methodFor(notice.method).volumeUnit] =
                CeilingDraft(formatDecimal(vRace), ceilingEdits)
        }
        touch(Prefill.PLAN_TYPE) { withMethod(it, notice.method).copy(planType = type, startDate = notice.startDate, handOff = null) }
        return completedJob()
    }

    /** Sets the plan (folder) name, which the default ceiling does not depend on. */
    override fun setName(name: String) = touch(Prefill.NAME, keepDefault = true) { it.copy(name = name, autoNamed = false) }

    override fun setRaceDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_RACE_DATE)
        touch(Prefill.RACE_DATE) { it.copy(raceDate = date) }
    }

    /**
     * Picks the race distance and stores it as the selected athlete's choice, with the upcoming calendar race's id at
     * this moment (SPEC AC 162), so later loads keep it until another calendar race appears (AC 149). While a load is
     * reading the calendar, that race is not known yet: the load stores the choice once it is.
     */
    override fun setRaceDistance(distanceM: Double): Job {
        leave(PlanRequestValidator.FIELD_RACE_DISTANCE)
        touch(Prefill.RACE_DISTANCE) { it.copy(raceDistanceM = distanceM) }
        val athleteId = session.selectedAthleteId.value
        if (!inputsCurrent || loaded.today == null) {
            pendingChoice = athleteId to distanceM
            return completedJob()
        }
        return storeChoice(athleteId, distanceM, loaded.upcomingRace?.id)
    }

    /** Stores [distanceM] as [athleteId]'s race-distance choice, made under the calendar race [eventId] (null: none). */
    private fun storeChoice(
        athleteId: String,
        distanceM: Double,
        eventId: Long?,
    ): Job = scope.launch { updateSettings(athleteId) { it.copy(raceDistanceChoice = RaceDistanceChoiceRecord(distanceM, eventId)) } }

    /** Sets the athlete's first day, which may be any weekday (SPEC AC 98); the race date stays as chosen. */
    override fun setStartDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_START_DATE)
        edit(reloadForRange = false) { it.copy(startDate = date) }
        if (readsPastLoadedRanges(state.value)) load()
    }

    override fun setRunsPerWeek(runs: Int) = setRunPattern { it.copy(runsPerWeek = runs) }

    /**
     * Sets the goal as typed: blank text clears it, so the plan has no goal; either way no later change re-prefills it
     * for this athlete this session (SPEC AC 172, 173, 177).
     */
    override fun setGoalTime(text: String) {
        goalDrafts[session.selectedAthleteId.value] = text
        touch(Prefill.GOAL) { it.copy(goalTime = text) }
    }

    /** Makes [day] available or unavailable; a limited day becomes unavailable, and available again with no limit (SPEC AC 59). */
    override fun toggleUnavailableDay(day: DayOfWeek) =
        setRunPattern {
            it.copy(
                unavailableDays = if (day in it.unavailableDays) it.unavailableDays - day else it.unavailableDays + day,
                limitedWeekdays = it.limitedWeekdays - day,
            )
        }

    /** Sets the long-run day; a limited weekday chosen for it loses its limit (SPEC AC 59). */
    override fun setLongRunDay(day: DayOfWeek) = setRunPattern { it.copy(longRunDay = day, limitedWeekdays = it.limitedWeekdays - day) }

    /** An edit to the run pattern, whose runs per week, days and long-run day are checked together, so all are left. */
    private fun setRunPattern(transform: (GeneratorState) -> GeneratorState) {
        leave(PlanRequestValidator.FIELD_RUNS_PER_WEEK)
        leave(PlanRequestValidator.FIELD_LONG_RUN_DAY)
        touch(Prefill.RUN_PATTERN, transform = transform)
    }

    override fun selectAnchor(anchor: AnchorCandidate) =
        edit {
            val projected = anchor == it.projectedFigures?.projectedAnchor && it.projectedFigures?.usesProjection == true
            it.copy(
                selectedAnchor = anchor,
                baseAnchor = if (projected) it.baseAnchor else anchor,
                anchorEdited = true,
                anchorProjected = projected,
            )
        }

    /** Whether the start-date picker offers [date]: today or later (SPEC AC 96); any date before the first load. */
    override fun startSelectable(date: LocalDate): Boolean = state.value.today?.let { date >= it } ?: true

    /**
     * Whether the race-date picker offers [date]: after the start date (SPEC AC 96), far enough after it for the
     * shortest plan the validator takes; any date before a start date is set.
     */
    override fun raceSelectable(date: LocalDate): Boolean =
        state.value.startDate?.let { date > it && PlanRequestValidator.planWeeks(it, date) >= PlanRequestValidator.PLAN_WEEKS.first }
            ?: true

    /** Whether the race-result picker offers [date]: today or earlier (SPEC AC 97); any date before the first load. */
    override fun manualRaceSelectable(date: LocalDate): Boolean = state.value.today?.let { date <= it } ?: true

    /**
     * Sets the ceiling from [text] typed in a display unit of [perUnit] metres (distance plans) or seconds (time plans),
     * the text kept as typed for [GeneratorState.ceilingText]. A positive number is converted and stored for the selected
     * athlete in the method's unit (AC 82); other athletes keep their own. Blank text removes the stored value, so the
     * default applies everywhere (AC 70); other text is kept unsaved. Saves wait [CEILING_SAVE_DELAY_MS] and run one at a
     * time, and a save superseded by a later edit is skipped, so typing writes the file once and the last edit always
     * wins (AC 71).
     */
    override fun setCeilingIn(
        text: String,
        perUnit: Double,
    ): Job = setCeilingTo(VolumeInput.typed(text, perUnit))

    private fun setCeilingTo(ceiling: VolumeInput): Job {
        edit(keepDefault = true) { it.copy(ceiling = ceiling) }
        val input = ceiling.text
        val athleteId = session.selectedAthleteId.value
        val unit = methodFor(state.value.method).volumeUnit
        val appliedRecord = loaded.appliedRecord
        val editId = ++ceilingEdits
        ceilingDrafts[athleteId to unit] = CeilingDraft(input, editId)
        val value = ceiling.number
        if (value == null && input.isNotBlank()) return completedJob()
        return scope.launch {
            delay(CEILING_SAVE_DELAY_MS)
            ceilingSaves.withLock {
                if (ceilingDrafts[athleteId to unit]?.editId != editId) return@launch
                val applied = appliedRecord?.takeIf { it.athleteId == athleteId && !it.external }
                if (applied == null) {
                    updateSettings(athleteId) { it.withCeiling(unit, value) }
                } else {
                    val details = planDetailsWriter
                    if (details == null) {
                        updateCeilingError(athleteId, "Shared plan details are unavailable; the ceiling was not saved.")
                    } else {
                        when (val result = details.editVolumeCeiling(applied, unit, value)) {
                            PlanDetailsWriteResult.Verified -> {
                                if (session.selectedAthleteId.value == athleteId) {
                                    val key = applied.folderId.toString()
                                    val saved =
                                        try {
                                            session.verificationPreferences.preferencesIo("read") {
                                                val resources = setOf(PreferenceResources.plan(key))
                                                val preferences = it.loadScoped(resources)
                                                preferences.plans[key]
                                            }
                                        } catch (e: PreferencesException) {
                                            updateCeilingError(
                                                athleteId,
                                                "The ceiling was saved, but its local plan record could not be reloaded: ${e.message}",
                                            )
                                            null
                                        }
                                    if (saved != null) {
                                        loaded = loaded.copy(appliedRecord = saved)
                                    } else if (mutableState.value.error == null) {
                                        updateCeilingError(
                                            athleteId,
                                            "The ceiling was saved, but its local plan record could not be reloaded.",
                                        )
                                    }
                                }
                                noteWritten()
                            }
                            PlanDetailsWriteResult.Busy ->
                                updateCeilingError(athleteId, "Another calendar write is in progress; the ceiling was not saved.")
                            is PlanDetailsWriteResult.Refused -> updateCeilingError(athleteId, result.message)
                            is PlanDetailsWriteResult.Uncertain -> updateCeilingError(athleteId, result.message)
                        }
                    }
                }
            }
        }
    }

    /**
     * Computes the default ceiling for the form as it stands, when one is computable, so a blank ceiling field shows it
     * as its hint and a preview builds with it; the field text stays as the user left it. Cancels the computation for
     * older inputs, whose result is never written.
     */
    private fun refreshDefaultCeiling() {
        defaultJob?.cancel()
        defaultJob = null
        val generation = ++defaultGeneration
        val request = GeneratorRequest.read(state.value, loaded).first ?: return
        val athleteId = session.selectedAthleteId.value
        defaultJob =
            scope.launch {
                val default = withContext(compute) { PlanRequestValidator.defaultCeiling(request) } ?: return@launch
                if (generation != defaultGeneration || athleteId != session.selectedAthleteId.value) return@launch
                mutableState.update { it.copy(defaultCeiling = default) }
            }
    }

    /**
     * Sets the current weekly volume from [text] typed in a display unit of [perUnit] metres or seconds; the generator
     * receives it in place of the computed one (AC 65), and the text is kept as typed. Blank text goes back to the
     * computed value, which the blank field shows as its hint.
     */
    override fun setCurrentVolumeIn(
        text: String,
        perUnit: Double,
    ) = edit { it.copy(currentVolume = if (text.isBlank()) VolumeInput() else VolumeInput.typed(text, perUnit)) }

    override fun setRecentLongestRunIn(
        text: String,
        perUnit: Double,
    ) = edit { it.copy(recentLongestRun = if (text.isBlank()) VolumeInput() else VolumeInput.typed(text, perUnit)) }

    override fun setStartingFitness(text: String) {
        touched += Prefill.STARTING_FITNESS
        updateFitnessAnchor(Prefill.STARTING_FITNESS) {
            it.copy(startingFitness = text, startingFitnessSource = null)
        }
    }

    override fun setStartingFatigue(text: String) {
        touched += Prefill.STARTING_FATIGUE
        updateFitnessAnchor(Prefill.STARTING_FATIGUE) {
            it.copy(startingFatigue = text, startingFatigueSource = null)
        }
    }

    /** A CTL/ATL text edit keeps the generated plan and reprojects only its display estimate. */
    private fun updateFitnessAnchor(
        field: Prefill,
        transform: (GeneratorState) -> GeneratorState,
    ) {
        mutableState.update { current ->
            transform(current)
                .withPrefilled(field, false)
                .copy(fitnessProjection = emptyList())
        }
        scheduleFitnessProjection(AUTO_PREVIEW_DELAY_MS)
    }

    /** Marks or unmarks run [activityId] as a hard effort for the selected athlete, then reloads the anchors. */
    override fun toggleHardEffort(activityId: String): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val updated =
                updateSettings(athleteId) {
                    val ids = it.hardEffortActivityIds
                    it.copy(hardEffortActivityIds = if (activityId in ids) ids - activityId else ids + activityId)
                }
            if (updated && athleteId == session.selectedAthleteId.value) load().join()
        }
    }

    /** Stores a race result entered by hand for the selected athlete and adds it to the anchor candidates. */
    override fun addManualRace(
        date: LocalDate,
        distanceM: Double,
        timeSec: Double,
    ): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val record = ManualRaceRecord(date.toString(), distanceM, timeSec)
            if (!updateSettings(athleteId) { it.copy(manualRaceResults = it.manualRaceResults + record) }) return@launch
            // Another athlete's anchors are on screen now; they reload their own candidates.
            if (athleteId != session.selectedAthleteId.value) return@launch
            val current = state.value
            val day = current.today ?: return@launch
            val candidates = anchorCandidates(current.recentRuns, loaded.settings, day)
            // A first real anchor replaces an estimate from the easy runs (QA-1).
            val chosen =
                current.selectedAnchor?.takeIf { current.anchorEdited }
                    ?: current.selectedAnchor?.takeUnless { it.source == AnchorSource.EASY_RUNS || current.anchorProjected }
            val anchor = chosen ?: AnchorSelector.defaultAnchor(candidates, day) ?: current.selectedAnchor
            // A first anchor is an input change: the preview is stale and the default ceiling can now be computed.
            if (anchor != current.selectedAnchor) {
                edit {
                    it.copy(
                        candidates = candidates,
                        selectedAnchor = anchor,
                        baseAnchor = if (current.anchorEdited && current.anchorProjected) current.baseAnchor else anchor,
                        anchorEdited = current.anchorEdited,
                        anchorProjected = current.anchorEdited && current.anchorProjected && anchor == current.selectedAnchor,
                    )
                }
            } else {
                mutableState.update { it.copy(candidates = candidates) }
            }
        }
    }

    /**
     * Previews [AUTO_PREVIEW_DELAY_MS] after an input change, cancelling the preview the change before scheduled, so a
     * burst of edits previews once (SPEC AC 114).
     */
    private fun schedulePreview() {
        autoPreview?.cancel()
        // A Race preview is coming for inputs that read: the readiness note waits for its plan rather than reading an
        // older one, and only then (user decision 2026-12-08).
        val coming = (inputsCurrent || loadRunning) && raceFormReads(state.value)
        mutableState.update { it.copy(planReadiness = PlanReadinessState.Pending.takeIf { coming }) }
        autoPreview =
            scope.launch {
                delay(AUTO_PREVIEW_DELAY_MS)
                buildPreview()
            }
    }

    private fun cancelFitnessProjection() {
        fitnessVersion++
        fitnessProjectionJob?.cancel()
        fitnessProjectionJob = null
    }

    /** Recalculates only the display forecast for the already-generated plan and its per-workout load estimates. */
    private fun scheduleFitnessProjection(delayMillis: Long = 0L) {
        fitnessProjectionJob?.cancel()
        val version = ++fitnessVersion
        val previewVersion = inputVersion
        val athleteId = session.selectedAthleteId.value
        val current = state.value
        val plan = current.preview ?: return
        val startsToday = plan.spec.startDate == current.today
        val anchorDate = if (startsToday) plan.spec.startDate.minus(1, DateTimeUnit.DAY) else current.startingFitnessDate ?: return
        val priorDayValues =
            if (startsToday) {
                FitnessProjection.startingValues(
                    loaded.wellnessRecords,
                    anchorDate,
                    anchorDate,
                    loaded.wellnessAvailable,
                )
            } else {
                null
            }
        val fitness =
            if (priorDayValues != null && Prefill.STARTING_FITNESS !in touched) {
                priorDayValues.fitness
            } else {
                current.startingFitnessValue ?: return
            }
        val fatigue =
            if (priorDayValues != null && Prefill.STARTING_FATIGUE !in touched) {
                priorDayValues.fatigue
            } else {
                current.startingFatigueValue ?: return
            }
        val workoutLoads = current.workoutLoads
        fitnessProjectionJob =
            scope.launch {
                if (delayMillis > 0) delay(delayMillis)
                val projection =
                    withContext(compute) {
                        currentCoroutineContext().ensureActive()
                        val dailyLoads =
                            workoutLoads.entries
                                .groupBy { it.key.date }
                                .mapValues { (_, entries) -> entries.sumOf { it.value.load } }
                        FitnessProjection.project(
                            plan.spec.startDate,
                            plan.spec.endDate,
                            anchorDate,
                            fitness,
                            fatigue,
                            dailyLoads,
                        )
                    }
                if (
                    version != fitnessVersion ||
                    previewVersion != inputVersion ||
                    athleteId != session.selectedAthleteId.value ||
                    plan !== state.value.preview
                ) {
                    return@launch
                }
                mutableState.update { it.copy(fitnessProjection = projection) }
            }
    }

    /** Whether [form] is a Race form whose fields read, so a preview of it will build. */
    private fun raceFormReads(form: GeneratorState): Boolean =
        form.today != null &&
            form.planType == PlanType.RACE &&
            GeneratorRequest.read(form, loaded).let { (request, read) -> request != null && read.isEmpty() }

    /**
     * Validates the form on [compute] and, when valid, generates the preview and its checks there too, a blank ceiling
     * at the default the last input change is computing. Unparseable text fields, missing ones such as the race date
     * and the validator's errors land in [GeneratorState.fieldErrors] by `FIELD_` name, so with no Preview button the
     * form still says what keeps the preview from building. A blank plan name is reported there too, but builds the
     * preview: the name does not shape the plan, it only blocks writing it ([GeneratorState.canWrite]). Waits for the
     * first load, which schedules a preview of its own, and builds none while a load is replacing the inputs or after
     * one failed to. Sends no request (AC 81).
     */
    private suspend fun buildPreview() {
        val form = state.value
        val athleteId = session.selectedAthleteId.value
        val version = inputVersion
        val day = form.today
        if (day == null || !inputsCurrent) {
            // A load still reading the inputs schedules the preview the note waits for.
            if (!loadRunning) mutableState.update { it.copy(planReadiness = null) }
            return
        }
        val (request, read) = GeneratorRequest.read(form, loaded)
        val nameErrors = nameErrors(form.name)
        if (request == null || read.isNotEmpty()) {
            mutableState.update {
                it.copy(
                    fieldErrors = read + nameErrors,
                    validation = null,
                    preview = null,
                    warning = null,
                    checks = emptyList(),
                    workoutLoads = emptyMap(),
                    fitnessProjection = emptyList(),
                    loadCalibration = null,
                    planReadiness = null,
                )
            }
            return
        }
        defaultJob?.join()
        // The form or the athlete changed while the default was computed: this preview no longer matches them.
        if (version != inputVersion || athleteId != session.selectedAthleteId.value) return
        val default = state.value.defaultCeiling
        val outcome =
            withContext(compute) {
                val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = request.volumeCeiling ?: default))
                val plan =
                    (validation as? PlanValidation.Ok)?.let {
                        PlanGenerator.generate(it.spec).also { onPlanGenerated() }
                    }
                // The safe-build notice names the safe-ramp peak, which the default may stop short of (NewTerritory).
                val warning = plan?.let { PlanRequestValidator.safeBuildWarning(it, PlanGenerator.safeRampPeak(it.spec)) }
                val context = currentCoroutineContext()
                val calibration: com.runningcoach.domain.TrainingLoadCalibration?
                val workoutLoads: Map<com.runningcoach.domain.PlannedWorkout, com.runningcoach.domain.WorkoutLoadEstimate>
                if (plan == null) {
                    calibration = null
                    workoutLoads = emptyMap()
                } else {
                    val thresholdPaceSecPerMi = Vdot.zones(plan.spec.anchorVdot).t.midSecPerMi
                    val calibrated = TrainingLoad.calibrate(form.recentRuns, thresholdPaceSecPerMi)
                    val loads = linkedMapOf<com.runningcoach.domain.PlannedWorkout, com.runningcoach.domain.WorkoutLoadEstimate>()
                    plan.workouts.forEach { workout ->
                        context.ensureActive()
                        loads[workout] = TrainingLoad.estimate(workout.steps, thresholdPaceSecPerMi, calibrated.scale)
                    }
                    calibration = calibrated
                    workoutLoads = loads
                }
                context.ensureActive()
                PreviewOutcome(
                    validation,
                    plan,
                    warning,
                    plan?.let { checkRows(it, warning, day) }.orEmpty(),
                    workoutLoads,
                    calibration,
                )
            }
        // The form or the athlete changed while generating: this preview no longer matches them.
        if (version != inputVersion || athleteId != session.selectedAthleteId.value) return
        val fieldErrors = (outcome.validation as? PlanValidation.Invalid)?.errors.orEmpty().associate { it.field to it.message }
        mutableState.update {
            it.copy(
                fieldErrors = fieldErrors + nameErrors,
                validation = outcome.validation,
                preview = outcome.plan,
                warning = outcome.warning,
                checks = outcome.checks,
                workoutLoads = outcome.workoutLoads,
                fitnessProjection = emptyList(),
                loadCalibration = outcome.calibration,
                planReadiness = it.planReadiness.takeIf { outcome.plan?.spec?.goal is PlanGoal.Race },
                selectedWeek = outcome.plan?.let { plan -> it.selectedWeek.coerceAtMost(plan.spec.weeks - 1) } ?: it.selectedWeek,
            )
        }
        if (outcome.plan != null) scheduleFitnessProjection()
        // The plan's fit to its race, judged once the preview shows: its variants are searched on [compute], cancelled
        // with this preview by the next input change, a blank ceiling left blank so each variant takes its own default.
        val plan = outcome.plan?.takeIf { it.spec.goal is PlanGoal.Race } ?: return
        val readiness = withContext(compute) { PlanReadiness.assess(request, plan) }
        if (version != inputVersion || athleteId != session.selectedAthleteId.value) return
        mutableState.update { it.copy(planReadiness = readiness?.let(PlanReadinessState::Assessed)) }
    }

    /** The plan-name field's error for [name]: "Enter a plan name." while it is blank. */
    private fun nameErrors(name: String): Map<String, String> =
        if (name.isBlank()) mapOf(FIELD_NAME to NAME_MISSING_MESSAGE) else emptyMap()

    /**
     * [form] with the plan name's error for its name as it stands, as a name a load or edit just filled in is prefilled
     * and shows its stale blank-name error until the next preview otherwise.
     */
    private fun withNameErrors(form: GeneratorState): GeneratorState =
        form.copy(fieldErrors = form.fieldErrors - FIELD_NAME + nameErrors(form.name))

    /** Selects the preview week the peek shows (SPEC AC 115). */
    override fun selectWeek(index: Int) = mutableState.update { it.copy(selectedWeek = index) }

    /** A preview's result: the validation, the plan when valid, its warning and its checks. */
    private class PreviewOutcome(
        val validation: PlanValidation,
        val plan: GeneratedPlan?,
        val warning: SafeBuildWarning?,
        val checks: List<CheckRow>,
        val workoutLoads: Map<com.runningcoach.domain.PlannedWorkout, com.runningcoach.domain.WorkoutLoadEstimate>,
        val calibration: com.runningcoach.domain.TrainingLoadCalibration?,
    )

    /** Writes the preview to the owner's library only; every field's error shows from now on. */
    override fun createOnly(): Job = submit(CreateMode.CREATE_ONLY)

    /**
     * Writes the preview and applies it; an applied plan first raises [GeneratorState.replacePrompt] (AC 89). Every
     * field's error shows from now on.
     */
    override fun createAndApply(): Job = submit(CreateMode.CREATE_AND_APPLY)

    /**
     * Pressing Create: the form shows every error ([FormErrors.submit]), then the preview is written in [mode]; with no
     * preview, as while a field has an error, nothing is written.
     */
    private fun submit(mode: CreateMode): Job {
        mutableState.update { it.copy(formErrors = it.formErrors.submit()) }
        return trackWrite { write(mode) }
    }

    /**
     * Accepts replacing the applied plan and runs "Create and apply" again for the plan the prompt was raised for; does
     * nothing when that prompt belongs to an athlete no longer selected, or the inputs changed since.
     */
    fun confirmReplace(): Job = trackWrite { planWrite.confirm(::draftIsCurrent) }

    /** Dismisses the replace prompt without sending any request (AC 90). */
    fun declineReplace() = planWrite.decline()

    private fun trackWrite(start: () -> Job): Job {
        pendingWrites.update { it + 1 }
        try {
            return start().also { job -> job.invokeOnCompletion { pendingWrites.update { it - 1 } } }
        } catch (e: Exception) {
            pendingWrites.update { it - 1 }
            throw e
        }
    }

    /**
     * Writes the preview in [mode] for the athlete selected now, whatever is selected by the time the write runs. The outcome is shown
     * only under that athlete (kept for later while another is selected); a replace prompt is dropped when the form or
     * the athlete changed meanwhile.
     */
    private fun write(mode: CreateMode): Job {
        val currentPlan = state.value.preview ?: return completedJob()
        // The plan name names the folder written; the preview builds without one, the write does not.
        if (currentPlan.spec.name.isBlank()) {
            mutableState.update { it.copy(fieldErrors = it.fieldErrors + nameErrors(currentPlan.spec.name)) }
            return completedJob()
        }
        val athleteId = session.selectedAthleteId.value
        val version = inputVersion
        val current = state.value
        // A prompt wrote nothing; it is only valid for the exact inputs and athlete still on screen.
        val draft =
            Draft(
                currentPlan,
                mode,
                version,
                session.selectionEpoch,
                current.startingFitness,
                current.startingFatigue,
                folderStartingValue(current, Prefill.STARTING_FITNESS),
                folderStartingValue(current, Prefill.STARTING_FATIGUE),
            )
        return planWrite.launch(athleteId, draft) {
            draftIsCurrent(draft) && athleteId == session.selectedAthleteId.value
        }
    }

    private fun draftIsCurrent(draft: Draft): Boolean {
        val current = state.value
        return draft.inputVersion == inputVersion &&
            draft.startingFitnessText == current.startingFitness &&
            draft.startingFatigueText == current.startingFatigue &&
            draft.startingFitness == folderStartingValue(current, Prefill.STARTING_FITNESS) &&
            draft.startingFatigue == folderStartingValue(current, Prefill.STARTING_FATIGUE)
    }

    private fun folderStartingValue(
        form: GeneratorState,
        field: Prefill,
    ): Double? {
        val source =
            when (field) {
                Prefill.STARTING_FITNESS -> form.startingFitnessSource
                Prefill.STARTING_FATIGUE -> form.startingFatigueSource
                else -> return null
            }
        val value =
            when (field) {
                Prefill.STARTING_FITNESS -> form.startingFitnessValue
                Prefill.STARTING_FATIGUE -> form.startingFatigueValue
                else -> return null
            }
        val wellnessUnavailable =
            source == FitnessStartSource.UNAVAILABLE || source == FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE
        return value.takeUnless { field in form.prefilled && wellnessUnavailable }
    }

    /** Shows [outcome] when its athlete is selected, else keeps it until that athlete is selected again. */
    private fun deliver(outcome: WriteOutcome) {
        if (outcome.athleteId != session.selectedAthleteId.value) {
            unseenWrites[outcome.athleteId] = outcome
            return
        }
        shownWrite = outcome
        mutableState.update { it.copy(result = outcome.result, replaced = outcome.replaced, error = outcome.error) }
    }

    /**
     * Applies an input change; any preview no longer matches the inputs, so it is dropped, and so is the default
     * ceiling unless [keepDefault] (a ceiling or plan-name edit, which the default does not depend on). A dropped
     * default is computed again for the new inputs, cancelling the computation for the old ones, and a new preview is
     * scheduled. A plan that now runs past the calendar the last load read reads it again (SPEC AC 24).
     */
    private fun edit(
        keepDefault: Boolean = false,
        reloadForRange: Boolean = true,
        transform: (GeneratorState) -> GeneratorState,
    ) {
        inputVersion++
        cancelFitnessProjection()
        shownWrite = null
        mutableState.update {
            val next = withNameErrors(GeneratorDefaults.refresh(transform(it), loaded, touched))
            next.copy(
                preview = null,
                validation = null,
                warning = null,
                checks = emptyList(),
                workoutLoads = emptyMap(),
                fitnessProjection = emptyList(),
                loadCalibration = null,
                planReadiness = null,
                result = null,
                renamedTo = null,
                defaultCeiling = next.defaultCeiling.takeIf { keepDefault },
            )
        }
        if (!keepDefault) refreshDefaultCeiling()
        schedulePreview()
        // An in-flight load checks the new range when it lands.
        if (reloadForRange && inputsCurrent && readsPastLoadedRanges(state.value)) load()
    }

    /** An edit to the prefilled [field], which loads and edits then leave as set, no longer prefilled (SPEC AC 189). */
    private fun touch(
        field: Prefill,
        keepDefault: Boolean = false,
        transform: (GeneratorState) -> GeneratorState,
    ) {
        touched += field
        edit(keepDefault) { transform(it).withPrefilled(field, false) }
    }

    /** Whether [form] needs calendar events or wellness beyond the most recent load's respective read bounds. */
    private fun readsPastLoadedRanges(form: GeneratorState): Boolean {
        val through = loaded.eventsThrough ?: return false
        val day = loaded.today ?: return false
        val start = form.startDate ?: PlanRequestValidator.defaultStartDate(day)
        val fitnessThrough = if (start > day) start.minus(1, DateTimeUnit.DAY) else day
        val wellnessThrough = loaded.wellnessThrough ?: through
        return GeneratorRequest.lastDay(form, day)?.let { it > through } == true || fitnessThrough > wellnessThrough
    }

    /**
     * The names of the owner's folders, where every athlete's plans are written, so a default plan name avoids them; none
     * when they cannot be read, as the write checks the name again.
     */
    private suspend fun readFolderNames(): List<FolderSnapshot>? =
        try {
            session.ownerFolders()
        } catch (e: IntervalsApiException) {
            null
        }

    /**
     * Adds the owner's folder [names], as [read] for the latest load, to those the default plan name avoids. An untouched
     * default name they now take is numbered anew, rebuilding the preview with it as a name edit does. Unread, nothing is
     * claimed free: Create's folder check refuses a name the library has ([CreateResult.FolderExists]).
     */
    private fun takeNames(
        read: Deferred<List<FolderSnapshot>?>,
        folders: List<FolderSnapshot>,
    ) {
        if (folderNames !== read) return
        loaded = loaded.copy(takenNames = loaded.takenNames + folders.map { it.name })
        if (GeneratorDefaults.withDefaultName(state.value, touched, loaded).name != state.value.name) edit(keepDefault = true) { it }
    }

    /**
     * After a write for [athleteId] that left its name taken in the owner's library, a partial folder or one already
     * there, an untouched default plan name still selected is numbered anew ("… (2)"), so Create can write again at once
     * (QA-8, DESIGN "Forms"). The preview rebuilds with it as a name edit does, and the write's outcome stays on screen,
     * with the name it now has ([GeneratorState.renamedTo]).
     */
    private fun renumberAfterFailure(athleteId: String) {
        if (athleteId != session.selectedAthleteId.value) return
        val name = GeneratorDefaults.withDefaultName(state.value, touched, loaded).name
        if (name == state.value.name) return
        val shown = shownWrite
        edit(keepDefault = true) { it }
        shown?.let(::deliver)
        mutableState.update { it.copy(renamedTo = name) }
    }

    /** The selected athlete's profile, or null when it cannot be read: their weekday availability is then missing (AC 57). */
    private suspend fun readAthlete(): AthleteDto? =
        try {
            session.analysisAthlete()
        } catch (e: IntervalsApiException) {
            null
        }

    /** The ceiling text for [method]: the draft typed for its unit, else the stored value, else blank for the default. */
    private fun ceilingFor(
        athleteId: String,
        method: MethodId,
        stored: AthleteSettings,
        applied: com.runningcoach.data.PlanRecord?,
    ): String {
        val unit = methodFor(method).volumeUnit
        ceilingDrafts[athleteId to unit]?.let { return it.input }
        if (applied?.external == false && applied.hasCeilingSetting(unit)) {
            return applied.ceiling(unit)?.let(::formatDecimal).orEmpty()
        }
        return stored.ceiling(unit)?.let(::formatDecimal).orEmpty()
    }

    /** The stored preferences; an unreadable preferences file fails the load. */
    private suspend fun readPrefs(
        athleteId: String,
        folderId: Long?,
    ): AppPreferences =
        session.verificationPreferences.preferencesIo("read") {
            it.loadScoped(preferenceReadResources(athleteId, session.analysisOwnerId, folderId))
        }

    /** Stores [transform] of [athleteId]'s settings; false after reporting why the preferences file could not be written. */
    private suspend fun updateSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): Boolean {
        val saved =
            try {
                session.verificationPreferences.preferencesIo("use") {
                    it
                        .updateScoped(
                            setOf(PreferenceResources.athlete(athleteId)),
                        ) { prefs -> prefs.withAthlete(athleteId, transform) }
                        .settings(athleteId)
                }
            } catch (e: PreferencesException) {
                mutableState.update { it.copy(error = e.message) }
                return false
            }
        if (athleteId == session.selectedAthleteId.value) {
            loaded = loaded.copy(settings = saved)
            mutableState.update { it.copy(hardEffortIds = saved.hardEffortActivityIds) }
        }
        return true
    }

    companion object {
        const val FIELD_NAME = GeneratorFields.NAME
        const val FIELD_CURRENT_VOLUME = GeneratorFields.CURRENT_VOLUME
        const val FIELD_GOAL_TIME = GeneratorFields.GOAL_TIME

        /** How long a ceiling edit waits before it is saved, so a burst of keystrokes is saved once. */
        const val CEILING_SAVE_DELAY_MS = 300L

        /** How long the preview waits after an input change, so a burst of keystrokes previews once (SPEC AC 114). */
        const val AUTO_PREVIEW_DELAY_MS = 400L

        /** Shown under the volume fields when the calendar could not be read. */
        const val CALENDAR_UNREAD_NOTE =
            "Your intervals.icu calendar could not be read, so sick, holiday and injury days are not taken into account."

        private const val NAME_MISSING_MESSAGE = "Enter a plan name."
        private const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for anything it already created."
    }
}
