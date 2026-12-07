package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The taper by race distance and method (docs/DOMAIN.md "Taper by race distance"), each expectation stated here rather
 * than read from the plan's own taper: how many weeks each plan tapers, its peak and its taper shares; race week judged
 * by its training; a Singles marathon's taper sized from its peak; Copeland's race weeks; Daniels' 5K and 10K race week.
 */
class TaperByDistanceTest {
    private val daniels = DanielsMethod()
    private val singles = SinglesMethod()

    /** A race of [raceDistanceM] on [raceDay] tapers over [weeks] weeks before race week, the [exact] shares of the peak. */
    data class Case(
        val method: TrainingMethod,
        val raceDistanceM: Double,
        val raceDay: DayOfWeek,
        val weeks: Int,
        val exact: List<Double> = emptyList(),
        val hours: Double? = null,
    ) {
        override fun toString() = "${method.id} $raceDistanceM m $raceDay${hours?.let { " $it h" }.orEmpty()}"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `each plan peaks the expected weeks before race week and tapers at the expected shares (TEST-1)`(case: Case) {
        val plan = athletePlan(case.method, case.raceDistanceM, case.raceDay, case.hours)
        val spec = plan.spec
        val raceWeek = spec.weeks - 1
        val peak = raceWeek - 1 - case.weeks

        assertEquals(case.weeks, checkNotNull(spec.taper).weeks, "taper weeks")
        assertEquals(case.weeks, plan.intent.taperWeeks, "the intent's taper weeks")
        assertEquals(peak, spec.peakWeekIndex, "peak week")
        assertEquals(listOf(peak), plan.weeks.filter { it.phase == PlanPhaseName.PEAK }.map { it.index }, "PEAK phase")
        assertEquals(List(case.weeks + 1) { PlanPhaseName.TAPER }, plan.weeks.drop(peak + 1).map { it.phase }, "TAPER phases")
        val rounding = ProgressionRule.volumeStep(spec.method.volumeUnit)
        case.exact.forEachIndexed { i, share ->
            assertEquals(share * plan.weekVolume(peak), plan.weekVolume(peak + 1 + i), rounding, "taper week ${i + 1} at $share")
        }
    }

    @ParameterizedTest(name = "{0} runs, {1} mi, {2} weeks")
    @CsvSource("3, 15, 8", "3, 15, 9", "3, 15, 10", "4, 14, 8", "4, 14, 9", "4, 14, 10", "3, 18, 6", "4, 18, 6", "5, 18, 6")
    fun `a Daniels half from 14 to 18 mi a week validates, race week judged by its training without the race (COR-1)`(
        runs: Int,
        miles: Int,
        weeks: Int,
    ) {
        val request = PlanFixtures.requestAtMiles(daniels, miles, weeks, runs, HALF_MARATHON_M)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "$request").spec
        val plan = PlanGenerator.generate(spec)
        val raceWeek = spec.weeks - 1

        assertEquals(1, checkNotNull(spec.taper).weeks)
        assertTrue(training(plan, raceWeek) < training(plan, raceWeek - 1), "race week ${training(plan, raceWeek)}")
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Singles marathon tapers from the peak it builds, so a start just under 8 h a week tapers as one at 8 h does (COR-2)`() {
        val hours = { h: Double -> h * SECONDS_PER_HOUR }
        // 18 weeks to a Saturday marathon over 5 runs under a 12 h ceiling, from each weekly start.
        val spec = { start: Double ->
            PlanFixtures.spec(
                PlanFixtures.request(
                    singles,
                    weeks = 18,
                    raceDistanceM = MARATHON_M,
                    ceiling = hours(12.0),
                    currentVolume = hours(start),
                    recentLongestRun = PlanFixtures.athleteLongestRun(singles),
                ),
            )
        }
        val starts = listOf(3.0, 6.0, 7.0, 7.9, 8.0)
        // The peak of each plan built with race week its only taper week, which the taper is sized from.
        val peaks = starts.associateWith { PlanGenerator.peakVolume(spec(it).copy(taperLoad = 0.0)) }
        val weeks = starts.associateWith { checkNotNull(spec(it).taper).weeks }

        assertTrue(peaks.getValue(7.9) >= hours(10.0) && peaks.getValue(8.0) >= hours(10.0), "$peaks")
        assertEquals(1, weeks.getValue(7.9), "7.9 h: $peaks")
        assertEquals(1, weeks.getValue(8.0), "8.0 h: $peaks")
        assertEquals(1, PlanGenerator.generate(spec(7.9)).intent.taperWeeks)
        // A higher peak never tapers shorter; a plan peaking at 6 h or less tapers in race week alone.
        for (a in starts) {
            for (b in starts) {
                if (peaks.getValue(a) > peaks.getValue(b)) assertTrue(weeks.getValue(a) >= weeks.getValue(b), "$a h vs $b h: $peaks $weeks")
            }
        }
        val low =
            PlanFixtures.spec(
                PlanFixtures.request(singles, weeks = 18, raceDistanceM = MARATHON_M, ceiling = hours(5.0), currentVolume = hours(3.0)),
            )
        assertEquals(0, checkNotNull(low.taper).weeks)
    }

    @Test
    fun `a Singles marathon's taper from its own peak is the same each time and only lengthens as the ceiling rises (COR-2)`() {
        val hours = { h: Double -> h * SECONDS_PER_HOUR }
        // 18 weeks to a Saturday marathon over 5 runs from 7 h a week, under ceilings from 7 h to 12 h by quarter hours.
        val spec = { ceiling: Double ->
            PlanFixtures.spec(
                PlanFixtures.request(
                    singles,
                    weeks = 18,
                    raceDistanceM = MARATHON_M,
                    ceiling = hours(ceiling),
                    currentVolume = hours(7.0),
                    recentLongestRun = PlanFixtures.athleteLongestRun(singles),
                ),
            )
        }
        val ceilings = (0..20).map { 7.0 + it * 0.25 }
        val weeks =
            ceilings.map { ceiling ->
                val first = spec(ceiling)
                val again = spec(ceiling)
                val plan = PlanGenerator.generate(first)
                assertEquals(first.taper, again.taper, "$ceiling h")
                assertEquals(plan, PlanGenerator.generate(again), "$ceiling h")
                assertEquals(checkNotNull(first.taper).weeks, plan.intent.taperWeeks, "$ceiling h")
                PlanFixtures.assertIntentHolds(plan)
                checkNotNull(first.taper).weeks
            }

        assertEquals(weeks.sorted(), weeks, "taper weeks by ceiling: ${ceilings.zip(weeks)}")
        assertEquals(listOf(0, 1), weeks.distinct(), "taper weeks by ceiling: ${ceilings.zip(weeks)}")
    }

