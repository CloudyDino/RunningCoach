package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.Availability
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MAX_GOAL_TIME_SEC
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanNotes
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.ReadinessNote
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.domain.parseRaceTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** A volume as the user typed it, in a display unit of [perUnit] metres or seconds. */
data class TypedVolume(
    val text: String,
    val perUnit: Double,
)

/**
 * A volume field as the user left it: [text] in the method's unit (metres for Daniels, seconds for Singles), blank for
 * the app's value, and [typed] the same value as the user typed it in a display unit.
 */
data class VolumeInput(
    val text: String = "",
    val typed: TypedVolume? = null,
) {
    /** [text] as a positive finite number, or null. */
    val number: Double? get() = positiveOrNull(text)

    /** The value in a display unit of [perUnit] metres or seconds: as typed in that unit, else converted ([entryText]). */
    fun display(perUnit: Double): String =
        typed?.takeIf { it.perUnit == perUnit }?.text
            ?: text.trim().toDoubleOrNull()?.let { entryText(it, perUnit) }
            ?: text

    companion object {
        /** [text] typed in a display unit of [perUnit] metres or seconds; text that is no number is kept as is. */
        fun typed(
            text: String,
            perUnit: Double,
        ): VolumeInput = VolumeInput(text.trim().toDoubleOrNull()?.let { formatDecimal(it * perUnit) } ?: text, TypedVolume(text, perUnit))
    }
}

/** [value] (metres or seconds) as a volume field takes it in a display unit of [perUnit]: a number, one decimal at most. */
fun entryText(
    value: Double,
    perUnit: Double,
): String = formatOneDecimal(value / perUnit).removeSuffix(".0")

/** Why [text] is no goal time (`parseGoalTime`), or null when it is one or is blank, which means no goal (SPEC AC 83). */
internal fun goalTimeError(text: String): String? =
    when {
        text.isBlank() -> null
        parseRaceTime(text) == null -> "Enter the goal time as h:mm:ss or m:ss."
        parseGoalTime(text) == null -> "Enter a goal time of at most ${formatDuration(MAX_GOAL_TIME_SEC.toLong())}."
        else -> null
    }

/**
 * The generator form for the selected athlete. [raceDate] is null until chosen, and so is [startDate] until a load
 * fills in the default; [goalTime] is an optional `h:mm:ss` or `m:ss` race goal. A blank [ceiling] stands for
 * [defaultCeiling], the default for the inputs as they stand once computed (null while they change); a blank
 * [currentVolume] stands for [computedCurrentVolume], the method's current volume from history (null without one,
 * or before a load). Neither default is ever written into its field. [warning] is the preview's
 * safe-build notice and [checks] its Checks card; [selectedWeek] is the week the preview peeks at.
 * [calendarNote] says when calendar events could not be read. [recentRuns] are the lookback's runs, newest first, as
 * of [today], the last load's date (null until a load completes). [limitedWeekdays] are the LIMITED weekdays with their
 * caps in seconds (null: none) (AC 60), and [readinessNote] is a Race plan's non-blocking readiness note (AC 159–161).
 * [prefillHelp] says where each field a load or edit prefilled came from ([GeneratorDefaults]), until the user sets it:
 * the run pattern from intervals.icu weekday availability or recent runs (SPEC AC 54, 57), the calendar's race fields
 * (AC 152), why Post-race recovery was preselected (AC 129), and what the goal was predicted from (AC 167–175, 217).
 *
 * [planType] picks the plan's fields (SPEC AC 104–109): a Base plan's [baseWeeks] (blank for the default), a Race or
 * Base plan's [downWeekEvery] (null: Off), and a Post-race plan's race run [postRaceDistanceM] and race day
 * [postRaceDate]; switching keeps every other type's fields. [raceDayNote] says that an away span covers race day
 * (AC 26, 27, 211), and [handOff] offers the plan after a recovery that is ending (AC 130).
 *
 * [fieldErrors] holds every field's error as the form stands; the form shows only [shownErrors]: those of the fields the
 * user has left ([visited]), and all of them once they have pressed Create ([submitted]) (DESIGN "Forms").
 *
 * [replaced] is the applied plan the shown [result] was written in the place of, as the confirmed replace prompt named
 * it (null: it replaced none), for the receipt.
 */
