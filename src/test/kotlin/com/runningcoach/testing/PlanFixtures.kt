package com.runningcoach.testing

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DanielsBands
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanSpec
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RecoveryRace
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeMath
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.leaves
import com.runningcoach.domain.volume
import com.runningcoach.domain.wireText
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Synthetic plan requests and plan measurements shared by the generator tests. */
object PlanFixtures {
    /** A Wednesday, so the default start is the following Monday. */
    val TODAY: LocalDate = LocalDate.of(2027, 3, 3)

    /** A 25:00 5 km, entered by hand. */
    val FIVE_K_ANCHOR = AnchorCandidate(AnchorSource.MANUAL, TODAY.minusDays(10).toKotlinLocalDate(), FIVE_K_M, 1500.0, null)

    private const val EPSILON = 1e-6

    /**
     * The runs a request's basis holds for the spike guard when [recentLongestRun] is its recent longest run: that run,
     * on the last day the app reads a recent longest run from (the Sunday before [TODAY]'s week), as the app's recent
     * runs would hold it ([com.runningcoach.domain.VolumeHistory]); none without one.
     */
    fun recentRuns(recentLongestRun: Double?): List<RunVolume> =
        listOfNotNull(
            recentLongestRun?.let {
                RunVolume(TODAY.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusDays(1).toKotlinLocalDate(), it)
            },
        )

    /**
     * A history whose long run, [athleteLongestRun], is 25 days before [start], near the edge of the spike guard's
     * 30-day window, with three runs since, each short enough that 1.3 times one is under [method]'s shortest run: read
     * without the plan's own runs, a day of week 1 whose window has lost the long run would allow no run at all.
     */
    fun edgeHistory(
        method: TrainingMethod,
        start: kotlinx.datetime.LocalDate = START.toKotlinLocalDate(),
    ): List<RunVolume> {
        val short = method.easyRunMinimum * 0.7
        return listOf(RunVolume(start.minus(25, DateTimeUnit.DAY), athleteLongestRun(method))) +
            listOf(20, 13, 6).map { RunVolume(start.minus(it, DateTimeUnit.DAY), short) }
    }

    /** A ceiling every fixture plan fits under, in either unit. */
    const val GENEROUS_CEILING = PlanGenerator.LARGEST_CEILING

    /** The default start: the Monday after [TODAY]. */
    val START: LocalDate = PlanRequestValidator.defaultStartDate(TODAY)