    @ParameterizedTest(name = "{0} runs")
    @ValueSource(ints = [5, 6, 7])
    fun `a Singles 10K race week runs Table 3_3, a normal session, the sharpener 3 days out and the last easy runs cut (COR-3)`(runs: Int) {
        val plan = athletePlan(singles, TEN_K_M, DayOfWeek.SUNDAY, runs = runs)
        val week = raceWeek(plan)

        assertEquals(0, checkNotNull(plan.spec.taper).weeks)
        assertSharpener(plan, week, plan.bands.subT6)
        assertEasyCuts(plan, week, cuts = listOf(0.4, 0.3))
        assertWithinCopelandBudget(plan, week)
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0} runs")
    @ValueSource(ints = [6, 7])
    fun `a Singles half race week runs Table 3_5, its sharpener around marathon pace and the last three easy runs cut (COR-3)`(runs: Int) {
        // Six runs or more, so race week has three easy runs to cut.
        val plan = athletePlan(singles, HALF_MARATHON_M, DayOfWeek.SUNDAY, runs = runs)
        val week = raceWeek(plan)

        assertEquals(0, checkNotNull(plan.spec.taper).weeks)
        // The method's slowest band, the 10-minute reps' 30K pace, stands for marathon pace.
        assertSharpener(plan, week, plan.bands.subT10)
        assertEasyCuts(plan, week, cuts = listOf(0.4, 0.4, 0.2))
        assertWithinCopelandBudget(plan, week)
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0} runs")
    @ValueSource(ints = [5, 6, 7])
    fun `a Singles 5K race week is a normal week whose race takes one of its sub-T days, with no taper (COR-3)`(runs: Int) {
        val plan = athletePlan(singles, FIVE_K_M, DayOfWeek.SUNDAY, runs = runs)
        val week = raceWeek(plan)
        val sessions = week.filter { it.kind == WorkoutKind.QUALITY }
        val normal = longestEasy(plan, plan.spec.peakWeekIndex)

        assertEquals(0, checkNotNull(plan.spec.taper).weeks)
        assertEquals(schedule(plan.spec).qualityDays.size - 1, sessions.size, "the race takes one sub-T day: $week")
        sessions.forEach { s ->
            assertTrue(daysBefore(plan, s) >= singles.qualityMinDaysBeforeRace, "$s")
            assertEquals(1, s.steps.count { it is RepeatBlock }, "a normal session: $s")
        }
        assertTrue(week.none { it.kind == WorkoutKind.LONG }, "$week")
        week.filter { it.kind == WorkoutKind.EASY }.forEach { assertEquals(normal, it.volume, 1e-6, "an easy run as normal: $it") }
        assertWithinCopelandBudget(plan, week)
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0} runs")
    @ValueSource(ints = [5, 6, 7])
    fun `a Singles 5K race week keeps the normal long run, as built, on its day 2 or more days before the race (RR-1)`(runs: Int) {
        val plan = athletePlan(singles, FIVE_K_M, DayOfWeek.SUNDAY, runs = runs, longRunDay = DayOfWeek.FRIDAY)
        val week = raceWeek(plan)
        val long = week.single { it.kind == WorkoutKind.LONG }
        val peakLong = plan.workouts.single { it.weekIndex == plan.spec.peakWeekIndex && it.kind == WorkoutKind.LONG }
        val sessions = week.filter { it.kind == WorkoutKind.QUALITY }

        assertEquals(DayOfWeek.FRIDAY to 2L, long.date.toJavaLocalDate().dayOfWeek to daysBefore(plan, long))
        // Built as in a normal week, not capped as an easy run.
        assertEquals(peakLong.steps, long.steps)
        assertTrue(long.volume > longestEasy(plan, plan.spec.peakWeekIndex), "$long")
        assertEquals(runs, week.size, "the week's runs, the race in a session's place: $week")
        assertTrue(sessions.isNotEmpty() && sessions.size < schedule(plan.spec).qualityDays.size, "$week")
        sessions.forEach { s ->
            assertTrue(
                ChronoUnit.DAYS.between(s.date.toJavaLocalDate(), long.date.toJavaLocalDate()) !in -1L..1L,
                "a session beside the long run: $s",
            )
        }
        // The race in a session's place counts: race week is no bigger than the normal week.
        assertTrue(week.sumOf { it.volume } <= plan.weekVolume(plan.spec.peakWeekIndex) + 1e-6, "$week")
        // The plan as the analysis reads it holds the run as its long run, so rules 2 and 8 judge it.
        val analysed =
            WorkoutClassifier.classify(
                plan.previewFolder,
                plan.written(),
                singles,
                plan.spec.raceDate?.toJavaLocalDate(),
                requestedStartDate = plan.spec.startDate.toJavaLocalDate(),
            )
        assertEquals(WorkoutKind.LONG, analysed.workouts.single { it.date == long.date.toJavaLocalDate() }.kind)
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "long run {0}, race {1}")
    @CsvSource("SATURDAY, SUNDAY", "SUNDAY, SATURDAY")
    fun `a Singles 5K race week drops a long run due the day before the race or after it (RR-1)`(
        longRunDay: DayOfWeek,
        raceDay: DayOfWeek,
    ) {
        val plan = athletePlan(singles, FIVE_K_M, raceDay, longRunDay = longRunDay)
        val week = raceWeek(plan)
        val normal = longestEasy(plan, plan.spec.peakWeekIndex)

        assertTrue(plan.workouts.any { it.kind == WorkoutKind.LONG && it.date.toJavaLocalDate().dayOfWeek == longRunDay })
        assertTrue(week.none { it.kind == WorkoutKind.LONG }, "$week")
        week.filter { it.kind == WorkoutKind.EASY }.forEach { assertEquals(normal, it.volume, 1e-6, "an easy run as normal: $it") }
        assertWithinCopelandBudget(plan, week)
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Singles 5K on a Tuesday keeps the Sunday long run 2 days before it, which a 10K's 6-day window turns easy`() {
        val fiveK = athletePlan(singles, FIVE_K_M, DayOfWeek.TUESDAY)
        val tenK = athletePlan(singles, TEN_K_M, DayOfWeek.TUESDAY)
        val sundayBefore = { plan: GeneratedPlan ->
            plan.workouts.single { it.weekIndex == plan.spec.weeks - 2 && it.date.toJavaLocalDate().dayOfWeek == DayOfWeek.SUNDAY }
        }

        // The 5K's windows, 2 days, reach no day of the week before race week, so it is the peak week, its long run kept.
        assertEquals(0, checkNotNull(fiveK.spec.taper).weeks)
        assertEquals(WorkoutKind.LONG to 2L, sundayBefore(fiveK).kind to daysBefore(fiveK, sundayBefore(fiveK)))
        assertEquals(1, checkNotNull(tenK.spec.taper).weeks)
        assertEquals(WorkoutKind.EASY, sundayBefore(tenK).kind)
        PlanFixtures.assertIntentHolds(fiveK)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("5000.0", "10000.0")
    fun `a Daniels 5K or 10K tapers in race week alone, which keeps one T session about 4 days out (COR-4, COR-5)`(raceDistanceM: Double) {
        val plan = athletePlan(daniels, raceDistanceM, DayOfWeek.SATURDAY)
        val week = raceWeek(plan)
        val session = week.single { it.kind == WorkoutKind.QUALITY }
        val runDays = week.filter { it.kind != WorkoutKind.RACE }.map { daysBefore(plan, it) }
        val raceWeek = plan.spec.weeks - 1

        assertEquals(0, checkNotNull(plan.spec.taper).weeks)
        assertEquals(runDays.filter { it >= daniels.qualityMinDaysBeforeRace }.min(), daysBefore(plan, session), "$week")
        val work = PlanFixtures.leaves(session).filter { it.intensity == StepIntensity.INTERVAL }
        assertTrue(work.isNotEmpty() && work.all { it.pace == plan.bands.t }, "a T session: $session")
        assertEquals(listOf(WorkoutKind.EASY), week.filter { it !== session && it.kind != WorkoutKind.RACE }.map { it.kind }.distinct())
        assertTrue(training(plan, raceWeek) <= 0.5 * plan.weekVolume(raceWeek - 1) + ProgressionRule.volumeStep(VolumeUnit.DISTANCE_M))
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("21097.5", "42195.0")
    fun `a Daniels half or marathon race week holds easy runs only, after its taper weeks (COR-4)`(raceDistanceM: Double) {
        val plan = athletePlan(daniels, raceDistanceM, DayOfWeek.SATURDAY)

        assertEquals(listOf(WorkoutKind.EASY), raceWeek(plan).filter { it.kind != WorkoutKind.RACE }.map { it.kind }.distinct())
    }

    @Test
    fun `a 3-run Singles 10K race week drops a sharpener past the normal easy run and shortens its session to it (RR-3)`() {
        // 8 mi a week over 3 runs: the normal easy run is 40 min, under the 44 min sharpener and the peak's session.
        val plan = PlanGenerator.generate(PlanFixtures.spec(PlanFixtures.requestAtMiles(singles, 8, 12, 3, TEN_K_M)))
        val week = raceWeek(plan)
        val normal = longestEasy(plan, plan.spec.peakWeekIndex)
        val session = week.single { it.kind == WorkoutKind.QUALITY }

        assertTrue(longestRun(plan, plan.spec.peakWeekIndex, WorkoutKind.QUALITY) > normal, "the peak's session is longer")
        assertTrue(normal < 44 * SECONDS_PER_MINUTE, "the sharpener does not fit: $normal")
        assertEquals(1, session.steps.count { it is RepeatBlock }, "a normal session, no sharpener: $session")
        week.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= normal + 1e-6, "$it longer than $normal") }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a 7-run Daniels 5K race week drops a T session that no rep keeps within the last week's longest easy run (RR-3)`() {
        // 12 mi a week over 7 runs: the shortest T session is longer than the last training week's longest easy run.
        val plan = PlanGenerator.generate(PlanFixtures.spec(PlanFixtures.requestAtMiles(daniels, 12, 12, 7, FIVE_K_M)))
        val week = raceWeek(plan)
        val cap = longestEasy(plan, plan.spec.weeks - 2)

        assertEquals(listOf(WorkoutKind.EASY), week.filter { it.kind != WorkoutKind.RACE }.map { it.kind }.distinct(), "$week")
        week.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= cap + 1e-6, "$it longer than $cap") }
        PlanFixtures.assertIntentHolds(plan)
    }

    /**
     * The sharpener 3 days out, else 2 (Copeland Tables 3.3, 3.5): 4 reps of 3 min at [repBand], then 2 at the race's
     * pace, each with a 1 min walk; one normal session 2 or more days before it; no long run.
     */
    private fun assertSharpener(
        plan: GeneratedPlan,
        week: List<PlannedWorkout>,
        repBand: PaceBand?,
    ) {
        val raceBand = PlanFixtures.leaves(week.single { it.kind == WorkoutKind.RACE }).single().pace
        val sessions = week.filter { it.kind == WorkoutKind.QUALITY }
        val sharpener = sessions.single { daysBefore(plan, it) in 2..3 }
        val runDays = week.filter { it.kind != WorkoutKind.RACE }.map { daysBefore(plan, it) }
        val walk = LeafStep(StepLabels.WALK, 60, null, null, plan.bands.rest, StepIntensity.REST)
        val rep = { band: PaceBand? -> LeafStep(StepLabels.SUB_T, 180, null, null, band, StepIntensity.INTERVAL) }

        assertEquals(if (3L in runDays) 3L else 2L, daysBefore(plan, sharpener))
        assertEquals(
            listOf(
                LeafStep(StepLabels.WARM_UP, 600, null, null, plan.bands.e, StepIntensity.WARMUP),
                RepeatBlock(4, listOf(rep(repBand), walk)),
                RepeatBlock(2, listOf(rep(raceBand), walk)),
                LeafStep(StepLabels.COOL_DOWN, 600, null, null, plan.bands.e, StepIntensity.COOLDOWN),
            ),
            sharpener.steps,
        )
        val normal = sessions.single { it !== sharpener }
        assertTrue(daysBefore(plan, normal) >= daysBefore(plan, sharpener) + 2, "$normal")
        assertTrue(week.none { it.kind == WorkoutKind.LONG }, "$week")
    }

    /**
     * Each easy run of race [week] the peak week's longest less the [cuts] of the last ones, nearest the race first, an
     * earlier one uncut, none under the method minimum.
     */
    private fun assertEasyCuts(
        plan: GeneratedPlan,
        week: List<PlannedWorkout>,
        cuts: List<Double>,
    ) {
        val minute = SECONDS_PER_MINUTE.toDouble()
        val longest = longestEasy(plan, plan.spec.peakWeekIndex) / minute
        val easy = week.filter { it.kind == WorkoutKind.EASY }.sortedByDescending { it.date }
        assertTrue(easy.size >= cuts.size, "$week")
        easy.forEachIndexed { fromRace, run ->
            val cut = cuts.getOrElse(fromRace) { 0.0 }
            val expected = maxOf(singles.easyRunMinimum / minute, kotlin.math.floor(longest * (1 - cut)))
            assertEquals(expected * minute, run.volume, 1e-6, "easy run ${fromRace + 1} before the race, cut $cut")
        }
    }

    /**
     * Race [week]'s runs before the race, sessions included, within its Copeland budget: the normal week, the peak, less
     * its cuts to the normal easy run, the race not counted; and none longer than the normal easy run.
     */
    private fun assertWithinCopelandBudget(
        plan: GeneratedPlan,
        week: List<PlannedWorkout>,
    ) {
        val normal = longestEasy(plan, plan.spec.peakWeekIndex)
        val cuts = checkNotNull(checkNotNull(plan.spec.taper).raceWeek.easyCuts)
        val budget = plan.weekVolume(plan.spec.peakWeekIndex) - cuts.sum() * normal
        assertTrue(training(plan, plan.spec.weeks - 1) <= budget + 1e-6, "$week")
        week.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= normal + 1e-6, "$it longer than $normal") }
    }

    /** The fixture athlete's plan over [runs] runs, at the method's volume or [hours] a week, to a [raceDistanceM] race on [raceDay]. */
    private fun athletePlan(
        method: TrainingMethod,
        raceDistanceM: Double,
        raceDay: DayOfWeek,
        hours: Double? = null,
        runs: Int = 5,
        longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
    ): GeneratedPlan =
        PlanFixtures.planAt(
            PlanFixtures.request(
                method,
                runsPerWeek = runs,
                raceDistanceM = raceDistanceM,
                raceDay = raceDay,
                longRunDay = longRunDay,
                currentVolume = hours?.let { it * SECONDS_PER_HOUR } ?: PlanFixtures.athleteVolume(method),
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            ),
            PlanFixtures.GENEROUS_CEILING,
        )

    private fun raceWeek(plan: GeneratedPlan): List<PlannedWorkout> = plan.workouts.filter { it.weekIndex == plan.spec.weeks - 1 }

    private fun daysBefore(
        plan: GeneratedPlan,
        workout: PlannedWorkout,
    ): Long = ChronoUnit.DAYS.between(workout.date.toJavaLocalDate(), plan.spec.raceDate?.toJavaLocalDate())

    /** Week [week]'s running, the race left out. */
    private fun training(
        plan: GeneratedPlan,
        week: Int,
    ): Double = plan.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.sumOf { it.volume }

    private fun longestEasy(
        plan: GeneratedPlan,
        week: Int,
    ): Double = longestRun(plan, week, WorkoutKind.EASY)

    private fun longestRun(
        plan: GeneratedPlan,
        week: Int,
        kind: WorkoutKind,
    ): Double = plan.workouts.filter { it.weekIndex == week && it.kind == kind }.maxOf { it.volume }

    companion object {
        @JvmStatic
        fun cases(): List<Case> {
            val daniels = DanielsMethod()
            val singles = SinglesMethod()
            val saturday = DayOfWeek.SATURDAY
            return listOf(
                Case(daniels, FIVE_K_M, saturday, 0),
                Case(daniels, TEN_K_M, saturday, 0),
                // A race before Saturday: its taper windows reach the week before race week, which joins the taper.
                Case(daniels, TEN_K_M, DayOfWeek.WEDNESDAY, 1),
                Case(daniels, HALF_MARATHON_M, saturday, 1, exact = listOf(0.7)),
                Case(daniels, MARATHON_M, saturday, 2, exact = listOf(0.88, 0.76)),
                Case(singles, TEN_K_M, saturday, 0),
                // A 5K's long-run window is its race week's, 2 days: only a Monday race reaches the week before.
                Case(singles, FIVE_K_M, DayOfWeek.TUESDAY, 0),
                Case(singles, FIVE_K_M, DayOfWeek.MONDAY, 1),
                Case(singles, HALF_MARATHON_M, DayOfWeek.TUESDAY, 1),
                Case(singles, MARATHON_M, saturday, 0, hours = 4.0),
                Case(singles, MARATHON_M, saturday, 1, exact = listOf(0.7), hours = 10.0),
            )
        }
    }
}