data class GeneratorState(
    val loading: Boolean = false,
    val error: String? = null,
    val method: MethodId = MethodId.DANIELS,
    val name: String = "",
    val raceDate: LocalDate? = null,
    val raceDistanceM: Double = FIVE_K_M,
    val startDate: LocalDate? = null,
    val runsPerWeek: Int = 5,
    val goalTime: String = "",
    val unavailableDays: Set<DayOfWeek> = emptySet(),
    val longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    val ceiling: VolumeInput = VolumeInput(),
    val currentVolume: VolumeInput = VolumeInput(),
    val computedCurrentVolume: Double? = null,
    val defaultCeiling: Double? = null,
    val hardEffortIds: Set<String> = emptySet(),
    val candidates: List<AnchorCandidate> = emptyList(),
    val recentRuns: List<RunActivity> = emptyList(),
    val today: LocalDate? = null,
    val selectedAnchor: AnchorCandidate? = null,
    val validation: PlanValidation? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val preview: GeneratedPlan? = null,
    val warning: SafeBuildWarning? = null,
    val checks: List<CheckRow> = emptyList(),
    val selectedWeek: Int = 0,
    val calendarNote: String? = null,
    val replacePrompt: ReplaceInfo? = null,
    val result: CreateResult? = null,
    val replaced: ReplaceInfo? = null,
    val writing: Boolean = false,
    val planType: PlanType = PlanType.RACE,
    val baseWeeks: String = "",
    val downWeekEvery: Int? = methodFor(MethodId.DANIELS).defaultDownWeekEvery,
    val postRaceDistanceM: Double = FIVE_K_M,
    val postRaceDate: LocalDate? = null,
    val raceDayNote: String? = null,
    val handOff: HandOffNotice? = null,
    val readinessNote: ReadinessNote? = null,
    val prefillHelp: Map<Prefill, String> = emptyMap(),
    val visited: Set<String> = emptySet(),
    val submitted: Boolean = false,
) {
    /** The errors the form shows: none before the user has left a field or pressed Create (DESIGN "Forms"). */
    val shownErrors: Map<String, String> get() = if (submitted) fieldErrors else fieldErrors.filterKeys { it in visited }

    /** The ceiling text in the method's unit. */
    val ceilingInput: String get() = ceiling.text

    /** The current volume the plan builds from: the typed one, or the computed one while the field is blank. */
    val currentVolumeValue: Double? get() = if (currentVolume.text.isBlank()) computedCurrentVolume else currentVolume.number

    /**
     * Whether "Create only" and "Create and apply" are enabled: a preview to write, a plan name to write it under, no
     * write running and no load reading the inputs again. The name only labels the plan, so a blank one blocks these
     * and not the preview.
     */
    val canWrite: Boolean get() = preview != null && name.isNotBlank() && !writing && !loading

    /**
     * The hard-efforts list collapsed (SPEC AC 113): the runs of the last [GeneratorHolder.HARD_EFFORT_RECENT_WEEKS]
     * weeks plus older ones that look hard ([AnchorSelector.looksHard] against the selected anchor); every run before
     * the first load. Worked out once for this state.
     */
    val hardEffortRows: HardEffortRows by lazy {
        val day = today ?: return@lazy HardEffortRows(recentRuns, 0)
        val from = day.minusWeeks(GeneratorHolder.HARD_EFFORT_RECENT_WEEKS)
        val shown =
            recentRuns.filter { run ->
                run.startDateLocal.toLocalDate() >= from || AnchorSelector.looksHard(run, hardEffortIds, selectedAnchor)
            }
        HardEffortRows(shown, recentRuns.size - shown.size)
    }
}

/**
 * The plan after a Post-race plan's recovery, whose [lastRecoveryDay] is near (SPEC AC 130): it starts on [startDate],
 * with that plan's [method], and Base building builds to its [vRace], in that method's unit (null: none recorded).
 */
data class HandOffNotice(
    val lastRecoveryDay: LocalDate,
    val startDate: LocalDate,
    val vRace: Double?,
    val method: MethodId,
)

/** The hard-efforts list's rows when collapsed, [shown], and how many runs that leaves out, [hidden]. */
data class HardEffortRows(
    val shown: List<RunActivity>,
    val hidden: Int,
)

/**
 * Builds a plan for the selected athlete from the form, anchors and volume ceiling. Loading and previewing only read
 * from intervals.icu (AC 81); plan validation and generation run on [compute], never on the UI thread.
 */
