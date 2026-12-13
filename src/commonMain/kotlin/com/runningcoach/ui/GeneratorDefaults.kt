package com.runningcoach.ui

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.methodId
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.GoalPrediction
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanNotes
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PostRace
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProjectedHistoryBuilder
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.RecoveryRace
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.RunPattern
import com.runningcoach.domain.TrainingLoad
import com.runningcoach.domain.UpcomingRace
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.calendarInjuryReports
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.leaves
import com.runningcoach.domain.mergeInjuryReports
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.parseGoalTime
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.minus
import kotlin.math.abs
import kotlin.math.ln

/**
 * A field the plan builder prefills while the user has not set it since the athlete was selected (SPEC AC 189): the run
 * pattern with its available and limited days, the plan type, Down weeks, the race distance, race date, plan name and
 * goal time. Setting one marks it touched, and a later load or edit leaves it as set.
 */
enum class Prefill { RUN_PATTERN, PLAN_TYPE, DOWN_WEEKS, RACE_DISTANCE, RACE_DATE, NAME, GOAL, STARTING_FITNESS, STARTING_FATIGUE }

/**
 * The form fields (`FIELD_` keys) [this] prefill sets, whose errors show at once while it stands, untouched: a run pattern
 * read from the athlete's availability with no weekday left shows its runs and long-run day errors (SPEC AC 56).
 */
val Prefill.fields: Set<String>
    get() =
        when (this) {
            Prefill.RUN_PATTERN -> setOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK, PlanRequestValidator.FIELD_LONG_RUN_DAY)
            Prefill.PLAN_TYPE -> setOf(PlanRequestValidator.FIELD_RACE_DAY, PlanRequestValidator.FIELD_START_DATE)
            Prefill.DOWN_WEEKS -> setOf(PlanRequestValidator.FIELD_DOWN_WEEKS)
            Prefill.RACE_DISTANCE -> setOf(PlanRequestValidator.FIELD_RACE_DISTANCE)
            Prefill.RACE_DATE -> setOf(PlanRequestValidator.FIELD_RACE_DATE)
            Prefill.NAME -> setOf(GeneratorFields.NAME)
            Prefill.GOAL -> setOf(GeneratorFields.GOAL_TIME)
            Prefill.STARTING_FITNESS, Prefill.STARTING_FATIGUE -> emptySet()
        }

/**
 * What a load read for the selected athlete as of [today] (null: nothing read yet): their stored [settings]; the
 * progression basis in each volume unit ([bases], `Analytics.volumeBasis`); the calendar and away [spans] from
 * [eventsFrom] through [eventsThrough]; the wellness values through [wellnessThrough]; the counted [historyRuns] and
 * in-app injury [reports]; the applied plan's
 * [appliedRecord] (null: none, or none stored); the [upcomingRace] (SPEC AC 150); the [readiness] signals (AC 153); the
 * intervals.icu [weekdays] availability (null: unread) and the recent run [pattern]; the selected athlete's
 * [athleteFirstName] in coach mode (null for the owner, or unread) and the names of the owner's folders, [takenNames],
 * which a default plan name avoids.
 */
