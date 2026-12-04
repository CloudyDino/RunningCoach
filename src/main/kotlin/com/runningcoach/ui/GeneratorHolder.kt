package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.methodId
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.GoalPrediction
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MAX_GOAL_TIME_SEC
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanNotes
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PostRace
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessNote
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.RecoveryRace
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.RunPattern
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.UpcomingRace
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.label
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.domain.parseRaceTime
import com.runningcoach.domain.stretchesOf
import com.runningcoach.domain.wholeMinutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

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

/** How the user left a Race plan's goal time (SPEC AC 172, 173): untouched, so prefilled; typed; or cleared. */
enum class GoalDraft { UNTOUCHED, EDITED, CLEARED }

/**
 * The generator form for the selected athlete. [raceDate] is null until chosen, and so is [startDate] until a load
 * fills in the default; [goalTime] is an optional `h:mm:ss` or `m:ss` race goal. A blank [ceiling] stands for
 * [defaultCeiling], the default for the inputs as they stand once computed (null while they change); a blank
 * [currentVolume] stands for [computedCurrentVolume], the method's current volume from history (null without one,
 * or before a load). Neither default is ever written into its field. [warning] is the preview's
 * safe-build notice and [checks] its Checks card; [selectedWeek] is the week the preview peeks at.
 * [calendarNote] says when calendar events could not be read. [recentRuns] are the lookback's runs, newest first, as
 * of [today], the last load's date (null until a load completes). [runPatternHelp] names where [runsPerWeek],
 * [unavailableDays], [limitedWeekdays] and [longRunDay] came from while a load set them: the athlete's intervals.icu
 * weekday availability (SPEC AC 54) or recent runs (`Analytics.recentRunPattern`, AC 57). [limitedWeekdays] are the
 * LIMITED weekdays with their caps in seconds (null: none) (AC 60). [raceDistanceHelp], [raceDateHelp] and [nameHelp]
 * say when the calendar's upcoming race set the field (AC 152), and [readinessNote] is a Race plan's non-blocking
 * readiness note (AC 159–161). While [goalDraft] is untouched a Race plan's [goalTime] is the predicted time, with
 * [goalHelp] saying what it was predicted from (AC 167–175, 217).
 *
 * [planType] picks the plan's fields (SPEC AC 104–109): a Base plan's [baseWeeks] (blank for the default), a Race or
 * Base plan's [downWeekEvery] (null: Off), and a Post-race plan's race run [postRaceDistanceM] and race day
 * [postRaceDate]; switching keeps every other type's fields. [planTypeHelp] says why Post-race recovery was preselected
 * (AC 129), [raceDayNote] that an away span covers race day (AC 26, 27, 211), and [handOff] offers the plan after a
 * recovery that is ending (AC 130).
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
    val runPatternHelp: String? = null,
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
    val writing: Boolean = false,
    val planType: PlanType = PlanType.RACE,
    val baseWeeks: String = "",
    val downWeekEvery: Int? = methodFor(MethodId.DANIELS).defaultDownWeekEvery,
    val postRaceDistanceM: Double = FIVE_K_M,
    val postRaceDate: LocalDate? = null,
    val planTypeHelp: String? = null,
    val raceDayNote: String? = null,
    val handOff: HandOffNotice? = null,
    val raceDistanceHelp: String? = null,
    val raceDateHelp: String? = null,
    val nameHelp: String? = null,
    val readinessNote: ReadinessNote? = null,
    val goalDraft: GoalDraft = GoalDraft.UNTOUCHED,
    val goalHelp: String? = null,
) {
    /** Whether a load set the run pattern, from availability or recent runs, and no edit has changed it since. */
    val runPatternInferred: Boolean get() = runPatternHelp != null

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

    /**
     * The selected athlete's stored settings and progression basis in each volume unit (`Analytics.volumeBasis`), as of
     * the last [load]; [GeneratorState.today] is that load's date.
     */
    private var settings = AthleteSettings()
    private var bases: Map<VolumeUnit, ProgressionBasis> = emptyMap()

    /**
     * As of the last [load]: the calendar and away spans from [eventsFrom] on, the counted runs and the in-app injury
     * reports they were read with, and the applied plan's record (null: none, or none stored).
     */
    private var spans: List<CalendarSpan> = emptyList()
    private var historyRuns: List<RunActivity> = emptyList()
    private var reports: List<InjuryReport> = emptyList()
    private var appliedRecord: PlanRecord? = null

    /** As of the last [load]: the upcoming calendar race (SPEC AC 150) and the readiness signals (AC 153). */
    private var upcomingRace: CalendarEvent? = null
    private var readiness: ReadinessSignals? = null

    /** Whether runs per week, the available days or the long-run day was set since the athlete was selected. */
    private var runPatternEdited = false

    /**
     * Whether the plan type, the Down weeks select, the race distance, the race date or the plan name was set since the
     * athlete was selected (SPEC AC 85, 129, 149, 152, 189); a load prefills only the fields still untouched.
     */
    private var planTypeEdited = false
    private var downWeeksEdited = false
    private var raceDistanceEdited = false
    private var raceDateEdited = false
    private var nameEdited = false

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

    /**
     * The open replace prompt: confirming writes exactly this plan, for this athlete, replacing only this plan id, and
     * only while the inputs are still at [inputVersion].
     */
    private class PendingReplace(
        val plan: GeneratedPlan,
        val athleteId: String,
        val planId: Long,
        val inputVersion: Long,
    )

    private var pendingReplace: PendingReplace? = null

    /** A finished write's result or error text, always shown under [athleteId] and never under another athlete. */
    private class WriteOutcome(
        val athleteId: String,
        val result: CreateResult?,
        val error: String?,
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
     * Each athlete's typed or cleared goal with its text, kept for the session and never written to prefs, so switching
     * back to an athlete restores it (SPEC AC 177).
     */
    private val goalDrafts = mutableMapOf<String, Pair<GoalDraft, String>>()

    /** Serializes ceiling saves; only the latest edit per athlete and volume unit is written, and only when valid or blank. */
    private val ceilingSaves = Mutex()
    private var ceilingEdits = 0L

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }
                .collect { writing -> mutableState.update { it.copy(writing = writing) } }
        }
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
                    error = outcome?.error,
                    goalDraft = goal?.first ?: GoalDraft.UNTOUCHED,
                    goalTime = goal?.second.orEmpty(),
                )
            }
            settings = AthleteSettings()
            bases = emptyMap()
            spans = emptyList()
            historyRuns = emptyList()
            reports = emptyList()
            appliedRecord = null
            upcomingRace = null
            readiness = null
            runPatternEdited = false
            planTypeEdited = false
            downWeeksEdited = false
            raceDistanceEdited = false
            raceDateEdited = false
            nameEdited = false
            inputVersion++
            pendingReplace = null
            load()
        }
    }

    /**
     * Reads the selected athlete's [LOOKBACK_WEEKS] weeks of activities (race and hard-effort runs with their intervals),
     * [Analytics.ESTABLISHED_LOOKBACK_WEEKS] weeks of run history for the progression basis, calendar spans from
     * [eventsFrom] through the longest plan from the default start, stored settings and the applied plan's record, then sets the anchor candidates, default anchor, default start date, the ceiling (the draft, else the
     * stored value for the method's unit, else blank for the default) and the computed current volume a blank current
     * volume field stands for (AC 65). Runs per week, the available and limited days and the long-run day follow the
     * athlete's intervals.icu weekday availability when it restricts a day, else their recent runs
     * ([Analytics.recentRunPattern]), until the user sets one of them; too little history keeps them as they are
     * ([withRunPattern]). The race distance, race date and plan name are prefilled while untouched ([prefilled]). Calendar events that cannot be read leave the spans out, with a note. While the plan type is untouched, a Race
     * plan whose race has just passed preselects Post-race recovery (SPEC AC 129) and an ending recovery offers its
     * hand-off (AC 130). The preview then rebuilds on its own
     * ([schedulePreview]). The preview and any replace prompt are dropped as the load starts, as they were built from
     * the inputs it replaces (an away period just saved, say), and none is built again until a load succeeds.
     */
    fun load(): Job {
        inputVersion++
        inputsCurrent = false
        pendingReplace = null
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
            val events =
                try {
                    session.eventsOverlapping(eventsFrom(day), PlanRequestValidator.defaultStartDate(day).plusWeeks(EVENTS_AHEAD_WEEKS))
                } catch (e: IntervalsApiException) {
                    null
                }
            val weekdays = readAthlete()?.let { DtoMapping.weekdayAvailability(it, session.services.logger) }
            spans = events?.let(EventSpans::spans).orEmpty() + DtoMapping.awaySpans(stored.awayPeriods)
            reports = stored.injuryReports.map(DtoMapping::injuryReport)
            historyRuns = history.filter { it.type in RUN_TYPES }
            appliedRecord = applied
            settings = stored
            bases = VolumeUnit.entries.associateWith { Analytics.volumeBasis(historyRuns, day, it, reports, spans) }
            val pattern = Analytics.recentRunPattern(historyRuns, day, spans)
            val upcoming = UpcomingRace.find(events.orEmpty(), day)
            upcomingRace = upcoming
            val signals = readinessSignals(day, pattern)
            readiness = signals
            val runs = activities.filter { it.type in RUN_TYPES }.sortedByDescending { it.startDateLocal }
            val candidates = candidatesFor(runs, stored, day)
            inputVersion++
            // The anchors and ceiling may have changed, so an open replace prompt for the old preview is void.
            pendingReplace = null
            mutableState.update {
                // A pick, or an offer already taken, is never overridden by the offer.
                val passed = if (planTypeEdited || it.planType != PlanType.RACE) null else passedRace(applied, day)
                val loaded =
                    prefilled(withRunPattern(it, weekdays, pattern), upcoming, stored.raceDistanceChoice, signals).copy(
                        computedCurrentVolume = computedCurrentVolume(it.method),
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
                        startDate =
                            passed?.let { race -> dayAfter(race.raceDate, day) } ?: it.startDate
                                ?: PlanRequestValidator.defaultStartDate(day),
                        ceiling = VolumeInput(ceilingFor(athleteId, it.method, stored)),
                        planType = if (passed != null) PlanType.POST_RACE else it.planType,
                        postRaceDate = passed?.raceDate ?: it.postRaceDate,
                        postRaceDistanceM = passed?.raceDistanceM ?: it.postRaceDistanceM,
                        planTypeHelp = passed?.let { race -> PlanNotes.racePassed(race.raceDate) } ?: it.planTypeHelp,
                        handOff = handOffFor(applied, day).takeUnless { planTypeEdited },
                    )
                withGoal(withNotes(loaded))
            }
            inputsCurrent = true
            refreshDefaultCeiling()
            schedulePreview()
        }
    }

    /**
     * Switches the method. The ceiling becomes the new unit's draft or stored value, else blank for that method's
     * default (AC 74); a typed current volume is kept only while the unit stays the same. Down weeks follow the method's
     * default until the user picks one (SPEC AC 85).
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
            computedCurrentVolume = computedCurrentVolume(method),
            ceiling = VolumeInput(ceilingFor(session.selectedAthleteId.value, method, settings)),
            downWeekEvery = if (downWeeksEdited) form.downWeekEvery else methodFor(method).defaultDownWeekEvery,
        )
    }

    /** Picks the plan type; every other type's fields stay as they are, to show again on switching back (SPEC AC 109). */
    fun setPlanType(type: PlanType) {
        planTypeEdited = true
        edit { it.copy(planType = type, handOff = null) }
    }

    /** Picks the down-week interval, null for Off; method switches and reloads then keep it (SPEC AC 84, 85). */
    fun setDownWeeks(every: Int?) {
        downWeeksEdited = true
        edit { it.copy(downWeekEvery = every) }
    }

    /** Sets a Base plan's full weeks as typed; blank stands for [PlanRequestValidator.DEFAULT_BASE_WEEKS]. */
    fun setBaseWeeks(text: String) = edit { it.copy(baseWeeks = text) }

    /** Sets a Post-race plan's race run. */
    fun setPostRaceDistance(distanceM: Double) = edit { it.copy(postRaceDistanceM = distanceM) }

    /** Sets a Post-race plan's race day; the start date becomes the later of the day after it and tomorrow (SPEC AC 108). */
    fun setPostRaceDate(date: LocalDate) = edit { it.copy(postRaceDate = date, startDate = dayAfter(date, it.today ?: date)) }

    /**
     * Takes the [GeneratorState.handOff] after a recovery as a [type] plan, Maintenance or Base building (SPEC AC 130):
     * from its start date and with its method; Base building also builds to its V_race, set as the ceiling is typed.
     */
    fun handOff(type: PlanType): Job {
        val notice = state.value.handOff ?: return completedJob()
        planTypeEdited = true
        edit { withMethod(it, notice.method).copy(planType = type, startDate = notice.startDate, handOff = null) }
        val vRace = notice.vRace
        return if (type == PlanType.BASE && vRace != null) setCeiling(formatDecimal(vRace)) else completedJob()
    }

    /** Sets the plan (folder) name, which the default ceiling does not depend on. */
    fun setName(name: String) {
        nameEdited = true
        edit(keepDefault = true) { it.copy(name = name, nameHelp = null) }
    }

    fun setRaceDate(date: LocalDate) {
        raceDateEdited = true
        edit { it.copy(raceDate = date, raceDateHelp = null) }
    }

    /**
     * Picks the race distance and stores it as the selected athlete's choice, with the upcoming calendar race's id at
     * this moment (SPEC AC 162), so later loads keep it until another calendar race appears (AC 149).
     */
    fun setRaceDistance(distanceM: Double): Job {
        raceDistanceEdited = true
        edit { it.copy(raceDistanceM = distanceM, raceDistanceHelp = null) }
        val athleteId = session.selectedAthleteId.value
        val choice = RaceDistanceChoiceRecord(distanceM, upcomingRace?.id)
        return scope.launch { updateSettings(athleteId) { it.copy(raceDistanceChoice = choice) } }
    }

    /** Sets the athlete's first day, which may be any weekday (SPEC AC 98); the race date stays as chosen. */
    fun setStartDate(date: LocalDate) = edit { it.copy(startDate = date) }

    fun setRunsPerWeek(runs: Int) = editRunPattern { it.copy(runsPerWeek = runs) }

    /**
     * Sets the goal as typed: blank text clears it, so the plan has no goal; either way no later change re-prefills it
     * for this athlete this session (SPEC AC 172, 173, 177).
     */
    fun setGoalTime(text: String) {
        val draft = if (text.isBlank()) GoalDraft.CLEARED else GoalDraft.EDITED
        goalDrafts[session.selectedAthleteId.value] = draft to text
        edit { it.copy(goalTime = text, goalDraft = draft, goalHelp = null) }
    }

    /** Makes [day] available or unavailable; a limited day becomes unavailable, and available again with no limit (SPEC AC 59). */
    fun toggleUnavailableDay(day: DayOfWeek) =
        editRunPattern {
            it.copy(
                unavailableDays = if (day in it.unavailableDays) it.unavailableDays - day else it.unavailableDays + day,
                limitedWeekdays = it.limitedWeekdays - day,
            )
        }

    /** Sets the long-run day; a limited weekday chosen for it loses its limit (SPEC AC 59). */
    fun setLongRunDay(day: DayOfWeek) = editRunPattern { it.copy(longRunDay = day, limitedWeekdays = it.limitedWeekdays - day) }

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
        val form = state.value
        val day = form.today ?: return
        val request = readForm(form, day).first ?: return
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
            val candidates = candidatesFor(state.value.recentRuns, settings, day)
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
        val (request, read) = readForm(form, day)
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

    /**
     * The request [form] describes as of [day], null for a Race plan without a race date or a Post-race plan without a
     * race day, and the field errors of text that does not parse and of a missing race date or race day; the plan name is not read, as it does not shape the plan, nor
     * are the fields [form]'s plan type does not show. A blank ceiling leaves the request's ceiling null, so the default
     * is computed for the inputs as they stand; a blank current volume also reports a blank ceiling, as no default can
     * be computed without it (AC 66). A Post-race plan builds from V_race instead, which its validation asks for. The
     * request carries the availability of the plan's dates (SPEC AC 24).
     */
    private fun readForm(
        form: GeneratorState,
        day: LocalDate,
    ): Pair<PlanRequest?, Map<String, String>> {
        val errors = mutableMapOf<String, String>()
        val type = form.planType
        val race = type == PlanType.RACE
        val raceDate = form.raceDate
        if (race && raceDate == null) errors[PlanRequestValidator.FIELD_RACE_DATE] = "Choose the race date."
        val postRace = type == PlanType.POST_RACE
        if (postRace && form.postRaceDate == null) errors[PlanRequestValidator.FIELD_RACE_DAY] = "Choose the race day."
        if (race) goalTimeError(form.goalTime)?.let { errors[FIELD_GOAL_TIME] = it }
        val baseWeeks =
            form.baseWeeks.trim().takeIf { type == PlanType.BASE && it.isNotEmpty() }?.let { text ->
                text.toIntOrNull().also { if (it == null) errors[PlanRequestValidator.FIELD_WEEKS] = "Enter the weeks as a whole number." }
            } ?: PlanRequestValidator.DEFAULT_BASE_WEEKS

        fun number(
            input: VolumeInput,
            field: String,
            name: String,
        ): Double? =
            input.number.also {
                if (it == null &&
                    input.text.isNotBlank()
                ) {
                    errors[field] = "Enter the $name as a positive number."
                }
            }
        val ceiling = if (postRace) null else number(form.ceiling, PlanRequestValidator.FIELD_VOLUME_CEILING, "weekly volume ceiling")
        number(form.currentVolume, FIELD_CURRENT_VOLUME, "current weekly volume")
        val currentVolume = form.currentVolumeValue
        if (!postRace && form.currentVolume.text.isBlank() && currentVolume == null) {
            errors[FIELD_CURRENT_VOLUME] = PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE
            if (form.ceiling.text.isBlank()) errors[PlanRequestValidator.FIELD_VOLUME_CEILING] = PlanRequestValidator.NO_CEILING_MESSAGE
        }
        if ((race && raceDate == null) || (postRace && form.postRaceDate == null)) return null to errors
        val method = methodFor(form.method)
        val basis = bases[method.volumeUnit] ?: ProgressionBasis()
        val recovered = form.postRaceDate?.let { RecoveryRace(it, form.postRaceDistanceM) }
        val vRace = recovered?.let { vRace(it.raceDate, method.volumeUnit) }
        val goal = PlanGoalInput.of(type, raceDate, form.raceDistanceM, baseWeeks, recovered, vRace)
        val request =
            PlanRequest(
                name = form.name.trim(),
                method = method,
                anchor = form.selectedAnchor,
                goal = goal,
                startDate = form.startDate,
                runsPerWeek = form.runsPerWeek,
                unavailableDays = form.unavailableDays,
                longRunDay = form.longRunDay,
                volumeCeiling = ceiling,
                today = day,
                currentVolume = currentVolume,
                currentVolumeEdited = form.currentVolume.text.isNotBlank(),
                establishedVolume = basis.establishedVolume,
                recentLongestRun = basis.recentLongestRun,
                recentInjury = basis.recentInjury,
                goalTimeSec = if (race) parseGoalTime(form.goalTime) else null,
                downWeekEvery = form.downWeekEvery.takeIf { type.hasDownWeeks },
                limitedWeekdays = form.limitedWeekdays,
                availability = availability(goal, form.startDate ?: PlanRequestValidator.defaultStartDate(day), day),
            )
        return request to errors
    }

    /**
     * The availability of [goal]'s plan dates from [start] through its last day, resolved from the spans of the last
     * load, and the away stretches of 3 days or more ending before [start] whose return window reaches it, each at its
     * full length (SPEC AC 24); none while the plan's last day is still to be chosen.
     */
    private fun availability(
        goal: PlanGoalInput,
        start: LocalDate,
        day: LocalDate,
    ): PlanAvailability {
        val last = goal.lastDay(start) ?: return PlanAvailability.NONE
        val before = Availabilities.resolveRange(spans, eventsFrom(day), start.minusDays(1))
        val earlier =
            stretchesOf(before.filterValues { it.availability == Availability.UNAVAILABLE }.keys)
                .filter { stretch -> GradedReturn.window(stretch)?.let { it.last >= start } == true }
        return PlanAvailability(Availabilities.resolveRange(spans, start, last), earlier)
    }

    /**
     * V_race in [unit] (SPEC AC 127): the current volume as of race day [raceDate] from the runs of the last load, else
     * the applied Race plan's current volume when it is in [unit]; null without either.
     */
    private fun vRace(
        raceDate: LocalDate,
        unit: VolumeUnit,
    ): Double? =
        Analytics.currentVolume(historyRuns, raceDate, unit, spans, reports)
            ?: appliedRecord
                ?.takeIf { it.planType == PlanType.RACE.name && it.methodId?.let(::methodFor)?.volumeUnit == unit }
                ?.basis
                ?.currentVolume

    /**
     * [form] with a Race plan's notes, neither of which blocks the preview or Create: the race-day note, from the first
     * UNAVAILABLE span covering the race date (SPEC AC 26, 27, 211), and the readiness note for its race distance, dates
     * and the signals of the last load (AC 159–161).
     */
    private fun withNotes(form: GeneratorState): GeneratorState {
        if (form.planType != PlanType.RACE) return form.copy(raceDayNote = null, readinessNote = null)
        val span =
            form.raceDate?.let { date ->
                EventSpans.covering(spans, date).firstOrNull {
                    it.effectiveAvailability ==
                        Availability.UNAVAILABLE
                }
            }
        val signals = readiness
        val start = form.startDate
        return form.copy(
            raceDayNote = span?.let(PlanNotes::raceDayInside),
            readinessNote =
                if (signals != null &&
                    start != null
                ) {
                    RaceReadiness.note(form.raceDistanceM, signals, form.method, start, form.raceDate)
                } else {
                    null
                },
        )
    }

    /**
     * [form] with an untouched Race goal prefilled (SPEC AC 167–175, 217): the time the anchor's VDOT plus the expected
     * gain over the full weeks to the race predicts at the race distance ([GoalPrediction.predict]), slowed 1% per full
     * week of each away stretch of 6 days or more before race day, with the help line naming each part; blank with no
     * help without an anchor or a time the tables can give. A typed or cleared goal, and a plan without a race, keep theirs.
     */
    private fun withGoal(form: GeneratorState): GeneratorState {
        if (form.goalDraft != GoalDraft.UNTOUCHED || form.planType != PlanType.RACE) return form
        val anchor = form.selectedAnchor
        val start = form.startDate
        val day = form.today
        if (anchor == null || start == null || day == null) return form.copy(goalTime = "", goalHelp = null)
        val raceDate = form.raceDate?.takeIf { it > start }
        val fullWeeks = raceDate?.let { PlanRequestValidator.fullWeeks(start, it) }
        val vdot = AnchorSelector.anchorVdot(anchor)
        val predicted = GoalPrediction.predict(vdot, form.raceDistanceM, fullWeeks) ?: return form.copy(goalTime = "", goalHelp = null)
        val weeksAway =
            raceDate
                ?.let { availability(PlanGoalInput.Race(it, form.raceDistanceM), start, day).awayStretches() }
                .orEmpty()
                .filter { it.days >= GradedReturn.LAYOFF_MIN_DAYS && it.first < raceDate }
                .sumOf { it.days / DAYS_PER_WEEK }
        val name = anchor.activityId?.let { id -> form.recentRuns.firstOrNull { it.id == id }?.name } ?: anchor.source.label
        val help =
            "Predicted from VDOT ${formatOneDecimal(vdot)} ($name, ${anchor.date.format(DAY_MONTH)})" +
                (if (predicted.gain > 0) " + expected gain over $fullWeeks weeks (+${predicted.gain} VDOT)" else "") +
                (if (weeksAway > 0) " − ${countOf(weeksAway.toLong(), "week")} away (+$weeksAway%)" else "")
        return form.copy(goalTime = formatDuration(GoalPrediction.withAway(predicted.timeSec, weeksAway).toLong()), goalHelp = help)
    }

    /** The applied plan's race when the plan is a Race plan whose race passed 1 to L − 1 days before [day] (SPEC AC 129). */
    private fun passedRace(
        record: PlanRecord?,
        day: LocalDate,
    ): RecoveryRace? {
        if (record?.planType != PlanType.RACE.name) return null
        val raceDate = record.raceDate?.let(LocalDate::parse) ?: return null
        val race = RecoveryRace(raceDate, record.raceDistanceMeters ?: FIVE_K_M)
        return race.takeIf { ChronoUnit.DAYS.between(raceDate, day) in 1 until PostRace.recoveryDays(race.raceDistanceM) }
    }

    /** The hand-off when the applied plan is a Post-race plan whose last recovery day is within [HAND_OFF_DAYS] of [day] (SPEC AC 130). */
    private fun handOffFor(
        record: PlanRecord?,
        day: LocalDate,
    ): HandOffNotice? {
        if (record?.planType != PlanType.POST_RACE.name) return null
        val raceDate = record.raceDate?.let(LocalDate::parse) ?: return null
        val last = PostRace.lastRecoveryDay(raceDate, record.raceDistanceMeters ?: FIVE_K_M)
        if (abs(ChronoUnit.DAYS.between(last, day)) > HAND_OFF_DAYS) return null
        return HandOffNotice(last, dayAfter(last, day), record.postRaceVolume, record.methodId ?: state.value.method)
    }

    /** Writes the preview to the owner's library only. */
    fun createOnly(): Job = write(CreateMode.CREATE_ONLY, confirmedPlanId = null)

    /** Writes the preview and applies it; an applied plan first raises [GeneratorState.replacePrompt] (AC 89). */
    fun createAndApply(): Job = write(CreateMode.CREATE_AND_APPLY, confirmedPlanId = null)

    /**
     * Accepts replacing the applied plan and runs "Create and apply" again for the plan the prompt was raised for; does
     * nothing when that prompt belongs to an athlete no longer selected.
     */
    fun confirmReplace(): Job {
        mutableState.update { it.copy(replacePrompt = null) }
        val pending = pendingReplace ?: return completedJob()
        pendingReplace = null
        if (pending.athleteId != session.selectedAthleteId.value || pending.inputVersion != inputVersion) {
            return completedJob()
        }
        return write(CreateMode.CREATE_AND_APPLY, pending.planId, pending.plan)
    }

    /** Dismisses the replace prompt without sending any request (AC 90). */
    fun declineReplace() {
        pendingReplace = null
        mutableState.update { it.copy(replacePrompt = null) }
    }

    /**
     * Writes [plan] for the athlete selected now, whatever is selected by the time the write runs; [confirmedPlanId] is
     * the applied plan the user agreed to replace. The outcome is shown only under that athlete (kept for later while
     * another is selected); a replace prompt is dropped when the form or the athlete changed meanwhile.
     */
    private fun write(
        mode: CreateMode,
        confirmedPlanId: Long?,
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
        shownWrite = null
        mutableState.update { it.copy(error = null, result = null) }
        return scope.launch {
            val failure =
                try {
                    val result = writer.create(currentPlan, mode, confirmedPlanId != null, confirmedPlanId, athleteId)
                    if (result is CreateResult.NeedsReplaceConfirmation) {
                        // A prompt wrote nothing; it is only valid for the exact inputs and athlete still on screen.
                        if (version == inputVersion && athleteId == session.selectedAthleteId.value) {
                            pendingReplace = PendingReplace(currentPlan, athleteId, result.info.currentPlanId, version)
                            mutableState.update { it.copy(replacePrompt = result.info) }
                        }
                    } else if (result !is CreateResult.Busy || athleteId == session.selectedAthleteId.value) {
                        deliver(WriteOutcome(athleteId, result, null))
                    }
                    return@launch
                } catch (e: IntervalsApiException) {
                    e
                } catch (e: IOException) {
                    e
                } catch (e: SerializationException) {
                    e
                }
            deliver(WriteOutcome(athleteId, null, "Creating the plan stopped: ${failure.message}. $CHECK_INTERVALS_MESSAGE"))
        }
    }

    /** Shows [outcome] when its athlete is selected, else keeps it until that athlete is selected again. */
    private fun deliver(outcome: WriteOutcome) {
        if (outcome.athleteId != session.selectedAthleteId.value) {
            unseenWrites[outcome.athleteId] = outcome
            return
        }
        shownWrite = outcome
        mutableState.update { it.copy(result = outcome.result, error = outcome.error) }
    }

    /**
     * Applies an input change; any preview no longer matches the inputs, so it is dropped, and so is the default
     * ceiling unless [keepDefault] (a ceiling or plan-name edit, which the default does not depend on). A dropped
     * default is computed again for the new inputs, cancelling the computation for the old ones, and a new preview is
     * scheduled.
     */
    private fun edit(
        keepDefault: Boolean = false,
        transform: (GeneratorState) -> GeneratorState,
    ) {
        inputVersion++
        shownWrite = null
        mutableState.update {
            val next = withGoal(withNotes(transform(it)))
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
    }

    /** An edit to runs per week, the available days or the long-run day, which a later load then leaves as set. */
    private fun editRunPattern(transform: (GeneratorState) -> GeneratorState) {
        runPatternEdited = true
        edit { transform(it).copy(runPatternHelp = null) }
    }

    /**
     * [form]'s run pattern as a load sets it while the user has not (SPEC AC 54–57): from the athlete's [weekdays]
     * when one is LIMITED or UNAVAILABLE ([fromAvailability]), else from the recent [pattern], else as it is.
     */
    private fun withRunPattern(
        form: GeneratorState,
        weekdays: Map<DayOfWeek, DayAvailability>?,
        pattern: RunPattern?,
    ): GeneratorState =
        when {
            runPatternEdited -> form
            weekdays != null && weekdays.values.any { it.availability != Availability.NORMAL } -> fromAvailability(form, weekdays, pattern)
            pattern != null ->
                form.copy(
                    runsPerWeek = pattern.runsPerWeek,
                    unavailableDays = DayOfWeek.entries.toSet() - pattern.runDays,
                    longRunDay = pattern.longRunDay,
                    limitedWeekdays = emptyMap(),
                    runPatternHelp = RUN_PATTERN_HELP,
                )
            else -> form
        }

    /**
     * [form]'s run pattern from the athlete's [weekdays] (SPEC AC 54–56): every weekday not UNAVAILABLE available, the
     * LIMITED ones limited with their caps; the recent [pattern]'s runs a week, else the form's, at most the available
     * days; its long-run day when available and not limited, else the last such weekday, else the form's, whose error
     * then shows.
     */
    private fun fromAvailability(
        form: GeneratorState,
        weekdays: Map<DayOfWeek, DayAvailability>,
        pattern: RunPattern?,
    ): GeneratorState {
        val available = DayOfWeek.entries.filter { weekdays.getValue(it).availability != Availability.UNAVAILABLE }
        val limited =
            available
                .filter {
                    weekdays
                        .getValue(
                            it,
                        ).availability == Availability.LIMITED
                }.associateWith { weekdays.getValue(it).capSec }
        val open = available - limited.keys
        val runs = pattern?.runsPerWeek ?: form.runsPerWeek
        return form.copy(
            runsPerWeek = if (available.isEmpty()) runs else minOf(runs, available.size),
            unavailableDays = DayOfWeek.entries.toSet() - available.toSet(),
            limitedWeekdays = limited,
            longRunDay = pattern?.longRunDay?.takeIf { it in open } ?: open.lastOrNull() ?: form.longRunDay,
            runPatternHelp = AVAILABILITY_HELP,
        )
    }

    /**
     * [form] with the race fields a load fills while the user has not set them (SPEC AC 149–152): the [upcoming]
     * calendar race's date, and its name while the name is blank; the race distance from the calendar race when it is
     * not the one the remembered [choice] was made under, else the [choice], else the readiness suggestion from
     * [signals] (AC 156). Each field the calendar set says so.
     */
    private fun prefilled(
        form: GeneratorState,
        upcoming: CalendarEvent?,
        choice: RaceDistanceChoiceRecord?,
        signals: ReadinessSignals,
    ): GeneratorState {
        var next = form
        if (!raceDistanceEdited) {
            val calendar = upcoming?.takeIf { choice == null || it.id != choice.eventId }?.let(UpcomingRace::distanceM)
            next =
                next.copy(
                    raceDistanceM = calendar ?: choice?.distanceMeters ?: RaceReadiness.suggest(signals, form.method),
                    raceDistanceHelp = CALENDAR_HELP.takeIf { calendar != null },
                )
        }
        if (upcoming != null && !raceDateEdited) next = next.copy(raceDate = upcoming.date, raceDateHelp = CALENDAR_HELP)
        if (upcoming != null && !nameEdited && form.name.isBlank()) next = next.copy(name = upcoming.name, nameHelp = CALENDAR_HELP)
        return next
    }

    /** The readiness signals as of [day] (SPEC AC 153) from the runs of this load and its recent run [pattern]. */
    private fun readinessSignals(
        day: LocalDate,
        pattern: RunPattern?,
    ): ReadinessSignals =
        ReadinessSignals(
            weeklyDistanceM = bases[VolumeUnit.DISTANCE_M]?.currentVolume,
            longestRunM = Analytics.longestRun(historyRuns, day, Analytics.READINESS_LONGEST_RUN_WEEKS, VolumeUnit.DISTANCE_M),
            runsPerWeek = pattern?.runsPerWeek,
            weeklyTimeSec = bases[VolumeUnit.TIME_SEC]?.currentVolume,
            weeksWithRuns = Analytics.weeksWithRuns(historyRuns, day, RaceReadiness.HISTORY_WEEKS.toLong()),
        )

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

    /** [method]'s current volume computed from history (AC 40, 65); null before a load or without a run in the weeks it counts. */
    private fun computedCurrentVolume(method: MethodId): Double? = bases[methodFor(method).volumeUnit]?.currentVolume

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
            settings = saved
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

        /** How far past the default start calendar events are read: the longest plan, plus a lead-in week (SPEC AC 24). */
        private val EVENTS_AHEAD_WEEKS = PlanRequestValidator.PLAN_WEEKS.last + 1L

        /** How many days either side of a recovery's last day its hand-off shows (SPEC AC 130). */
        private const val HAND_OFF_DAYS = 7L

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
    return limitedWeekdays[day]?.let { "Limited ≤ ${wholeMinutes(it.toDouble())} min" } ?: "Limited"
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
 * The ceiling field's help, each volume shown by [volume]: the default and the current volume it builds from
 * (SPEC AC 64), or what a blank field builds from while the default is unknown.
 */
fun GeneratorState.ceilingHelp(volume: (Double) -> String): String {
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
    if (start.dayOfWeek == DayOfWeek.MONDAY) return countOf(weeks.toLong(), "week")
    // The partial week runs from the start to the next Monday, where full week 1 begins.
    val leadInDays = ChronoUnit.DAYS.between(start, mondayOnOrBefore(start).plusWeeks(1))
    return "${countOf(weeks - 1L, "week")} + ${countOf(leadInDays, "day")}"
}

/** The first day calendar events are read from for a load on [day]: as far back as a recent injury counts. */
private fun eventsFrom(day: LocalDate): LocalDate = day.minusWeeks(Analytics.RECENT_INJURY_WEEKS)

/** The later of the day after [date] and tomorrow, [today] being today: where a plan after [date] may start. */
private fun dayAfter(
    date: LocalDate,
    today: LocalDate,
): LocalDate = maxOf(date, today).plusDays(1)

/** [n] [unit]s, or `1 [unit]`. */
private fun countOf(
    n: Long,
    unit: String,
): String = if (n == 1L) "1 $unit" else "$n ${unit}s"

/** [text] as a positive finite number, or null. */
private fun positiveOrNull(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