class GeneratorHolder(
    private val session: AthleteSession,
    private val writer: PlanWriter,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow(GeneratorState())
    val state: StateFlow<GeneratorState> = mutableState.asStateFlow()
    private val loads =
        LoadRunner(scope) { loading, error ->
            // A load never hides the shown write's error; both are listed.
            val text = listOfNotNull(error, shownWrite?.error).joinToString("\n").ifEmpty { null }
            mutableState.update { it.copy(loading = loading, error = text) }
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

    /**
     * The one computation of [GeneratorState.defaultCeiling] for the inputs as they stand; a newer one cancels it, and
     * only the latest ([defaultGeneration]) may write its result.
     */
    private var defaultJob: Job? = null
    private var defaultGeneration = 0L

    /** The preview scheduled by the last input change ([schedulePreview]); a newer change or [previewNow] cancels it. */
    private var autoPreview: Job? = null

    /** A [plan] to write in [mode], built from the inputs at [inputVersion]. */
    private class Draft(
        val plan: GeneratedPlan,
        val mode: CreateMode,
        val inputVersion: Long,
    )

    // A plan written through the replace prompt (AC 89, 90).
    private val planWrite =
        ReplaceWrite<Draft>(
            scope,
            session,
            { draft, athleteId, token -> writer.create(draft.plan, draft.mode, token != null, athleteId = athleteId, token = token) },
            { info -> mutableState.update { it.copy(replacePrompt = info) } },
            { athleteId, result, replaced ->
                if (result !is CreateResult.Busy || athleteId == session.selectedAthleteId.value) {
                    deliver(WriteOutcome(athleteId, result, null, replaced))
                }
            },
            { athleteId, failure ->
                deliver(WriteOutcome(athleteId, null, "Creating the plan stopped: ${failure.message}. $CHECK_INTERVALS_MESSAGE"))
            },
            {
                shownWrite = null
                mutableState.update { it.copy(error = null, result = null) }
            },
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

    init {
        scope.launch { session.writingFlow().collect { writing -> mutableState.update { it.copy(writing = writing) } } }
        session.onAthleteChange(scope) {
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
            load()
        }
    }

    /**
     * Reads the selected athlete's activities, run history, calendar events (from [GeneratorDefaults.eventsFrom] through
     * [GeneratorDefaults.eventsThrough]), weekday availability, stored settings and the applied plan's record into
     * [loaded], then sets the anchors, start date and ceiling (the draft, else the stored value for the method's unit,
     * else blank for the default) and applies [GeneratorDefaults] to every untouched field. Calendar events that cannot be
     * read leave the spans out, with a note. The preview and any replace prompt are dropped as the load starts, as they
     * were built from the inputs it replaces, and none is built again until a load succeeds; then the preview rebuilds on
     * its own ([schedulePreview]).
     */
    fun load(): Job {
        inputVersion++
        inputsCurrent = false
        planWrite.clear()
        autoPreview?.cancel()
        mutableState.update { it.copy(preview = null, validation = null, warning = null, checks = emptyList(), replacePrompt = null) }
        return loads.launch {
            val athleteId = session.selectedAthleteId.value
            val planDto = session.trainingPlan()
            val day = session.today(planDto)
            val prefs = readPrefs()
            val stored = prefs.settings(athleteId)
            val applied = planDto.trainingPlanId?.let { prefs.plans[it.toString()] }
            // From the Monday of the oldest lookback week, so that week is complete.
            val from = mondayOnOrBefore(day).minusWeeks(LOOKBACK_WEEKS.toLong())
            val listed = session.activities(from, day)
            val history = listed + session.activitiesBefore(from, day)
            val detailIds = listed.filter { it.race || it.id in stored.hardEffortActivityIds }.map { it.id }.toSet()
            val activities = if (detailIds.isEmpty()) listed else session.activities(from, day, detailIds)
            // Through the plan's last day as the form stands, when that is past the longest plan from the default start.
            val through = GeneratorDefaults.eventsThrough(day, GeneratorRequest.lastDay(state.value, day))
            val events =
                try {
                    session.eventsOverlapping(GeneratorDefaults.eventsFrom(day), through)
                } catch (e: IntervalsApiException) {
                    null
                }
            val weekdays = readAthlete()?.let { DtoMapping.weekdayAvailability(it, session.services.logger) }
            val inputs = LoadedInputs.of(day, stored, history, events, through, applied, weekdays)
            loaded = inputs
            val runs = activities.filter { it.type in RUN_TYPES }.sortedByDescending { it.startDateLocal }
            val candidates = candidatesFor(runs, stored, day)
            inputVersion++
            // The anchors and ceiling may have changed, so an open replace prompt for the old preview is void.
            planWrite.clear()
            mutableState.update {
                val form =
                    it.copy(
                        calendarNote = if (events == null) CALENDAR_UNREAD_NOTE else null,
                        preview = null,
                        validation = null,
                        warning = null,
                        checks = emptyList(),
                        defaultCeiling = null,
                        replacePrompt = null,
                        recentRuns = runs,
                        today = day,
                        hardEffortIds = stored.hardEffortActivityIds,
                        candidates = candidates,
                        selectedAnchor = AnchorSelector.defaultAnchor(candidates, day),
                        ceiling = VolumeInput(ceilingFor(athleteId, it.method, stored)),
                    )
                GeneratorDefaults.apply(form, inputs, touched)
            }
            // A distance picked while this load read the calendar was picked under the race it found (SPEC AC 162).
            pendingChoice?.takeIf { it.first == athleteId }?.let { (_, distanceM) ->
                storeChoice(athleteId, distanceM, inputs.upcomingRace?.id)
            }
            pendingChoice = null
            inputsCurrent = true
            refreshDefaultCeiling()
            schedulePreview()
            // The form moved past the calendar read while this load ran: read it again.
            if (readsPastEvents(state.value)) scope.launch { load() }
        }
    }

    /**
     * Switches the method. The ceiling becomes the new unit's draft or stored value, else blank for that method's
     * default (AC 74); a typed current volume is kept only while the unit stays the same. Down weeks follow the method's
     * default until the user picks one (SPEC AC 85, [GeneratorDefaults.refresh]).
     */
    fun setMethod(method: MethodId) = edit { withMethod(it, method) }

    private fun withMethod(
        form: GeneratorState,
        method: MethodId,
    ): GeneratorState {
        val sameUnit = methodFor(method).volumeUnit == methodFor(form.method).volumeUnit
        return form.copy(
            method = method,
            currentVolume = if (sameUnit) form.currentVolume else VolumeInput(),
            ceiling = VolumeInput(ceilingFor(session.selectedAthleteId.value, method, loaded.settings)),
        )
    }

    /** Picks the plan type; every other type's fields stay as they are, to show again on switching back (SPEC AC 109). */
    fun setPlanType(type: PlanType) = touch(Prefill.PLAN_TYPE) { it.copy(planType = type, handOff = null) }

    /** Picks the down-week interval, null for Off; method switches and reloads then keep it (SPEC AC 84, 85). */
    fun setDownWeeks(every: Int?) {
        leave(PlanRequestValidator.FIELD_DOWN_WEEKS)
        touch(Prefill.DOWN_WEEKS) { it.copy(downWeekEvery = every) }
    }

    /**
     * Marks [field] (a `FIELD_` key) as left by the user, so its error shows from now on (DESIGN "Forms"). Text fields
     * call this as they lose focus; pickers, steppers and toggles are left as soon as they are set.
     */
    fun leave(field: String) = mutableState.update { if (field in it.visited) it else it.copy(visited = it.visited + field) }

    /** Sets a Base plan's full weeks as typed; blank stands for [PlanRequestValidator.DEFAULT_BASE_WEEKS]. */
    fun setBaseWeeks(text: String) = edit { it.copy(baseWeeks = text) }

    /** Sets a Post-race plan's race run. */
    fun setPostRaceDistance(distanceM: Double) = edit { it.copy(postRaceDistanceM = distanceM) }

    /** Sets a Post-race plan's race day; the start date becomes the later of the day after it and tomorrow (SPEC AC 108). */
    fun setPostRaceDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_RACE_DAY)
        edit { it.copy(postRaceDate = date, startDate = dayAfter(date, it.today ?: date)) }
    }

    /**
     * Takes the [GeneratorState.handOff] after a recovery as a [type] plan, Maintenance or Base building (SPEC AC 130):
     * from its start date and with its method. Base building's target weekly volume is its V_race, kept as this
     * session's ceiling draft for that unit and never saved, so the athlete's stored ceiling stays as they set it (AC 82).
     */
    fun handOff(type: PlanType): Job {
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
    fun setName(name: String) = touch(Prefill.NAME, keepDefault = true) { it.copy(name = name) }

    fun setRaceDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_RACE_DATE)
        touch(Prefill.RACE_DATE) { it.copy(raceDate = date) }
    }

    /**
     * Picks the race distance and stores it as the selected athlete's choice, with the upcoming calendar race's id at
     * this moment (SPEC AC 162), so later loads keep it until another calendar race appears (AC 149). While a load is
     * reading the calendar, that race is not known yet: the load stores the choice once it is.
     */
    fun setRaceDistance(distanceM: Double): Job {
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
    fun setStartDate(date: LocalDate) {
        leave(PlanRequestValidator.FIELD_START_DATE)
        edit { it.copy(startDate = date) }
    }

    fun setRunsPerWeek(runs: Int) = setRunPattern { it.copy(runsPerWeek = runs) }

    /**
     * Sets the goal as typed: blank text clears it, so the plan has no goal; either way no later change re-prefills it
     * for this athlete this session (SPEC AC 172, 173, 177).
     */
    fun setGoalTime(text: String) {
        goalDrafts[session.selectedAthleteId.value] = text
        touch(Prefill.GOAL) { it.copy(goalTime = text) }
    }

    /** Makes [day] available or unavailable; a limited day becomes unavailable, and available again with no limit (SPEC AC 59). */
    fun toggleUnavailableDay(day: DayOfWeek) =
        setRunPattern {
            it.copy(
                unavailableDays = if (day in it.unavailableDays) it.unavailableDays - day else it.unavailableDays + day,
                limitedWeekdays = it.limitedWeekdays - day,
            )
        }

    /** Sets the long-run day; a limited weekday chosen for it loses its limit (SPEC AC 59). */
    fun setLongRunDay(day: DayOfWeek) = setRunPattern { it.copy(longRunDay = day, limitedWeekdays = it.limitedWeekdays - day) }

    /** An edit to the run pattern, whose runs per week, days and long-run day are checked together, so all are left. */
    private fun setRunPattern(transform: (GeneratorState) -> GeneratorState) {
        leave(PlanRequestValidator.FIELD_RUNS_PER_WEEK)
        leave(PlanRequestValidator.FIELD_LONG_RUN_DAY)
        touch(Prefill.RUN_PATTERN, transform = transform)
    }

    fun selectAnchor(anchor: AnchorCandidate) = edit { it.copy(selectedAnchor = anchor) }

    /** Whether the start-date picker offers [date]: today or later (SPEC AC 96); any date before the first load. */
    fun startSelectable(date: LocalDate): Boolean = state.value.today?.let { date >= it } ?: true

    /**
     * Whether the race-date picker offers [date]: after the start date (SPEC AC 96), far enough after it for the
     * shortest plan the validator takes; any date before a start date is set.
     */
    fun raceSelectable(date: LocalDate): Boolean =
        state.value.startDate?.let { date > it && PlanRequestValidator.planWeeks(it, date) >= PlanRequestValidator.PLAN_WEEKS.first }
            ?: true

    /** Whether the race-result picker offers [date]: today or earlier (SPEC AC 97); any date before the first load. */
    fun manualRaceSelectable(date: LocalDate): Boolean = state.value.today?.let { date <= it } ?: true

    /**
     * Sets the ceiling text and, when it is a positive number, stores it for the selected athlete in the method's unit
     * (AC 82); other athletes keep their own. Blank text removes the stored value, so the default applies everywhere
     * (AC 70); other text is kept unsaved. Saves wait [CEILING_SAVE_DELAY_MS] and run one at a time, and a save
     * superseded by a later edit is skipped, so typing writes the file once and the last edit always wins (AC 71).
     */
    fun setCeiling(input: String): Job = setCeilingTo(VolumeInput(input))

    /**
     * Sets the ceiling from [text] typed in a display unit of [perUnit] metres (distance plans) or seconds (time plans):
     * a number is converted and saved as [setCeiling] does; the text is kept as typed for [GeneratorState.ceilingText].
     */
    fun setCeilingIn(
        text: String,
        perUnit: Double,
    ): Job = setCeilingTo(VolumeInput.typed(text, perUnit))

    private fun setCeilingTo(ceiling: VolumeInput): Job {
        edit(keepDefault = true) { it.copy(ceiling = ceiling) }
        val input = ceiling.text
        val athleteId = session.selectedAthleteId.value
        val unit = methodFor(state.value.method).volumeUnit
        val editId = ++ceilingEdits
        ceilingDrafts[athleteId to unit] = CeilingDraft(input, editId)
        val value = ceiling.number
        if (value == null && input.isNotBlank()) return completedJob()
        return scope.launch {
            delay(CEILING_SAVE_DELAY_MS)
            ceilingSaves.withLock {
                if (ceilingDrafts[athleteId to unit]?.editId != editId) return@launch
                updateSettings(athleteId) {
                    when (unit) {
                        VolumeUnit.DISTANCE_M -> it.copy(volumeCeilingMeters = value)
                        VolumeUnit.TIME_SEC -> it.copy(volumeCeilingSeconds = value)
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
    fun setCurrentVolumeIn(
        text: String,
        perUnit: Double,
    ) = edit { it.copy(currentVolume = if (text.isBlank()) VolumeInput() else VolumeInput.typed(text, perUnit)) }

    /** Marks or unmarks run [activityId] as a hard effort for the selected athlete, then reloads the anchors. */
    fun toggleHardEffort(activityId: String): Job {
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
    fun addManualRace(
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
            val day = state.value.today ?: return@launch
            val candidates = candidatesFor(state.value.recentRuns, loaded.settings, day)
            val anchor = state.value.selectedAnchor ?: AnchorSelector.defaultAnchor(candidates, day)
            // A first anchor is an input change: the preview is stale and the default ceiling can now be computed.
            if (anchor != state.value.selectedAnchor) {
                edit { it.copy(candidates = candidates, selectedAnchor = anchor) }
            } else {
                mutableState.update { it.copy(candidates = candidates) }
            }
        }
    }

    /**
     * Builds the preview now rather than after [AUTO_PREVIEW_DELAY_MS]: the same preview an input change schedules,
     * cancelling that one. For tests that do not wait out the delay.
     */
    internal fun previewNow(): Job {
        autoPreview?.cancel()
        return scope.launch { buildPreview() }
    }

    /**
     * Previews [AUTO_PREVIEW_DELAY_MS] after an input change, cancelling the preview the change before scheduled, so a
     * burst of edits previews once (SPEC AC 114).
     */
    private fun schedulePreview() {
        autoPreview?.cancel()
        autoPreview =
            scope.launch {
                delay(AUTO_PREVIEW_DELAY_MS)
                buildPreview()
            }
    }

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
        val day = form.today ?: return
        if (!inputsCurrent) return
        val (request, read) = GeneratorRequest.read(form, loaded)
        val nameErrors = nameErrors(form.name)
        if (request == null || read.isNotEmpty()) {
            mutableState.update {
                it.copy(fieldErrors = read + nameErrors, validation = null, preview = null, warning = null, checks = emptyList())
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
                val plan = (validation as? PlanValidation.Ok)?.let { PlanGenerator.generate(it.spec) }
                // The default is the plan's safe-ramp peak, so the warning and the help text name the same peak.
                val warning = if (plan != null && default != null) PlanRequestValidator.safeBuildWarning(plan, default) else null
                PreviewOutcome(validation, plan, warning, plan?.let { checkRows(it, warning, day) }.orEmpty())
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
                selectedWeek = outcome.plan?.let { plan -> it.selectedWeek.coerceAtMost(plan.spec.weeks - 1) } ?: it.selectedWeek,
            )
        }
    }

    /** The plan-name field's error for [name]: "Enter a plan name." while it is blank. */
    private fun nameErrors(name: String): Map<String, String> =
        if (name.isBlank()) mapOf(FIELD_NAME to NAME_MISSING_MESSAGE) else emptyMap()

    /** Selects the preview week the peek shows (SPEC AC 115). */
    fun selectWeek(index: Int) = mutableState.update { it.copy(selectedWeek = index) }

    /** A preview's result: the validation, the plan when valid, its warning and its checks. */
    private class PreviewOutcome(
        val validation: PlanValidation,
        val plan: GeneratedPlan?,
        val warning: SafeBuildWarning?,
        val checks: List<CheckRow>,
    )

    /** Writes the preview to the owner's library only; every field's error shows from now on. */
    fun createOnly(): Job = submit(CreateMode.CREATE_ONLY)

    /**
     * Writes the preview and applies it; an applied plan first raises [GeneratorState.replacePrompt] (AC 89). Every
     * field's error shows from now on.
     */
    fun createAndApply(): Job = submit(CreateMode.CREATE_AND_APPLY)

    /** Pressing Create: the form shows every error ([GeneratorState.submitted]), then the preview is written in [mode]. */
    private fun submit(mode: CreateMode): Job {
        mutableState.update { it.copy(submitted = true) }
        return write(mode)
    }

    /**
     * Accepts replacing the applied plan and runs "Create and apply" again for the plan the prompt was raised for; does
     * nothing when that prompt belongs to an athlete no longer selected, or the inputs changed since.
     */
    fun confirmReplace(): Job = planWrite.confirm { it.inputVersion == inputVersion }

    /** Dismisses the replace prompt without sending any request (AC 90). */
    fun declineReplace() = planWrite.decline()

    /**
     * Writes [plan] for the athlete selected now, whatever is selected by the time the write runs. The outcome is shown
     * only under that athlete (kept for later while another is selected); a replace prompt is dropped when the form or
     * the athlete changed meanwhile.
     */
    private fun write(
        mode: CreateMode,
        plan: GeneratedPlan? = state.value.preview,
    ): Job {
        val currentPlan = plan ?: return completedJob()
        // The plan name names the folder written; the preview builds without one, the write does not.
        if (currentPlan.spec.name.isBlank()) {
            mutableState.update { it.copy(fieldErrors = it.fieldErrors + nameErrors(currentPlan.spec.name)) }
            return completedJob()
        }
        val athleteId = session.selectedAthleteId.value
        val version = inputVersion
        // A prompt wrote nothing; it is only valid for the exact inputs and athlete still on screen.
        return planWrite.launch(athleteId, Draft(currentPlan, mode, version)) {
            version == inputVersion && athleteId == session.selectedAthleteId.value
        }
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
        transform: (GeneratorState) -> GeneratorState,
    ) {
        inputVersion++
        shownWrite = null
        mutableState.update {
            val next = GeneratorDefaults.refresh(transform(it), loaded, touched)
            next.copy(
                preview = null,
                validation = null,
                warning = null,
                checks = emptyList(),
                result = null,
                defaultCeiling = next.defaultCeiling.takeIf { keepDefault },
            )
        }
        if (!keepDefault) refreshDefaultCeiling()
        schedulePreview()
        // A load in flight checks once it lands.
        if (inputsCurrent && readsPastEvents(state.value)) load()
    }

    /** An edit to the prefilled [field], which loads and edits then leave as set, its help line gone (SPEC AC 189). */
    private fun touch(
        field: Prefill,
        keepDefault: Boolean = false,
        transform: (GeneratorState) -> GeneratorState,
    ) {
        touched += field
        edit(keepDefault) { transform(it).withHelp(field, null) }
    }

    /** Whether [form]'s plan runs past the last day the last load read calendar events through (SPEC AC 24). */
    private fun readsPastEvents(form: GeneratorState): Boolean {
        val through = loaded.eventsThrough ?: return false
        val day = loaded.today ?: return false
        return GeneratorRequest.lastDay(form, day)?.let { it > through } == true
    }

    /** The selected athlete's profile, or null when it cannot be read: their weekday availability is then missing (AC 57). */
    private suspend fun readAthlete(): AthleteDto? =
        try {
            session.athlete()
        } catch (e: IntervalsApiException) {
            null
        }

    private fun candidatesFor(
        runs: List<RunActivity>,
        stored: AthleteSettings,
        day: LocalDate,
    ): List<AnchorCandidate> =
        AnchorSelector.candidates(runs, stored.hardEffortActivityIds, stored.manualRaceResults.map(DtoMapping::manualRace), day)

    /** The ceiling text for [method]: the draft typed for its unit, else the stored value, else blank for the default. */
    private fun ceilingFor(
        athleteId: String,
        method: MethodId,
        stored: AthleteSettings,
    ): String {
        val unit = methodFor(method).volumeUnit
        ceilingDrafts[athleteId to unit]?.let { return it.input }
        val storedValue =
            when (unit) {
                VolumeUnit.DISTANCE_M -> stored.volumeCeilingMeters
                VolumeUnit.TIME_SEC -> stored.volumeCeilingSeconds
            }
        return storedValue?.let(::formatDecimal).orEmpty()
    }

    /** The stored preferences; an unreadable preferences file fails the load. */
    private suspend fun readPrefs(): AppPreferences = session.services.prefsIo("read") { it.load() }

    /** Stores [transform] of [athleteId]'s settings; false after reporting why the preferences file could not be written. */
    private suspend fun updateSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): Boolean {
        val saved =
            try {
                session.services.prefsIo("use") { it.updateAthlete(athleteId, transform) }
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
        /** [GeneratorState.fieldErrors] key for the plan (folder) name, which the request validator does not check. */
        const val FIELD_NAME = "name"

        /** [GeneratorState.fieldErrors] key for the current weekly volume, which the form reads before validation. */
        const val FIELD_CURRENT_VOLUME = "currentVolume"

        /** [GeneratorState.fieldErrors] key for the optional goal time, which only the plan record keeps. */
        const val FIELD_GOAL_TIME = "goalTime"

        /** How long a ceiling edit waits before it is saved, so a burst of keystrokes is saved once. */
        const val CEILING_SAVE_DELAY_MS = 300L

        /** How long the preview waits after an input change, so a burst of keystrokes previews once (SPEC AC 114). */
        const val AUTO_PREVIEW_DELAY_MS = 400L

        /** How many weeks back the hard-efforts list shows every run (SPEC AC 113). */
        const val HARD_EFFORT_RECENT_WEEKS = 6L

        /** Shown under runs per week, the available days and the long-run day while recent runs set them. */
        const val RUN_PATTERN_HELP = "From your last ${Analytics.RUN_PATTERN_WEEKS} weeks"

        /** Shown under the same fields while the athlete's intervals.icu weekday availability set them (SPEC AC 54). */
        const val AVAILABILITY_HELP = "From your intervals.icu availability"

        /** Shown under the race distance, race date and plan name the upcoming calendar race set (SPEC AC 152). */
        const val CALENDAR_HELP = "From your intervals.icu calendar"

        /** Shown under the volume fields when the calendar could not be read. */
        const val CALENDAR_UNREAD_NOTE =
            "Your intervals.icu calendar could not be read, so sick, holiday and injury days are not taken into account."

        private const val NAME_MISSING_MESSAGE = "Enter a plan name."
        private const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for anything it already created."
    }
}

/** How [day]'s toggle reads when it is a limited weekday, "Limited" or "Limited ≤ 45 min"; null when it is not (SPEC AC 60). */
fun GeneratorState.limitedLabel(day: DayOfWeek): String? {
    if (day !in limitedWeekdays) return null
    return Availability.LIMITED.label(limitedWeekdays[day])
}

/** The ceiling to show in a display unit of [perUnit] metres or seconds ([VolumeInput.display]). */
fun GeneratorState.ceilingText(perUnit: Double): String = ceiling.display(perUnit)

/**
 * The blank ceiling field's hint, the default it stands for as the field takes it in a display unit of [perUnit] metres
 * or seconds, its unit left to the field's suffix and its meaning to the help below (`20`); null while the default is unknown.
 */
fun GeneratorState.ceilingHint(perUnit: Double): String? = defaultCeiling?.let { entryText(it, perUnit) }

/** The current volume to show in a display unit of [perUnit] metres or seconds ([VolumeInput.display]); blank for the computed one. */
fun GeneratorState.currentVolumeText(perUnit: Double): String = currentVolume.display(perUnit)

/**
 * The blank current-volume field's hint, the computed volume it stands for as [ceilingHint] shows a volume; null without
 * one, or once a volume is typed.
 */
fun GeneratorState.currentVolumeHint(perUnit: Double): String? =
    computedCurrentVolume?.takeIf { currentVolume.text.isBlank() }?.let { entryText(it, perUnit) }

/**
 * The ceiling field's help, each volume shown by [volume]: a Maintenance plan's length and how to go on (SPEC AC 107);
 * else the default and the current volume it builds from (AC 64), or what a blank field builds from while the default
 * is unknown.
 */
fun GeneratorState.ceilingHelp(volume: (Double) -> String): String {
    if (planType == PlanType.MAINTENANCE) return MAINTENANCE_HELP
    val from = currentVolumeValue?.let { "your current ~${volume(it)}/week" } ?: "your current weekly volume"
    val lead = defaultCeiling?.let { "Default ${volume(it)}" } ?: "Blank"
    return "$lead: builds from $from at the books' safe rate"
}

/**
 * The start date's help: the full weeks to race day, `11 weeks`, plus the days of a partial first week before them,
 * `11 weeks + 3 days`, when the start is not a Monday (SPEC AC 128); null until both dates are set, race after start. A
 * race in the start's own week has no full week to count, so the help gives the plan lengths the validator takes.
 */
fun GeneratorState.weeksHelp(): String? {
    val start = startDate ?: return null
    val race = raceDate?.takeIf { it > start } ?: return null
    val weeks = PlanRequestValidator.planWeeks(start, race)
    if (weeks == 1) {
        val range = PlanRequestValidator.PLAN_WEEKS
        return "The race is in the start's week; plans run ${range.first} to ${range.last} weeks."
    }
    if (start.dayOfWeek == DayOfWeek.MONDAY) return PlanNotes.countOf(weeks.toLong(), "week")
    // The partial week runs from the start to the next Monday, where full week 1 begins.
    val leadInDays = ChronoUnit.DAYS.between(start, mondayOnOrBefore(start).plusWeeks(1))
    return "${PlanNotes.countOf(weeks - 1L, "week")} + ${PlanNotes.countOf(leadInDays, "day")}"
}

/** [text] as a positive finite number, or null. */
private fun positiveOrNull(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