data class LoadedInputs(
    val today: LocalDate? = null,
    val settings: AthleteSettings = AthleteSettings(),
    val bases: Map<VolumeUnit, ProgressionBasis> = emptyMap(),
    val spans: List<CalendarSpan> = emptyList(),
    val calendarEvents: List<CalendarEvent> = emptyList(),
    val eventsThrough: LocalDate? = null,
    val historyRuns: List<RunActivity> = emptyList(),
    val reports: List<InjuryReport> = emptyList(),
    val appliedRecord: PlanRecord? = null,
    val appliedFolderId: Long? = null,
    val appliedMovedEvents: Map<Long, Long> = emptyMap(),
    val upcomingRace: CalendarEvent? = null,
    val readiness: ReadinessSignals? = null,
    val weekdays: Map<DayOfWeek, DayAvailability>? = null,
    val pattern: RunPattern? = null,
    val athleteFirstName: String? = null,
    val takenNames: Set<String> = emptySet(),
    val wellnessRecords: List<WellnessRecord> = emptyList(),
    val wellnessAvailable: Boolean = true,
    val wellnessThrough: LocalDate? = null,
) {
    companion object {
        val EMPTY = LoadedInputs()

        /**
         * A load's inputs on [today] from what it read: [settings], the [history] runs, the calendar [events] (null: they
         * could not be read) read through [eventsThrough], the [appliedRecord] and the [weekdays] availability.
         */
        fun of(
            today: LocalDate,
            settings: AthleteSettings,
            history: List<RunActivity>,
            events: List<CalendarEvent>?,
            eventsThrough: LocalDate,
            appliedRecord: PlanRecord?,
            weekdays: Map<DayOfWeek, DayAvailability>?,
            wellnessRecords: List<WellnessRecord> = emptyList(),
            wellnessAvailable: Boolean = true,
            wellnessThrough: LocalDate = eventsThrough,
            appliedFolderId: Long? = appliedRecord?.folderId,
            appliedMovedEvents: Map<Long, Long> = emptyMap(),
        ): LoadedInputs {
            val spans = events?.let(EventSpans::spans).orEmpty() + DtoMapping.awaySpans(settings.awayPeriods)
            val runs = history.filter { it.type in RUN_TYPES }
            val reports =
                mergeInjuryReports(
                    settings.injuryReports.map(DtoMapping::injuryReport),
                    calendarInjuryReports(spans).filter { it.startDate <= today },
                )
            val bases = VolumeUnit.entries.associateWith { Analytics.volumeBasis(runs, today, it, reports, spans) }
            val pattern = Analytics.recentRunPattern(runs, today, spans)
            val readiness =
                ReadinessSignals(
                    weeklyDistanceM = bases[VolumeUnit.DISTANCE_M]?.currentVolume,
                    longestRunM =
                        Analytics.longestRun(
                            runs,
                            today,
                            Analytics.READINESS_LONGEST_RUN_WEEKS,
                            VolumeUnit.DISTANCE_M,
                        ),
                    runsPerWeek = pattern?.runsPerWeek,
                    weeklyTimeSec = bases[VolumeUnit.TIME_SEC]?.currentVolume,
                    weeksWithRuns = Analytics.weeksWithRuns(runs, today, RaceReadiness.HISTORY_WEEKS.toLong()),
                )
            return LoadedInputs(
                today = today,
                settings = settings,
                bases = bases,
                spans = spans,
                calendarEvents = events.orEmpty(),
                eventsThrough = eventsThrough,
                historyRuns = runs,
                reports = reports,
                appliedRecord = appliedRecord,
                appliedFolderId = appliedFolderId,
                appliedMovedEvents = appliedMovedEvents,
                upcomingRace = UpcomingRace.find(events.orEmpty(), today),
                readiness = readiness,
                weekdays = weekdays,
                pattern = pattern,
                wellnessRecords = wellnessRecords,
                wellnessAvailable = wellnessAvailable,
                wellnessThrough = wellnessThrough,
            )
        }
    }
}

/**
 * The plan builder's defaults (SPEC AC 54–57, 85, 129, 130, 149–152, 159–161, 167–177, 189, 217): every prefilled
 * field's value, marked prefilled, and the notes, for a form, the inputs a load read and the fields the user has touched.
 */
internal object GeneratorDefaults {
    /** How many days either side of a recovery's last day its hand-off shows (SPEC AC 130). */
    const val HAND_OFF_DAYS = 7L

    /**
     * [form] as a load leaves it (SPEC AC 54–57, 129, 130, 149–152): each untouched field the [loaded] inputs prefill set
     * from them and marked prefilled, the start date defaulted, then [refresh]ed.
     */
    fun apply(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        val day = loaded.today ?: return refresh(form, loaded, touched)
        val prefilled = withPlanTypeOffer(form, loaded, touched, day)
        return refresh(prefilled, loaded, touched)
    }

