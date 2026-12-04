package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.DayOfWeek.FRIDAY
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SATURDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.DayOfWeek.WEDNESDAY
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dated away days in the generator (SPEC AC 25, 29, 39-45, 182, 208, 209, 212), measured against the plan without them. */
class AwayPlanTest {
    /** [away] lists inclusive ranges of week offsets and weekdays from the default start's Monday. */
    data class Case(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val ceiling: Double,
        val pattern: String,
    ) {
        override fun toString() = "${method.id} runs=$runsPerWeek ceiling ×$ceiling $pattern"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `an away plan keeps every away rule from every start weekday`(case: Case) {
        val request =
            request(
                case.method,
                runs = case.runsPerWeek,
                ceilingFactor = case.ceiling,
                availability = PATTERNS.getValue(case.pattern),
                raceDay = RACE_DAYS[case.pattern] ?: SATURDAY,
            )
        val base = spec(request)

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `with Sat-Sun away a 5-run week runs only Mon, Tue and Thu at most 0_6 of its target, its long run on Thursday (AC 29, 41)`(
        method: TrainingMethod,
    ) {
        // Wednesday and Friday off leave the run days Mon, Tue, Thu, Sat and Sun, the long run on Sunday.
        val away = PlanFixtures.away(day(4, SATURDAY)..day(4, SUNDAY))
        val (plan, noAway) = plans(request(method, unavailable = setOf(WEDNESDAY, FRIDAY), availability = away))
        val week = plan.workouts.filter { it.weekIndex == 4 }

        assertEquals(listOf(MONDAY, TUESDAY, THURSDAY, SATURDAY, SUNDAY), schedule(plan.spec).runDays)
        assertEquals(listOf(MONDAY, TUESDAY, THURSDAY), week.map { it.date.dayOfWeek })
        assertTrue(volume(week) <= 0.6 * volume(noAway.workouts.filter { it.weekIndex == 4 }) + 1e-6, "AC 29 ${volume(week)}")
        assertEquals(THURSDAY, week.single { it.kind == WorkoutKind.LONG }.date.dayOfWeek, "AC 41")
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a 3-run week with one away day splits its two runs evenly within every cap (AC 39)`(method: TrainingMethod) {
        val noAwaySchedule = schedule(spec(request(method, runs = 3)))
        val awayDay = noAwaySchedule.runDays.first { it != SUNDAY }
        val (plan, noAway) = plans(request(method, runs = 3, availability = PlanFixtures.away(day(5, awayDay)..day(5, awayDay))))
        val week = plan.workouts.filter { it.weekIndex == 5 }
        val volumes = week.map { PlanFixtures.stepVolume(it, method.volumeUnit) }

        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.LONG), week.map { it.kind }.sortedBy { it.ordinal }, "$week")
        assertEquals(volumes[0], volumes[1], ProgressionRule.roundingUnit(method.volumeUnit) + 1e-6, "$volumes")
        assertTrue(method.longRunPassesShare(volumes.max(), volumes), "$volumes")
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a week left one run holds one easy run, and a week with every run day away holds none (AC 40)`(method: TrainingMethod) {
        val runDays = schedule(spec(request(method, runs = 3))).runDays
        val (first, second) = runDays.take(2)
        val away = PlanFixtures.away(day(3, first)..day(3, first), day(3, second)..day(3, second), day(6, MONDAY)..day(6, SUNDAY))
        val (plan, noAway) = plans(request(method, runs = 3, availability = away))

        val oneLeft = plan.workouts.filter { it.weekIndex == 3 }
        assertEquals(listOf(WorkoutKind.EASY to runDays[2]), oneLeft.map { it.kind to it.date.dayOfWeek })
        assertEquals(emptyList(), plan.workouts.filter { it.weekIndex == 6 })
        assertAwayPlan(plan, noAway)
    }

    @Test
    fun `an away quality day moves the session to another free run day, and a week without room drops it (AC 42)`() {
        val method = SinglesMethod()
        val sessionDays = schedule(spec(request(method))).qualityDays
        // Week 5 loses one session day; week 6 keeps two run days, the long run and an easy run, so no session.
        val keep = schedule(spec(request(method))).runDays.filter { it == SUNDAY || it == sessionDays.first() }
        val week6 = schedule(spec(request(method))).runDays - keep.toSet()
        val away =
            PlanFixtures.away(
                day(5, sessionDays.first())..day(5, sessionDays.first()),
                *week6.map { day(6, it)..day(6, it) }.toTypedArray(),
            )
        val (plan, noAway) = plans(request(method, availability = away))
        val sessions = { p: GeneratedPlan, week: Int -> p.workouts.filter { it.weekIndex == week && it.kind == WorkoutKind.QUALITY } }

        assertEquals(sessions(noAway, 5).size, sessions(plan, 5).size, "${sessions(plan, 5)}")
        assertTrue(sessions(plan, 5).none { it.date.dayOfWeek == sessionDays.first() })
        // The moved sessions are spaced as the schedule spaces them, round the long run, on the days left.
        val open = schedule(plan.spec).runDays - setOf(sessionDays.first(), SUNDAY)
        assertEquals(pickSpaced(open, sessions(plan, 5).size, setOf(SUNDAY)), sessions(plan, 5).map { it.date.dayOfWeek })
        assertEquals(emptyList(), sessions(plan, 6))
        assertEquals(
            setOf(WorkoutKind.LONG, WorkoutKind.EASY),
            plan.workouts
                .filter { it.weekIndex == 6 }
                .map { it.kind }
                .toSet(),
        )
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `an away day in the peak week leaves the taper targets at shares of the unscaled peak (AC 43, 44)`(method: TrainingMethod) {
        val (plan, noAway) = plans(request(method, availability = PlanFixtures.away(day(8, TUESDAY)..day(8, WEDNESDAY))))
        val peak = plan.spec.peakWeekIndex
        val volumes = { p: GeneratedPlan -> (0 until p.spec.weeks).map { PlanFixtures.weekStepVolume(p, it, method.volumeUnit) } }
        val rounding = ProgressionRule.volumeStep(method.volumeUnit)

        assertEquals(8, peak)
        assertTrue(volumes(plan)[peak] < volumes(noAway)[peak], "the peak is scaled")
        assertEquals(TAPER_SHARES[0] * volumes(noAway)[peak], volumes(plan)[peak + 1], rounding, "AC 44 week F-2")
        assertEquals(volumes(noAway).subList(peak + 1, peak + 3), volumes(plan).subList(peak + 1, peak + 3), "AC 44 taper weeks")
        assertAwayPlan(plan, noAway)
    }

    @Test
    fun `a Daniels 12-week plan with Tue-Thu of the first taper week away keeps its taper windows and its race (AC 45)`() {
        val method = DanielsMethod()
        val (plan, noAway) = plans(request(method, availability = PlanFixtures.away(day(9, TUESDAY)..day(9, THURSDAY))))
        val spec = plan.spec
        val week = plan.workouts.filter { it.weekIndex == spec.peakWeekIndex + 1 }
        val daysBefore = { w: PlannedWorkout -> ChronoUnit.DAYS.between(w.date, spec.raceDate) }

        assertEquals(spec.peakWeekIndex + 1, 9)
        assertTrue(week.none { it.date.dayOfWeek in TUESDAY..THURSDAY }, "$week")
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.all { daysBefore(it) >= method.qualityMinDaysBeforeRace })
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.LONG }.all { daysBefore(it) >= method.longRunMinDaysBeforeRace })
        assertTrue(volume(week) <= TAPER_SHARES[0] * noAway.weekVolume(spec.peakWeekIndex) + 1e-6, "${volume(week)}")
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `before a Monday race the long run and session moved off F-1's away days keep their taper windows (AC 25, 45)`(
        method: TrainingMethod,
    ) {
        val noAwaySpec = spec(request(method, raceDay = MONDAY))
        val f1 = noAwaySpec.peakWeekIndex + 2
        val sessionDay = schedule(noAwaySpec).qualityDays.first()
        // The long-run day and a session day away: both move to days 1 to 5 before the race, inside their windows.
        val away = PlanFixtures.away(day(f1, SUNDAY)..day(f1, SUNDAY), day(f1, sessionDay)..day(f1, sessionDay))
        val (plan, noAway) = plans(request(method, raceDay = MONDAY, availability = away))
        val daysBefore = { w: PlannedWorkout -> ChronoUnit.DAYS.between(w.date, plan.spec.raceDate) }

        assertEquals(10, f1)
        assertEquals(MONDAY, plan.spec.raceDate.dayOfWeek)
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.LONG }.all { daysBefore(it) >= method.longRunMinDaysBeforeRace })
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.all { daysBefore(it) >= method.qualityMinDaysBeforeRace })
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `an away long-run day between two run days moves the long run to the earlier (AC 41)`(method: TrainingMethod) {
        // Saturday and Sunday off leave Monday to Friday as the run days, the long run on Wednesday: Tuesday and Thursday tie.
        val away = PlanFixtures.away(day(4, WEDNESDAY)..day(4, WEDNESDAY))
        val (plan, noAway) = plans(request(method, unavailable = setOf(SATURDAY, SUNDAY), longRunDay = WEDNESDAY, availability = away))

        assertEquals(listOf(MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY), schedule(plan.spec).runDays)
        val long = plan.workouts.single { it.weekIndex == 4 && it.kind == WorkoutKind.LONG }
        assertEquals(TUESDAY, long.date.dayOfWeek)
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a low-volume 3-run week with a run day away keeps the one run its volume holds, and the plan is built (COR-2)`(
        method: TrainingMethod,
    ) {
        // 45 min, or 2.5 mi, over 3 runs: the two runs left share two-thirds of it, under two 20 min or 1 mi minima.
        val current = if (method.volumeUnit == VolumeUnit.TIME_SEC) 45.0 * SECONDS_PER_MINUTE else 2.5 * METERS_PER_MILE
        val plain = PlanFixtures.request(method, runsPerWeek = 3, raceDistanceM = FIVE_K_M, ceiling = null, currentVolume = current)
        val ceiling = PlanRequestValidator.defaultCeiling(plain)
        val awayDay = schedule(spec(plain.copy(volumeCeiling = ceiling))).runDays.first { it != SUNDAY }
        val away = PlanFixtures.away(*(0..3).map { day(it, awayDay)..day(it, awayDay) }.toTypedArray())

        val spec = spec(plain.copy(volumeCeiling = ceiling, availability = away))
        val plan = PlanGenerator.generate(spec)

        assertEquals(listOf(WorkoutKind.EASY), plan.workouts.filter { it.weekIndex == 0 }.map { it.kind })
        assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
    }

    @Test
    fun `a Singles week left five of its six run days keeps at most the two sessions five runs allow (COR-3)`() {
        val method = SinglesMethod()
        val sessions = { p: GeneratedPlan, week: Int -> p.workouts.count { it.weekIndex == week && it.kind == WorkoutKind.QUALITY } }
        val full = PlanGenerator.generate(spec(request(method, runs = 6)))
        val week = (0 until full.spec.weeks).first { sessions(full, it) == 3 }
        val easy = full.workouts.first { it.weekIndex == week && it.kind == WorkoutKind.EASY }
        val easyDay = easy.date.dayOfWeek

        val (plan, noAway) = plans(request(method, runs = 6, availability = PlanFixtures.away(day(week, easyDay)..day(week, easyDay))))

        assertEquals(3, sessions(noAway, week))
        assertEquals(2, sessions(plan, week), "${plan.workouts.filter { it.weekIndex == week }}")
        assertAwayPlan(plan, noAway)
    }

    @Test
    fun `no down week falls in or right after a week holding an away day, and the next candidate is placed (AC 96)`() {
        // Full weeks 4 and 7 (indexes 3 and 6 from a Monday start) each hold an away Tuesday.
        val away = PlanFixtures.away(day(3, TUESDAY)..day(3, TUESDAY), day(6, TUESDAY)..day(6, TUESDAY))
        val spec = spec(request(DanielsMethod(), weeks = 18, downWeekEvery = 3, availability = away))
        val plan = PlanGenerator.generate(spec)
        val awayOnly = PlanGenerator.generate(spec.copy(downWeekEvery = null))
        val workouts = { p: GeneratedPlan, index: Int -> p.workouts.filter { it.weekIndex == index } }

        assertEquals(listOf(4, 8, 12), DownWeeks.candidates(spec))
        assertEquals(listOf(12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        listOf(3, 7).forEach { assertEquals(workouts(awayOnly, it), workouts(plan, it), "week $it") }
        assertAwayPlan(plan, PlanGenerator.generate(spec.copy(downWeekEvery = null, availability = PlanAvailability.NONE)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `an away period over the whole plan but race day leaves only the race, unchanged (AC 25, 40, 208)`(method: TrainingMethod) {
        val raceDate = spec(request(method)).raceDate
        val away = PlanFixtures.away(day(0, MONDAY)..raceDate.plusDays(1))
        val (plan, noAway) = plans(request(method, availability = away))

        assertEquals(listOf(WorkoutKind.RACE), plan.workouts.map { it.kind })
        assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a lead-in drops only its away day's run, its long run included (AC 212)`(method: TrainingMethod) {
        val request =
            request(
                method,
                unavailable = setOf(WEDNESDAY, FRIDAY),
                availability =
                    PlanFixtures.away(
                        day(0, SUNDAY)..day(0, SUNDAY),
                    ),
            )
        val thursday = spec(request).let { it.copy(startDate = it.startDate.with(TemporalAdjusters.nextOrSame(THURSDAY))) }
        val plan = PlanGenerator.generate(thursday)
        val noAway = PlanGenerator.generate(thursday.copy(availability = PlanAvailability.NONE))
        val leadIn = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex == 0 } }