    /** Both methods, for `@MethodSource("com.runningcoach.testing.PlanFixtures#methods")`. */
    @JvmStatic
    fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())

    /** [day] of week [week] from [monday], the default start's Monday unless given. */
    fun day(
        week: Int,
        day: DayOfWeek,
        monday: LocalDate = START,
    ): LocalDate = monday.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day))

    // A marathon-capable athlete, so every grid case (3-7 runs, 10K to marathon) has a fitting ceiling.
    private const val CURRENT_MILES = 60
    private const val LONGEST_MILES = 18
    private const val CURRENT_MINUTES = 420
    private const val LONGEST_MINUTES = 120

    /** A marathon-capable athlete's current weekly volume in [method]'s unit. */
    fun athleteVolume(method: TrainingMethod): Double =
        when (method.volumeUnit) {
            VolumeUnit.DISTANCE_M -> CURRENT_MILES * METERS_PER_MILE
            VolumeUnit.TIME_SEC -> CURRENT_MINUTES * SECONDS_PER_MINUTE.toDouble()
        }

    /** That athlete's recent longest run in [method]'s unit. */
    fun athleteLongestRun(method: TrainingMethod): Double =
        when (method.volumeUnit) {
            VolumeUnit.DISTANCE_M -> LONGEST_MILES * METERS_PER_MILE
            VolumeUnit.TIME_SEC -> LONGEST_MINUTES * SECONDS_PER_MINUTE.toDouble()
        }

    /**
     * A request for an athlete running [miles] a week, with no recent run, at the default ceiling, starting on
     * [startDay] of the default start's week (a later weekday opens with a lead-in; the race date stays). For a time
     * method a mile is the method's per-session step: a mile at the anchor's easy pace.
     */
    fun requestAtMiles(
        method: TrainingMethod,
        miles: Int,
        weeks: Int,
        runsPerWeek: Int,
        raceDistanceM: Double,
        startDay: DayOfWeek = DayOfWeek.MONDAY,
    ): PlanRequest {
        val mile = ProgressionRule.perSessionStep(method.volumeUnit, method.bands(AnchorSelector.anchorVdot(FIVE_K_ANCHOR)).e.fastSecPerMi)
        val start = PlanRequestValidator.defaultStartDate(TODAY).with(TemporalAdjusters.nextOrSame(startDay))
        val request =
            request(method, weeks, runsPerWeek, raceDistanceM = raceDistanceM, ceiling = null, currentVolume = miles * mile)
                .copy(startDate = start.toKotlinLocalDate())
        return request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request))
    }

    /**
     * A request whose race falls on [raceDay] of week [weeks] from the default start; a [planType] other than RACE has no
     * race date and runs [baseWeeks] (Base), the Maintenance weeks or the recovery from [postRace] with its [vRace] instead.
     */
    fun request(
        method: TrainingMethod,
        weeks: Int = 12,
        runsPerWeek: Int = 5,
        unavailableDays: Set<DayOfWeek> = emptySet(),
        longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
        raceDistanceM: Double = TEN_K_M,
        raceDay: DayOfWeek = DayOfWeek.SATURDAY,
        ceiling: Double? = GENEROUS_CEILING,
        anchor: AnchorCandidate? = FIVE_K_ANCHOR,
        currentVolume: Double? = GENEROUS_CEILING,
        recentLongestRun: Double? = null,
        downWeekEvery: Int? = null,
        availability: PlanAvailability = PlanAvailability.NONE,
        limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
        planType: PlanType = PlanType.RACE,
        baseWeeks: Int? = null,
        postRace: RecoveryRace? = null,
        vRace: Double? = null,
    ): PlanRequest {
        val start = PlanRequestValidator.defaultStartDate(TODAY)
        return PlanRequest(
            name = "Test Runner plan",
            method = method,
            anchor = anchor,
            goal =
                PlanGoalInput.of(
                    planType,
                    start.plusWeeks(weeks - 1L).with(TemporalAdjusters.nextOrSame(raceDay)).toKotlinLocalDate(),
                    raceDistanceM,
                    baseWeeks ?: PlanRequestValidator.DEFAULT_BASE_WEEKS,
                    postRace,
                    vRace,
                ),
            startDate = null,
            runsPerWeek = runsPerWeek,
            unavailableDays = unavailableDays.map { kotlinx.datetime.DayOfWeek.valueOf(it.name) }.toSet(),
            longRunDay = kotlinx.datetime.DayOfWeek.valueOf(longRunDay.name),
            volumeCeiling = ceiling,
            today = TODAY.toKotlinLocalDate(),
            basis =
                ProgressionBasis(
                    currentVolume = currentVolume,
                    recentLongestRun = recentLongestRun,
                    recentRuns = recentRuns(recentLongestRun),
                ),
            downWeekEvery = downWeekEvery,
            availability = availability,
            limitedWeekdays = limitedWeekdays.mapKeys { kotlinx.datetime.DayOfWeek.valueOf(it.key.name) },
        )
    }

    /**
     * The marathon-capable athlete's Post-race request after a [raceDistanceM] race on [raceDate], the day before [start]
     * by default, with that athlete's volume as V_race and no ceiling, as the plan builder sends it (SPEC AC 108). The
     * race is among the athlete's recent runs, as the app reads a race already run.
     */
    fun postRaceRequest(
        method: TrainingMethod,
        raceDistanceM: Double,
        start: LocalDate = PlanRequestValidator.defaultStartDate(TODAY),
        runsPerWeek: Int = 5,
        raceDate: LocalDate = start.minusDays(1),
    ): PlanRequest =
        request(
            method,
            runsPerWeek = runsPerWeek,
            ceiling = null,
            recentLongestRun = athleteLongestRun(method),
            planType = PlanType.POST_RACE,
            postRace = RecoveryRace(raceDate.toKotlinLocalDate(), raceDistanceM),
            vRace = athleteVolume(method),
        ).copy(startDate = start.toKotlinLocalDate())
            .withBasis { copy(recentRuns = recentRuns + RunVolume(raceDate.toKotlinLocalDate(), raceVolume(method, raceDistanceM))) }

    /** A race of [distanceM] as [method] measures a run: its distance, or its time at the fixture anchor's VDOT. */
    private fun raceVolume(
        method: TrainingMethod,
        distanceM: Double,
    ): Double =
        when (method.volumeUnit) {
            VolumeUnit.DISTANCE_M -> distanceM
            VolumeUnit.TIME_SEC -> Vdot.raceTimeSec(AnchorSelector.anchorVdot(FIVE_K_ANCHOR), distanceM)
        }

    /**
     * The marathon-capable athlete's request: [runs] a week on the weekdays not [unavailable], [weeks] weeks to a race on
     * [raceDay], the ceiling [ceilingFactor] × their volume (capped at [GENEROUS_CEILING]), down weeks every
     * [downWeekEvery] or Off, and the given [availability] and [limitedWeekdays].
     */
    fun athleteRequest(
        method: TrainingMethod,
        runs: Int = 5,
        weeks: Int = 12,
        ceilingFactor: Double = 1.0,
        downWeekEvery: Int? = null,
        availability: PlanAvailability = PlanAvailability.NONE,
        limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
        unavailable: Set<DayOfWeek> = emptySet(),
        raceDay: DayOfWeek = DayOfWeek.SATURDAY,
        longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
    ): PlanRequest =
        request(
            method,
            weeks = weeks,
            runsPerWeek = runs,
            unavailableDays = unavailable,
            longRunDay = longRunDay,
            raceDay = raceDay,
            currentVolume = athleteVolume(method),
            recentLongestRun = athleteLongestRun(method),
            ceiling = minOf(ceilingFactor * athleteVolume(method), GENEROUS_CEILING),
            downWeekEvery = downWeekEvery,
            availability = availability,
            limitedWeekdays = limitedWeekdays,
        )

    /**
     * [steps] with every pace at the whole seconds its workout text writes (`9:21/mi-10:24/mi`), as intervals.icu reads
     * the workout back (QA-3).
     */
    fun atWirePaces(steps: List<StepNode>): List<StepNode> =
        steps.map { node ->
            when (node) {
                is RepeatBlock -> node.copy(steps = atWirePaces(node.steps).map { it as LeafStep })
                is LeafStep -> node.copy(pace = node.pace?.let(::atWirePace))
            }
        }

    private fun atWirePace(band: PaceBand): PaceBand {
        val (fast, slow) =
            band.wireText().split("-").map { end ->
                end.removeSuffix("/mi").split(":").let { (m, s) -> m.toDouble() * SECONDS_PER_MINUTE + s.toDouble() }
            }
        return PaceBand(fast, slow)
    }

    /** [request]'s validated spec; the request must validate Ok. */
    fun spec(request: PlanRequest): PlanSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "$request").spec

    /** The plan for [request] as the plan builder generates it: validated, which it must be Ok, then generated. */
    fun generate(request: PlanRequest): GeneratedPlan = PlanGenerator.generate(spec(request))

    /** The plan for [request] and the plan for the same spec without its availability. */
    fun plans(request: PlanRequest): Pair<GeneratedPlan, GeneratedPlan> {
        val spec = spec(request)
        return PlanGenerator.generate(spec) to PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE))
    }

    /**
     * [block] on [request]'s spec started on each weekday of the default start's week, validated as the builder would,
     * as a plan without a race needs: its weeks depend on its lead-in.
     */
    fun forEachValidatedStartWeekday(
        request: PlanRequest,
        block: (PlanSpec) -> Unit,
    ) = DayOfWeek.entries.forEach { block(spec(request.copy(startDate = day(0, it).toKotlinLocalDate()))) }

    /** Every date of [ranges] at [availability], with [capSec] for a LIMITED day. */
    fun away(
        vararg ranges: ClosedRange<LocalDate>,
        availability: Availability = Availability.UNAVAILABLE,
        capSec: Int? = null,
    ): PlanAvailability =
        PlanAvailability(
            ranges
                .flatMap { range -> generateSequence(range.start) { it.plusDays(1) }.takeWhile { it <= range.endInclusive }.toList() }
                .associate { it.toKotlinLocalDate() to DayAvailability(availability, capSec) },
        )

    /**
     * The validated spec of a [weeks]-week [method] plan for an athlete at [current] with a [longest] recent run,
     * an [established] prior volume and, when [edited], a hand-typed current volume.
     */
    fun rampSpec(
        current: Double,
        longest: Double?,
        runs: Int,
        ceiling: Double,
        weeks: Int,
        method: TrainingMethod = DanielsMethod(),
        edited: Boolean = false,
        established: Double? = null,
    ): PlanSpec =
        spec(
            request(method, weeks = weeks, runsPerWeek = runs, ceiling = ceiling, currentVolume = current, recentLongestRun = longest)
                .withBasis { copy(currentVolumeEdited = edited, establishedVolume = established) },
        )

    /** [request]'s minimum ceiling on the validator's grid; the request must have one. */
    fun minimumCeiling(request: PlanRequest): Double =
        checkNotNull(PlanRequestValidator.minimumCeiling(spec(request.copy(volumeCeiling = GENEROUS_CEILING)))) {
            "No ceiling fits $request"
        }

    /**
     * [block] on [base], a Monday-start spec, and on [base] started each later weekday of its first week, Tuesday to
     * Sunday, so the plan opens with a partial lead-in week. The copies bypass the validator.
     */
    fun forEachStartWeekday(
        base: PlanSpec,
        block: (PlanSpec) -> Unit,
    ) {
        require(base.startDate.dayOfWeek == kotlinx.datetime.DayOfWeek.MONDAY) { "Base start ${base.startDate} is not a Monday" }
        DayOfWeek.entries.forEach {
            block(
                base.copy(
                    startDate =
                        base.startDate
                            .toJavaLocalDate()
                            .with(TemporalAdjusters.nextOrSame(it))
                            .toKotlinLocalDate(),
                ),
            )
        }
    }

    /** The plan for [request] with its ceiling set to [ceilingFactor] × the plan's minimum ceiling. */
    fun plan(
        request: PlanRequest,
        ceilingFactor: Double,
    ): GeneratedPlan = PlanGenerator.generate(spec(request.copy(volumeCeiling = minimumCeiling(request) * ceilingFactor)))

    /** The plan for [request] at the absolute weekly [ceiling]. */
    fun planAt(
        request: PlanRequest,
        ceiling: Double,
    ): GeneratedPlan = PlanGenerator.generate(spec(request.copy(volumeCeiling = ceiling)))

    /**
     * A generated leaf's zone as [WorkoutClassifier.leafZone] reads it back; null when the leaf has no pace or a pace
     * outside [bands], such as the race band.
     */
    fun zoneOf(
        leaf: LeafStep,
        bands: MethodBands,
    ): Zone? = if (leaf.pace == null || leaf.pace !in bands.all()) null else WorkoutClassifier.leafZone(leaf)

    /** Volume in [unit] of [workout]'s leaves in [zone]. */
    fun zoneVolume(
        workout: PlannedWorkout,
        zone: Zone,
        bands: MethodBands,
        unit: VolumeUnit,
    ): Double = WorkoutDoc(workout.steps).leaves().filter { zoneOf(it, bands) == zone }.sumOf { it.volume(unit) }

    fun leaves(workout: PlannedWorkout): List<LeafStep> = WorkoutDoc(workout.steps).leaves()

    /** [workout]'s volume in [unit] summed from its leaves, repeats expanded, independently of the generator's figure. */
    fun stepVolume(
        workout: PlannedWorkout,
        unit: VolumeUnit,
    ): Double = leaves(workout).sumOf { it.volume(unit) }

    /**
     * The per-run guard (2a AC 56) of each of [plan]'s weeks, from its spec and steps: [ProgressionRule.perRunLimit] of
     * the spec's recent-run baseline and the longest run of the full weeks before it. A down week counts as the week it
     * replaced, as [off], the same spec with down weeks Off, holds it (SPEC AC 95, 99); the lead-in never counts.
     */
    fun perRunGuards(
        plan: GeneratedPlan,
        off: GeneratedPlan = plan,
    ): List<Double> {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val baseline =
            ProgressionRule.baselineRun(
                spec.basis.recentLongestRun,
                spec.currentVolume,
                spec.runsPerWeek,
                spec.basis.currentVolumeEdited,
                ProgressionRule.volumeStep(unit),
                method.easyRunMinimum,
            )
        var earlier = 0.0
        return plan.weeks.map { week ->
            val guard = ProgressionRule.perRunLimit(baseline, earlier, step)
            val source = if (week.downWeek) off else plan
            val runs = source.workouts.filter { it.weekIndex == week.index && it.kind != WorkoutKind.RACE }
            if (week.index >= spec.leadInWeeks) earlier = maxOf(earlier, runs.maxOfOrNull { stepVolume(it, unit) } ?: 0.0)
            guard
        }
    }

    /**
     * [target], a full week's progression target, as a Daniels plan holds it ([DanielsBands]): a plan of under 4 runs
     * stays under the Upper band, or at its current volume once in it, and no run is past the plan's longest run
     * ([maxRun]), so its runs hold at most that each. Every other method's target as it is.
     */
    fun bandedTarget(
        spec: PlanSpec,
        bands: MethodBands,
        target: Double,
    ): Double {
        if (spec.method.id != MethodId.DANIELS) return target
        return minOf(bandVolume(spec, target), spec.runsPerWeek * maxRun(spec, bands))
    }

    /** The volume a Daniels week of [target] reads its band from: under 40 mi for a plan of under 4 runs not yet in it. */
    fun bandVolume(
        spec: PlanSpec,
        target: Double,
    ): Double {
        if (spec.runsPerWeek >= DanielsBands.UPPER_SHARE_MIN_RUNS) return target
        val unit = ProgressionRule.roundingUnit(spec.method.volumeUnit, spec.distanceUnit)
        return minOf(target, maxOf(DanielsBands.UPPER_FROM_M - unit, spec.currentVolume))
    }

    /** Whether a Daniels week of [target] is in the Upper band. */
    fun upperBand(
        spec: PlanSpec,
        target: Double,
    ): Boolean = spec.method.id == MethodId.DANIELS && bandVolume(spec, target) >= DanielsBands.UPPER_FROM_M - 1e-6

    /**
     * The longest run, in whole units, a Daniels plan holds ([DanielsBands.maxRun]): 150 minutes at the slow end of the
     * E band, or the current volume's even share where that is longer.
     */
    fun maxRun(
        spec: PlanSpec,
        bands: MethodBands,
    ): Double {
        val unit = ProgressionRule.roundingUnit(spec.method.volumeUnit, spec.distanceUnit)
        return maxOf(
            VolumeMath.wholeUnits(DanielsBands.paceMaxRun(bands.e.slowSecPerMi), unit),
            VolumeMath.ceilUnits(spec.currentVolume / spec.runsPerWeek, unit),
        ) * unit
    }

    /**
     * No plan-check finding on [plan] (SPEC AC 178), no FAIL in its pre-write checks (AC 179), and no run, a session's
     * included, past the spike guard ([assertNoRunSpikes]), which the checks hold sessions to as advice only.
     */
    fun assertIntentHolds(plan: GeneratedPlan) {
        val findings = RulesEngine.planChecks(plan, TODAY.toKotlinLocalDate()).mapNotNull { it.finding }
        assertEquals(emptyList(), findings.map { "${it.ruleId}: ${it.reason}" }, "AC 178 plan checks")
        assertEquals(emptyList(), PlanVerifier.preWrite(plan, TODAY.toKotlinLocalDate()).failing, "AC 179 pre-write checks")
        assertNoRunSpikes(plan)
    }

    /**
     * Every run of [plan] but its race within 1.3 times the longest run in the 30 days before it, read from the steps:
     * the runs its basis records and, in a distance plan, a Post-race plan's race, then the plan's own runs by date.
     */
    fun assertNoRunSpikes(plan: GeneratedPlan) {
        val unit = plan.spec.method.volumeUnit
        val history = RunSpikeGuard.withPostRace(plan.spec.basis.recentRuns, plan.intent, unit).toMutableList()
        for (run in plan.workouts.filter { it.kind != WorkoutKind.RACE }.sortedBy { it.date }) {
            val volume = stepVolume(run, unit)
            val limit = RunSpikeGuard.limit(run.date, history)
            kotlin.test.assertTrue(limit == null || volume <= limit + EPSILON, "spike guard: ${run.date} ${run.name} $volume over $limit")
            history += RunVolume(run.date, volume)
        }
    }

    /**
     * [plan] hand-edited so the run on [date] is [volume] in its method's unit: the workout there keeps its other steps
     * with its first step's amount changed, or an easy run is added on a day without one.
     */
    fun withRun(
        plan: GeneratedPlan,
        date: LocalDate,
        volume: Double,
    ): GeneratedPlan {
        val distance = plan.spec.method.volumeUnit == VolumeUnit.DISTANCE_M
        val amount = { leaf: LeafStep ->
            if (distance) leaf.copy(distanceM = volume, distanceUnit = DistanceUnit.MI) else leaf.copy(durationSec = volume.roundToInt())
        }
        val existing = plan.workouts.firstOrNull { it.date == date.toKotlinLocalDate() }
        val steps =
            existing?.steps?.let { listOf(amount(it.first() as LeafStep)) + it.drop(1) }
                ?: listOf(amount(LeafStep(StepLabels.EASY, null, null, null, plan.bands.e, StepIntensity.ACTIVE)))
        val day = ChronoUnit.DAYS.between(plan.spec.folderStart.toJavaLocalDate(), date).toInt()
        val run =
            PlannedWorkout(
                day = day,
                date = date.toKotlinLocalDate(),
                weekIndex = day / DayOfWeek.entries.size,
                kind = existing?.kind ?: WorkoutKind.EASY,
                steps = steps,
                name = existing?.name ?: "Easy run",
                description = WorkoutEncoder.encode(steps),
                volume = WorkoutDoc(steps).leaves().sumOf { it.volume(plan.spec.method.volumeUnit) },
            )
        return plan.copy(workouts = (plan.workouts.filter { it.date != date.toKotlinLocalDate() } + run).sortedBy { it.day })
    }

    /**
     * Every suggestion on [plan] as the plan builder's checks read it (`RulesEngine.planChecks`), but judged with
     * [intent], the race on [raceDate] and the athlete's [spans], its workouts read as [written].
     */
    fun analyse(
        plan: GeneratedPlan,
        intent: PlanIntent,
        raceDate: LocalDate? = plan.spec.raceDate?.toJavaLocalDate(),
        spans: List<CalendarSpan> = emptyList(),
        written: List<PlanWorkout> = plan.written(),
    ): List<Suggestion> {
        val spec = plan.spec
        return RulesEngine.analyse(
            AnalysisInput(
                today = TODAY.toKotlinLocalDate(),
                plan =
                    WorkoutClassifier.classify(
                        plan.previewFolder,
                        written,
                        spec.method,
                        raceDate?.toKotlinLocalDate(),
                        requestedStartDate = spec.startDate,
                    ),
                methodKnown = true,
                runsPerWeek = spec.runsPerWeek,
                volumeCeiling = spec.volumeCeiling,
                activities = emptyList(),
                activitiesFrom = TODAY.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = raceDate?.toKotlinLocalDate(),
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                athleteBasis = spec.basis,
                planBasis = spec.basis,
                planIntent = intent,
                calendarSpans = spans,
            ),
        )
    }

    /**
     * Week [weekIndex]'s volume in [unit] as planned: from its workouts' leaves, a run carrying hill sprints at the whole
     * [ProgressionRule.roundingUnit]s it was planned at, as the reps ride inside them (SPEC AC 35, 112, 115).
     */
    fun plannedWeekVolume(
        plan: GeneratedPlan,
        weekIndex: Int,
        unit: VolumeUnit,
    ): Double {
        val whole = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        return plan.workouts.filter { it.weekIndex == weekIndex }.sumOf { workout ->
            val volume = stepVolume(workout, unit)
            if (leaves(workout).any { it.hasLabel(StepLabels.HILL_SPRINTS) }) ceil(volume / whole - EPSILON) * whole else volume
        }
    }

    /** Week [weekIndex]'s volume in [unit] from its workouts' leaves. */
    fun weekStepVolume(
        plan: GeneratedPlan,
        weekIndex: Int,
        unit: VolumeUnit,
    ): Double = plan.workouts.filter { it.weekIndex == weekIndex }.sumOf { stepVolume(it, unit) }

    /** [plan]'s normal easy run: its peak week's longest easy run, in the method's unit, from its steps. */
    fun normalEasy(plan: GeneratedPlan): Double {
        val unit = plan.spec.method.volumeUnit
        return plan.workouts
            .filter { it.weekIndex == plan.spec.peakWeekIndex && it.kind == WorkoutKind.EASY }
            .maxOf { stepVolume(it, unit) }
    }

    /**
     * A Copeland race week's budget (Copeland NSM Tables 3.3 and 3.5; the 5K's normal week, ch. 4): [plan]'s normal
     * training week, its peak, less the taper's cuts to its [normalEasy] run, the race not counted; null for a race week
     * of another shape.
     */
    fun copelandBudget(plan: GeneratedPlan): Double? {
        val cuts = checkNotNull(plan.spec.taper).raceWeek.easyCuts ?: return null
        return weekStepVolume(plan, plan.spec.peakWeekIndex, plan.spec.method.volumeUnit) - cuts.sum() * normalEasy(plan)
    }
}

/** This request with its progression basis changed by [change]. */
fun PlanRequest.withBasis(change: ProgressionBasis.() -> ProgressionBasis): PlanRequest = copy(basis = basis.change())

/** This spec with its progression basis changed by [change]; its current volume stays [PlanSpec.currentVolume]. */
fun PlanSpec.withBasis(change: ProgressionBasis.() -> ProgressionBasis): PlanSpec = copy(basis = basis.change())

/**
 * This spec as for a runner who ran a whole week's [currentVolume][PlanSpec.currentVolume] in one run the day before it
 * starts: no run of its first weeks passes 1.3 times that, so the spike guard leaves them as without it.
 */
fun PlanSpec.withLongRecentRun(): PlanSpec {
    val run = RunVolume(startDate.minus(1, kotlinx.datetime.DateTimeUnit.DAY), currentVolume)
    return withBasis { copy(recentRuns = listOf(run)) }
}