    /**
     * [form] as every edit leaves it: untouched Down weeks at the method's default (SPEC AC 85), the method's current
     * volume computed from history (AC 40, 65), the Race plan's notes and its untouched goal.
     */
    fun refresh(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        val recentRace = withRecentRace(form, loaded)
        val method = methodFor(recentRace.method)
        val baseAnchor =
            recentRace.baseAnchor
                ?: recentRace.selectedAnchor?.takeUnless { recentRace.anchorProjected }
        val basedForm = recentRace.copy(baseAnchor = baseAnchor)
        val projection = projectedFigures(basedForm, loaded)
        val projectedAnchor = projection?.projectedAnchor?.takeIf { projection.usesProjection }
        val selectedProjectionStillMatches =
            recentRace.anchorProjected && recentRace.selectedAnchor == projectedAnchor
        val selectedAnchor =
            when {
                recentRace.anchorProjected && selectedProjectionStillMatches -> recentRace.selectedAnchor
                recentRace.anchorProjected -> baseAnchor
                recentRace.anchorEdited -> recentRace.selectedAnchor
                else -> projectedAnchor ?: baseAnchor
            }
        val anchorProjected = projectedAnchor != null && selectedAnchor == projectedAnchor
        val anchorEdited = recentRace.anchorEdited && (!recentRace.anchorProjected || selectedProjectionStillMatches)
        val basis = projection?.basis ?: loaded.bases[method.volumeUnit]
        val effectiveLoaded =
            loaded.copy(
                pattern = projection?.pattern?.takeIf { projection.usesProjection } ?: loaded.pattern,
                readiness = projection?.readiness?.takeIf { projection.usesProjection } ?: loaded.readiness,
            )
        val withRaceFields =
            withRaceFields(
                basedForm.copy(
                    selectedAnchor = selectedAnchor,
                    anchorEdited = anchorEdited,
                    anchorProjected = anchorProjected,
                    projectedFigures = projection,
                ),
                effectiveLoaded,
                touched,
            )
        val next =
            withRaceFields.copy(
                downWeekEvery = if (Prefill.DOWN_WEEKS in touched) withRaceFields.downWeekEvery else method.defaultDownWeekEvery,
                computedCurrentVolume = basis?.currentVolume,
                computedRecentLongestRun = basis?.recentLongestRun,
            )
        val patterned = withRunPattern(next, effectiveLoaded, touched)
        // The notes read the goal, so it is prefilled first.
        val named =
            withDefaultName(
                withNotes(withGoal(patterned, effectiveLoaded, touched), effectiveLoaded, touched),
                touched,
                effectiveLoaded,
            )
        return withStartingFitness(
            named,
            loaded,
            touched,
            projection?.takeIf { it.usesProjection }?.fitnessLoads,
        )
    }

    /**
     * The plan's starting figures when its start week is after this week: completed history plus calendar run workouts
     * through the day before the start, measured at the end of that partial week.
     */
    internal fun projectedFigures(
        form: GeneratorState,
        loaded: LoadedInputs,
    ): ProjectedStartingFigures? {
        val today = loaded.today ?: return null
        val start = form.startDate ?: PlanRequestValidator.defaultStartDate(today)
        if (!ProjectedHistoryBuilder.isFutureStart(today, start)) return null
        val baseAnchor = form.baseAnchor ?: form.selectedAnchor?.takeUnless { form.anchorProjected }
        val method = methodFor(form.method)
        val bands = baseAnchor?.let { method.bands(AnchorSelector.anchorVdot(it)) }
        val history =
            ProjectedHistoryBuilder.build(
                loaded.historyRuns,
                projectionEvents(loaded),
                today,
                start,
                method,
                bands,
                loaded.spans,
            ) ?: return null
        val usesProjection = history.hasEnoughCoverage
        val bases =
            if (usesProjection) {
                VolumeUnit.entries.associateWith {
                    Analytics.volumeBasis(history.activities, history.asOf, it, loaded.reports, loaded.spans)
                }
            } else {
                loaded.bases
            }
        val pattern =
            if (usesProjection) {
                Analytics.recentRunPattern(history.activities, history.asOf, loaded.spans)
            } else {
                loaded.pattern
            }
        val readiness =
            if (usesProjection) {
                ReadinessSignals(
                    weeklyDistanceM = bases[VolumeUnit.DISTANCE_M]?.currentVolume,
                    longestRunM =
                        Analytics.longestRun(
                            history.activities,
                            history.asOf,
                            Analytics.READINESS_LONGEST_RUN_WEEKS,
                            VolumeUnit.DISTANCE_M,
                        ),
                    runsPerWeek = pattern?.runsPerWeek,
                    weeklyTimeSec = bases[VolumeUnit.TIME_SEC]?.currentVolume,
                    weeksWithRuns = Analytics.weeksWithRuns(history.activities, history.asOf, RaceReadiness.HISTORY_WEEKS.toLong()),
                )
            } else {
                loaded.readiness
            }
        val fitnessLoads =
            if (usesProjection) {
                baseAnchor
                    ?.let { Vdot.zones(AnchorSelector.anchorVdot(it)).t.midSecPerMi }
                    ?.let { thresholdPace ->
                        val scale = TrainingLoad.calibrate(loaded.historyRuns, thresholdPace).scale
                        history.plannedWorkouts
                            .groupBy({ it.first }, { it.second })
                            .mapValues { (_, workouts) ->
                                workouts.sumOf { workout ->
                                    val leaves =
                                        workout.doc
                                            ?.leaves()
                                            .orEmpty()
                                            .map { leaf ->
                                                if (leaf.pace != null || leaf.statedPace != null) {
                                                    leaf
                                                } else {
                                                    val zone =
                                                        WorkoutClassifier.statedZone(leaf)
                                                            ?: WorkoutClassifier.leafZone(leaf, bands)
                                                    leaf.copy(pace = projectedLoadBand(zone, checkNotNull(bands)))
                                                }
                                            }
                                    TrainingLoad.estimate(leaves, thresholdPace, scale).load
                                }
                            }
                    }
            } else {
                null
            }
        return ProjectedStartingFigures(
            startDate = start,
            coverageThrough = history.asOf.minus(1, DateTimeUnit.DAY).takeIf { usesProjection },
            plannedRuns = history.plannedRuns,
            qualityWeeks = history.qualityWeeks,
            coverageWeeks = history.coveredRunWeeks,
            usesProjection = usesProjection,
            basis = bases[method.volumeUnit] ?: ProgressionBasis(),
            pattern = pattern,
            readiness = readiness,
            projectedAnchor = if (usesProjection) ProjectedHistoryBuilder.projectedAnchor(baseAnchor, history.qualityWeeks) else null,
            fitnessLoads = fitnessLoads,
        )
    }