        assertEquals(listOf(THURSDAY, SATURDAY, SUNDAY), leadIn(noAway).map { it.date.dayOfWeek })
        assertEquals(WorkoutKind.LONG, leadIn(noAway).last().kind)
        assertEquals(leadIn(noAway).dropLast(1), leadIn(plan))
        assertAwayPlan(plan, noAway)
    }

    @Test
    fun `the Daniels shape check leaves out the weeks holding away days (AC 182)`() {
        // The peak (position 3) scaled under the weeks before it, and a taper week (4) no higher than the week after it.
        val volumes = listOf(10.0, 12.0, 13.0, 8.0, 11.0, 11.0, 5.0)

        assertTrue(!DanielsPlanBuilder.shapeHolds(volumes, emptySet()))
        assertTrue(DanielsPlanBuilder.shapeHolds(volumes, setOf(3, 4)))
        assertTrue(!DanielsPlanBuilder.shapeHolds(volumes, setOf(3)))
    }

    @Test
    fun `the plan's intent holds the away stretches over its days and those before it the request names`() {
        val method = DanielsMethod()
        val start = day(0, MONDAY)
        val earlier = DateStretch(start.minusDays(10), start.minusDays(1))
        val away = PlanFixtures.away(day(2, TUESDAY)..day(2, THURSDAY), day(2, FRIDAY)..day(2, FRIDAY))
        val request = request(method, availability = away.copy(earlierStretches = listOf(earlier)))

        val plan = PlanGenerator.generate(spec(request))

        assertEquals(listOf(earlier, DateStretch(day(2, TUESDAY), day(2, FRIDAY))), plan.intent.awayStretches)
        assertNull(
            PlanGenerator
                .generate(spec(request(method)))
                .intent.awayStretches
                .firstOrNull(),
        )
    }

    private fun request(
        method: TrainingMethod,
        runs: Int = 5,
        unavailable: Set<DayOfWeek> = emptySet(),
        ceilingFactor: Double = 1.0,
        availability: PlanAvailability = PlanAvailability.NONE,
        raceDay: DayOfWeek = SATURDAY,
        longRunDay: DayOfWeek = SUNDAY,
        weeks: Int = 12,
        downWeekEvery: Int? = null,
    ): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = weeks,
            runsPerWeek = runs,
            unavailableDays = unavailable,
            longRunDay = longRunDay,
            raceDay = raceDay,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
            ceiling = minOf(ceilingFactor * PlanFixtures.athleteVolume(method), PlanFixtures.GENEROUS_CEILING),
            downWeekEvery = downWeekEvery,
            availability = availability,
        )

    private fun spec(request: PlanRequest): PlanSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

    private fun plans(request: PlanRequest): Pair<GeneratedPlan, GeneratedPlan> {
        val spec = spec(request)
        return PlanGenerator.generate(spec) to PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE))
    }

    private fun volume(workouts: List<PlannedWorkout>): Double = workouts.sumOf { it.volume }

    /**
     * AC 25, 29, 39, 43, 182, 208 and 209 on [plan] against [noAway], the same spec without away days, plus no plan-check
     * finding (AC 178) and no pre-write FAIL (AC 179).
     */
    private fun assertAwayPlan(
        plan: GeneratedPlan,
        noAway: GeneratedPlan,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val schedule = schedule(spec)
        val awayDates =
            spec.availability.days
                .filterValues { it.availability == Availability.UNAVAILABLE }
                .keys - spec.raceDate
        val raceWeek = spec.weeks - 1
        val others = { p: GeneratedPlan, week: Int -> p.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE } }
        val holdsAway = { week: Int -> DayOfWeek.entries.any { dateIn(spec, week, it) in awayDates } }

        plan.workouts.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.date !in awayDates, "AC 25 $it") }
        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        val noAwayRace = noAway.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(
            listOf(noAwayRace.date, noAwayRace.name, noAwayRace.description),
            listOf(race.date, race.name, race.description),
            "AC 208",
        )
        assertEquals(
            noAway.weeks.map {
                listOf(it.index, it.fullWeek, it.phase)
            },
            plan.weeks.map { listOf(it.index, it.fullWeek, it.phase) },
            "AC 43",
        )

        for (week in spec.leadInWeeks..raceWeek) {
            val days = if (week == raceWeek) schedule.raceWeekEasyDays else schedule.runDays
            val away = days.filter { dateIn(spec, week, it) in awayDates }
            if (away.isNotEmpty()) {
                val bound = volume(others(noAway, week)) * (days.size - away.size) / days.size
                assertTrue(volume(others(plan, week)) <= bound + 1e-6, "AC 29, 209 week $week ${volume(others(plan, week))} over $bound")
                others(plan, week).forEach { assertTrue(it.date.dayOfWeek in days - away.toSet(), "AC 29 week $week $it") }
            }
            if (!holdsAway(week)) continue
            assertTrue(volume(others(plan, week)) <= spec.volumeCeiling + 1e-6, "AC 39 ceiling week $week")
            others(plan, week).filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.forEach {
                assertTrue((it.steps.first() as LeafStep).volume(unit) >= method.easyRunMinimum - 1e-6, "AC 39 minimum $it")
            }
            // Only the last training week may take the share exception the taper allows.
            val long = others(plan, week).singleOrNull { it.kind == WorkoutKind.LONG }
            if (long != null && week < raceWeek - 1) {
                assertTrue(method.longRunPassesShare(long.volume, others(plan, week).map { it.volume }), "AC 39 share week $week")
            }
        }

        // AC 182: the weeks without away days stay under the unscaled peak, and the taper ones fall strictly.
        val peak = spec.peakWeekIndex
        val volumes = (0..raceWeek).map { PlanFixtures.weekStepVolume(plan, it, unit) }
        val unscaledPeak = PlanFixtures.weekStepVolume(noAway, peak, unit)
        (0 until raceWeek).filterNot(holdsAway).forEach { assertTrue(volumes[it] <= unscaledPeak + 1e-6, "AC 182 week $it") }
        (peak + 1 until raceWeek).filter { !holdsAway(it) && !holdsAway(it - 1) }.forEach {
            assertTrue(volumes[it] < volumes[it - 1], "AC 182 taper week $it")
        }

        PlanFixtures.assertIntentHolds(plan)
    }

    private fun dateIn(
        spec: PlanSpec,
        week: Int,
        day: DayOfWeek,
    ): LocalDate = spec.folderStart.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day))

    companion object {
        private val START: LocalDate = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY)

        /** [day] of week [week] from the default start's Monday. */
        fun day(
            week: Int,
            day: DayOfWeek,
        ): LocalDate = START.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day))

        // Short, spanning, peak-week, lead-in, race-week and taper away periods of a 12-week plan, to a Saturday race but
        // where [RACE_DAYS] names another.
        private val PATTERNS =
            mapOf(
                "Tue-Wed week 3" to PlanFixtures.away(day(3, TUESDAY)..day(3, WEDNESDAY)),
                "Fri week 4 to Tue week 5" to PlanFixtures.away(day(4, FRIDAY)..day(5, TUESDAY)),
                "peak week" to PlanFixtures.away(day(8, MONDAY)..day(8, SUNDAY)),
                "Wed-Sun week 0" to PlanFixtures.away(day(0, WEDNESDAY)..day(0, SUNDAY)),
                "race week Thu-Sun" to PlanFixtures.away(day(11, THURSDAY)..day(11, SUNDAY)),
                "taper weeks" to PlanFixtures.away(day(9, SATURDAY)..day(10, WEDNESDAY)),
                // F-1's Thursday and weekend before a Monday race: the long run and sessions move into the taper windows.
                "F-1 Thu, Sat-Sun, Monday race" to
                    PlanFixtures.away(day(10, THURSDAY)..day(10, THURSDAY), day(10, SATURDAY)..day(10, SUNDAY)),
            )

        // The patterns whose race is not on a Saturday (SPEC AC 45's taper windows bite only before an early-week race).
        private val RACE_DAYS = mapOf("F-1 Thu, Sat-Sun, Monday race" to MONDAY)

        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())

        @JvmStatic
        fun cases(): List<Case> =
            methods().flatMap { method ->
                listOf(3, 5).flatMap { runs ->
                    listOf(1.0, 1e6).flatMap { ceiling -> PATTERNS.keys.map { Case(method, runs, ceiling, it) } }
                }
            }
    }
}