    private fun projectedLoadBand(
        zone: Zone,
        bands: MethodBands,
    ) = when (zone) {
        Zone.E -> bands.e
        Zone.M -> bands.m
        Zone.T -> bands.t
        Zone.I -> bands.i
        Zone.R, Zone.STRIDE, Zone.HILL -> bands.r
        Zone.SUB_T -> bands.subT6 ?: bands.subT3 ?: bands.subT10
        Zone.REST -> bands.rest
    } ?: bands.e

    /** The applied plan, loose runs and prior-plan workouts retained on the calendar before this plan's requested start. */
    private fun projectionEvents(loaded: LoadedInputs): List<CalendarEvent> {
        val moved = loaded.appliedMovedEvents
        val folderId = loaded.appliedFolderId
        val deleted = loaded.appliedRecord?.recordedDeletions.orEmpty()
        val appliedStartDate =
            loaded.appliedRecord
                ?.requestedStartDate
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return loaded.calendarEvents.filter { event ->
            val isApplied =
                (folderId != null && event.planFolderId == folderId) ||
                    event.id in moved
            val isKeptFromPriorPlan =
                event.planFolderId != null &&
                    event.planFolderId != folderId &&
                    appliedStartDate?.let { event.date < it } == true
            if (isApplied) {
                val workoutId = if (event.planFolderId == folderId) event.planWorkoutId else moved[event.id]
                workoutId?.let { it !in deleted } ?: true
            } else {
                isKeptFromPriorPlan || CalendarWorkouts.isLoose(event, moved.keys)
            }
        }
    }

    /** Prefills untouched CTL/ATL anchors for the current plan start; a manual edit keeps winning later loads. */
    internal fun withStartingFitness(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
        projectedLoads: Map<LocalDate, Double>? = null,
    ): GeneratorState {
        val today = loaded.today ?: return form
        val start = form.startDate ?: PlanRequestValidator.defaultStartDate(today)
        val values =
            FitnessProjection.startingValues(
                loaded.wellnessRecords,
                today,
                start,
                loaded.wellnessAvailable,
                projectedLoads,
            )
        val next =
            form
                .copy(
                    startingFitness = if (Prefill.STARTING_FITNESS in touched) form.startingFitness else formatDecimal(values.fitness),
                    startingFatigue = if (Prefill.STARTING_FATIGUE in touched) form.startingFatigue else formatDecimal(values.fatigue),
                    startingFitnessSource = values.source.takeUnless { Prefill.STARTING_FITNESS in touched },
                    startingFatigueSource = values.source.takeUnless { Prefill.STARTING_FATIGUE in touched },
                    startingFitnessDate = values.date,
                )
        return next
            .let { if (Prefill.STARTING_FITNESS in touched) it else it.withPrefilled(Prefill.STARTING_FITNESS, true) }
            .let { if (Prefill.STARTING_FATIGUE in touched) it else it.withPrefilled(Prefill.STARTING_FATIGUE, true) }
    }

    /**
     * [form] as a Post-race plan with no race day yet (QA-16): the most recent race-flagged run on record before today,
     * its distance as the nearest race run the form offers and its day as the race day, the start the day after it or
     * tomorrow, as picking that day does; as it is with a race day already set, for another plan type, or with no race.
     */
    internal fun withRecentRace(
        form: GeneratorState,
        loaded: LoadedInputs,
    ): GeneratorState {
        val today = loaded.today ?: return form
        if (form.planType != PlanType.POST_RACE || form.postRaceDate != null) return form
        val race =
            loaded.historyRuns
                .filter { it.race && it.startDateLocal.date < today && (it.distanceM ?: 0.0) > 0.0 }
                .maxByOrNull { it.startDateLocal } ?: return form
        val date = race.startDateLocal.date
        val distance = checkNotNull(race.distanceM)
        val raceRun = AnchorSelector.STANDARD_DISTANCES_M.minBy { abs(ln(distance / it)) }
        // The start, shared by every plan type, moves only when it would fall before the day after the race.
        val first = dayAfter(date, today)
        return form.copy(postRaceDate = date, postRaceDistanceM = raceRun, startDate = form.startDate?.takeIf { it >= first } ?: first)
    }

    /**
     * [form] with an untouched plan name that is blank, or still the one this fills in, set to [defaultName] for the
     * [loaded] athlete (DESIGN "Forms"); a name the calendar or the user set is kept, and so is a blank one the user
     * cleared.
     */
    internal fun withDefaultName(
        form: GeneratorState,
        touched: Set<Prefill>,
        loaded: LoadedInputs = LoadedInputs.EMPTY,
    ): GeneratorState {
        if (Prefill.NAME in touched || (form.name.isNotBlank() && !form.autoNamed)) return form
        val name = defaultName(form, loaded)
        return when {
            name != null -> form.copy(name = name, autoNamed = true).withPrefilled(Prefill.NAME, true)
            form.autoNamed -> form.copy(name = "", autoNamed = false).withPrefilled(Prefill.NAME, false)
            else -> form
        }
    }

    /**
     * The plan name the form fills in: a Race plan's distance and race month, `Half marathon · Mar 2027`; another plan's
     * type and start month, `Base building · Dec 2026`; null while that date is unset. A coached athlete's leads with their
     * first name, `Sam · Half marathon · Mar 2027`, as every athlete's plans share the owner's library, and a name one of
     * its folders already has ([LoadedInputs.takenNames]) gets the first free number, `… (2)`. Only names read from the
     * library are avoided: while they are unread, Create's folder check says when a name is taken.
     */
    fun defaultName(
        form: GeneratorState,
        loaded: LoadedInputs = LoadedInputs.EMPTY,
    ): String? {
        val base =
            when (form.planType) {
                PlanType.RACE -> form.raceDate?.let { "${raceDistanceName(form.raceDistanceM)} · ${it.format(Dates.shortMonthYear)}" }
                else -> form.startDate?.let { "${form.planType.displayName} · ${it.format(Dates.shortMonthYear)}" }
            } ?: return null
        return freeName(loaded.athleteFirstName?.let { "$it · $base" } ?: base, loaded.takenNames)
    }

    /** [name], or with the first number from 2 that makes it none of [taken]: `Half marathon · Mar 2027 (2)`. */
    fun freeName(
        name: String,
        taken: Set<String>,
    ): String = if (name !in taken) name else generateSequence(2) { it + 1 }.map { "$name ($it)" }.first { it !in taken }

    /**
     * [form]'s run pattern while untouched (SPEC AC 54–57): from the athlete's weekday availability when one is LIMITED or
     * UNAVAILABLE ([fromAvailability]), else from the recent run pattern, else as it is.
     */
    internal fun withRunPattern(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        val weekdays = loaded.weekdays
        val pattern = loaded.pattern
        return when {
            Prefill.RUN_PATTERN in touched -> form
            weekdays != null && weekdays.values.any { it.availability != Availability.NORMAL } -> fromAvailability(form, weekdays, pattern)
            pattern != null ->
                form
                    .copy(
                        runsPerWeek = pattern.runsPerWeek,
                        unavailableDays = DayOfWeek.entries.toSet() - pattern.runDays,
                        longRunDay = pattern.longRunDay,
                        limitedWeekdays = emptyMap(),
                    ).withPrefilled(Prefill.RUN_PATTERN, true)
            else -> form
        }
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
                .filter { weekdays.getValue(it).availability == Availability.LIMITED }
                .associateWith { weekdays.getValue(it).capSec }
        val open = available - limited.keys
        val runs = pattern?.runsPerWeek ?: form.runsPerWeek
        return form
            .copy(
                runsPerWeek = if (available.isEmpty()) runs else minOf(runs, available.size),
                unavailableDays = DayOfWeek.entries.toSet() - available.toSet(),
                limitedWeekdays = limited,
                longRunDay =
                    pattern?.longRunDay?.takeIf { it in open } ?: open.lastOrNull() ?: form.longRunDay,
            ).withPrefilled(Prefill.RUN_PATTERN, true)
    }

    /**
     * [form] with the untouched race fields set (SPEC AC 149–152): the upcoming calendar race's date, and its name while
     * the name is blank; the race distance from the calendar race when it is not the one the remembered choice was made
     * under, else the choice, else the readiness suggestion (AC 156). Each field the calendar set is marked prefilled.
     */
    internal fun withRaceFields(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        if (loaded.readiness == null) return form
        val upcoming = loaded.upcomingRace
        var next = withRaceDistance(form, loaded, touched)
        if (upcoming != null && Prefill.RACE_DATE !in touched) {
            next = next.copy(raceDate = upcoming.date).withPrefilled(Prefill.RACE_DATE, true)
        }
        if (upcoming != null && Prefill.NAME !in touched && (form.name.isBlank() || form.autoNamed)) {
            next = next.copy(name = upcoming.name, autoNamed = false).withPrefilled(Prefill.NAME, true)
        }
        return next
    }

    /**
     * [form] with an untouched race distance set (SPEC AC 152, 156): from the upcoming calendar race when it is not the one
     * the remembered choice was made under, else the choice, else the readiness suggestion. The suggestion is made for
     * the method it was first made for ([GeneratorState.raceSuggestedFor]), else the form's: the race the runner aims at
     * does not depend on the method, so a method switch, and a reload after it, keeps it (QA-2). The calendar's is marked
     * prefilled.
     */
    internal fun withRaceDistance(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        val signals = loaded.readiness ?: return form
        if (Prefill.RACE_DISTANCE in touched) return form
        val choice = loaded.settings.raceDistanceChoice
        val calendar = loaded.upcomingRace?.takeIf { choice == null || it.id != choice.eventId }?.let(UpcomingRace::distanceM)
        val known = calendar ?: choice?.distanceMeters
        if (known != null) return form.copy(raceDistanceM = known).withPrefilled(Prefill.RACE_DISTANCE, calendar != null)
        val method = form.raceSuggestedFor ?: form.method
        return form
            .copy(raceDistanceM = RaceReadiness.suggest(signals, method), raceSuggestedFor = method)
            .withPrefilled(Prefill.RACE_DISTANCE, false)
    }

    /**
     * [form] with the plan type's offers while it is untouched: Post-race recovery preselected from the day after a Race
     * plan's race that has just passed (SPEC AC 129), and the hand-off after an ending recovery (AC 130); the start date
     * defaulted to the Monday after [day] when not yet set.
     */
    internal fun withPlanTypeOffer(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
        day: LocalDate,
    ): GeneratorState {
        val untouched = Prefill.PLAN_TYPE !in touched
        // A pick, or an offer already taken, is never overridden by the offer.
        val passed = passedRace(loaded.appliedRecord, day).takeIf { untouched && form.planType == PlanType.RACE }
        val offered =
            passed?.let { race ->
                form
                    .copy(
                        planType = PlanType.POST_RACE,
                        postRaceDate = race.raceDate,
                        postRaceDistanceM = race.raceDistanceM,
                        startDate = dayAfter(race.raceDate, day),
                    ).withPrefilled(Prefill.PLAN_TYPE, true)
            } ?: form
        return offered.copy(
            startDate = offered.startDate ?: PlanRequestValidator.defaultStartDate(day),
            handOff = handOffFor(loaded.appliedRecord, day, form.method).takeIf { untouched },
        )
    }

    /** The applied plan's race when the plan is a Race plan whose race passed 1 to L − 1 days before [day] (SPEC AC 129). */
    private fun passedRace(
        record: PlanRecord?,
        day: LocalDate,
    ): RecoveryRace? {
        if (record?.planType != PlanType.RACE.name) return null
        val raceDate = record.raceDate?.let(LocalDate::parse) ?: return null
        val race = RecoveryRace(raceDate, record.raceDistanceMeters ?: FIVE_K_M)
        return race.takeIf { raceDate.daysTo(day) in 1 until PostRace.recoveryDays(race.raceDistanceM) }
    }

    /**
     * The hand-off when the applied plan is a Post-race plan whose last recovery day is within [HAND_OFF_DAYS] of [day]
     * (SPEC AC 130), with that plan's method, else [method].
     */
    private fun handOffFor(
        record: PlanRecord?,
        day: LocalDate,
        method: MethodId,
    ): HandOffNotice? {
        if (record?.planType != PlanType.POST_RACE.name) return null
        val raceDate = record.raceDate?.let(LocalDate::parse) ?: return null
        val last = PostRace.lastRecoveryDay(raceDate, record.raceDistanceMeters ?: FIVE_K_M)
        if (abs(last.daysTo(day)) > HAND_OFF_DAYS) return null
        return HandOffNotice(last, dayAfter(last, day), record.postRaceVolume, record.methodId ?: method)
    }

    /**
     * [form] with a Race plan's notes, neither of which blocks the preview or Create: the race-day note, from the first
     * UNAVAILABLE span covering the race date (SPEC AC 26, 27, 211), and, once the race date is after the start, the
     * readiness note for its race distance, dates and the [loaded] signals (AC 159–161), whose goal is set only when the
     * user typed it ([touched]): a prefilled one is the app's, not a time the user is after. With no race date yet, the
     * readiness base advice instead, only for a typed goal, as the note's own base advice is (user feedback 2026-12-05).
     */
    internal fun withNotes(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        if (form.planType != PlanType.RACE) return form.copy(raceDayNote = null, readinessNote = null, readinessBaseNote = null)
        val signals = loaded.readiness
        val start = form.startDate
        val raceDate = start?.let { form.raceDate?.takeIf { it > start } }
        val goalSet = Prefill.GOAL in touched && parseGoalTime(form.goalTime) != null
        return form.copy(
            raceDayNote = form.raceDate?.let { PlanNotes.raceDayNote(loaded.spans, it) },
            readinessNote =
                if (signals != null && start != null && raceDate != null) {
                    RaceReadiness.note(
                        form.raceDistanceM,
                        signals,
                        form.method,
                        start,
                        raceDate,
                        goalSet,
                    )
                } else {
                    null
                },
            readinessBaseNote =
                if (signals != null && form.raceDate == null && goalSet) {
                    RaceReadiness.baseNote(form.raceDistanceM, signals, form.method)
                } else {
                    null
                },
        )
    }

    /**
     * [form] with an untouched Race goal prefilled (SPEC AC 167–175, 217): the time the anchor's VDOT plus the expected
     * gain over the full weeks to the race predicts at the race distance ([GoalPrediction.predict]), slowed 1% per full
     * week of each away stretch of 6 days or more before race day, marked prefilled; blank and unmarked without an
     * anchor, with one estimated from the easy runs (QA-1), or without a time the tables can give, or when the [loaded]
     * signals fall short of the distance's performance tier (user feedback 2026-12-05): a time to race for is then the
     * user's to set. A touched goal, and a plan without a race, keep theirs.
     */
    internal fun withGoal(
        form: GeneratorState,
        loaded: LoadedInputs,
        touched: Set<Prefill>,
    ): GeneratorState {
        if (Prefill.GOAL in touched || form.planType != PlanType.RACE) return form.copy(goalNote = null)
        val anchor = form.selectedAnchor
        val start = form.startDate
        val blank = form.copy(goalTime = "", goalNote = null).withPrefilled(Prefill.GOAL, false)
        // A time to race for needs a real effort behind it, never an estimate from the easy runs (QA-1).
        if (anchor == null || anchor.source == AnchorSource.EASY_RUNS) return blank.copy(goalNote = GOAL_NEEDS_EFFORT)
        if (start == null || form.today == null) return blank
        val signals = loaded.readiness
        if (signals != null && RaceReadiness.failures(form.raceDistanceM, signals, form.method).isNotEmpty()) {
            return blank.copy(goalNote = GOAL_NEEDS_BASE)
        }
        val raceDate = form.raceDate?.takeIf { it > start }
        val fullWeeks = raceDate?.let { PlanRequestValidator.fullWeeks(start, it) }
        val vdot = AnchorSelector.anchorVdot(anchor)
        val predicted = GoalPrediction.predict(vdot, form.raceDistanceM, fullWeeks) ?: return blank
        val weeksAway =
            raceDate
                ?.let { race ->
                    availability(PlanGoalInput.Race(race, form.raceDistanceM), start, loaded)
                        .awayStretches()
                        .filter { it.days >= GradedReturn.LAYOFF_MIN_DAYS && it.first < race }
                }.orEmpty()
                .sumOf { it.days / DAYS_PER_WEEK }
        return form
            .copy(goalTime = formatDuration(GoalPrediction.withAway(predicted.timeSec, weeksAway).toLong()), goalNote = null)
            .withPrefilled(Prefill.GOAL, true)
    }

    /** Under a goal left blank (QA-14): no race or hard effort to predict it from. */
    const val GOAL_NEEDS_EFFORT = "No goal predicted without a race or hard effort."

    /** Under a goal left blank (QA-14): the athlete is short of the distance's performance tier. */
    const val GOAL_NEEDS_BASE = "No goal predicted until you have the base to race for time."

    /**
     * The availability of [goal]'s plan dates from [start] through its last day, resolved from the [loaded] spans (SPEC
     * AC 24), and the days before [start] of the away stretches of 3 days or more whose return window reaches it, or that
     * run on into the plan, each judged at its full length across the start date (AC 30). None while the plan's last day
     * is still to be chosen, or for a plan longer than any the validator takes.
     */
    fun availability(
        goal: PlanGoalInput,
        start: LocalDate,
        loaded: LoadedInputs,
    ): PlanAvailability {
        val day = loaded.today ?: return PlanAvailability.NONE
        val last = goal.goal()?.let { planLastDay(it, start) } ?: return PlanAvailability.NONE
        return PlanAvailability.around(
            loaded.spans,
            eventsFrom(day),
            start,
            last,
        )
    }

    /**
     * [goal]'s last day when its plan starts on [start]; null for a plan longer than any the validator takes, so a typed
     * length or date far out is never walked day by day (it is rejected anyway).
     */
    fun planLastDay(
        goal: PlanGoal,
        start: LocalDate,
    ): LocalDate? =
        goal
            .lastDay(start)
            .takeIf { goal.weeks(start) in 1..PlanRequestValidator.LONGEST_PLAN_WEEKS }

    /**
     * V_race in [unit] (SPEC AC 127): the current volume as of race day [raceDate] from the [loaded] runs, else the
     * applied Race plan's current volume when it is in [unit]; null without either.
     */
    fun vRace(
        raceDate: LocalDate,
        unit: VolumeUnit,
        loaded: LoadedInputs,
    ): Double? =
        Analytics.currentVolume(loaded.historyRuns, raceDate, unit, loaded.spans, loaded.reports)
            ?: loaded.appliedRecord
                ?.takeIf { it.planType == PlanType.RACE.name && it.methodId?.let(::methodFor)?.volumeUnit == unit }
                ?.basis
                ?.currentVolume

    /**
     * The last day a load on [day] reads calendar events through: the longest plan from the default start, or [lastDay],
     * the form's plan's last day, when that is later (SPEC AC 24).
     */
    fun eventsThrough(
        day: LocalDate,
        lastDay: LocalDate?,
    ): LocalDate {
        val longest = PlanRequestValidator.defaultStartDate(day).plusWeeks(PlanRequestValidator.LONGEST_PLAN_WEEKS.toLong())
        return lastDay?.let { maxOf(it, longest) } ?: longest
    }

    /** The first day calendar events are read from for a load on [day]: as far back as a recent injury counts. */
    fun eventsFrom(day: LocalDate): LocalDate = day.minusWeeks(Analytics.RECENT_INJURY_WEEKS)
}

/** This form with [field] marked [prefilled], or not. */
internal fun GeneratorState.withPrefilled(
    field: Prefill,
    prefilled: Boolean,
): GeneratorState = copy(prefilled = if (prefilled) this.prefilled + field else this.prefilled - field)

/** The later of the day after [date] and tomorrow, [today] being today: where a plan after [date] may start. */
internal fun dayAfter(
    date: LocalDate,
    today: LocalDate,
): LocalDate = maxOf(date, today).plusDays(1)
