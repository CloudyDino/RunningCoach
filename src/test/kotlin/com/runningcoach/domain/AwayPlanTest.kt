package com.runningcoach.domain

import com.runningcoach.testing.AwayChecks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.athleteRequest
import com.runningcoach.testing.PlanFixtures.day
import com.runningcoach.testing.PlanFixtures.plans
import com.runningcoach.testing.PlanFixtures.spec
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek.FRIDAY
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SATURDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.DayOfWeek.WEDNESDAY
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
            athleteRequest(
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
                AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.toJavaLocalDate().dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `with Sat-Sun away a 5-run week runs only Mon, Tue and Thu at most 0_6 of its target, its long run on Thursday (AC 29, 41)`(
        method: TrainingMethod,
    ) {
        // Wednesday and Friday off leave the run days Mon, Tue, Thu, Sat and Sun, the long run on Sunday.
        val away = PlanFixtures.away(day(4, SATURDAY)..day(4, SUNDAY))
        val (plan, noAway) = plans(athleteRequest(method, unavailable = setOf(WEDNESDAY, FRIDAY), availability = away))
        val week = plan.workouts.filter { it.weekIndex == 4 }

        assertEquals(listOf(MONDAY, TUESDAY, THURSDAY, SATURDAY, SUNDAY), desktopSchedule(plan.spec).runDays)
        assertEquals(listOf(MONDAY, TUESDAY, THURSDAY), week.map { it.date.toJavaLocalDate().dayOfWeek })
        assertTrue(volume(week) <= 0.6 * volume(noAway.workouts.filter { it.weekIndex == 4 }) + 1e-6, "AC 29 ${volume(week)}")
        assertEquals(
            THURSDAY,
            week
                .single { it.kind == WorkoutKind.LONG }
                .date
                .toJavaLocalDate()
                .dayOfWeek,
            "AC 41",
        )
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 3-run week with one away day splits its two runs evenly within every cap (AC 39)`(method: TrainingMethod) {
        val noAwaySchedule = desktopSchedule(spec(athleteRequest(method, runs = 3)))
        val awayDay = noAwaySchedule.runDays.first { it != SUNDAY }
        val (plan, noAway) = plans(athleteRequest(method, runs = 3, availability = PlanFixtures.away(day(5, awayDay)..day(5, awayDay))))
        val week = plan.workouts.filter { it.weekIndex == 5 }
        val volumes = week.map { PlanFixtures.stepVolume(it, method.volumeUnit) }

        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.LONG), week.map { it.kind }.sortedBy { it.ordinal }, "$week")
        assertEquals(volumes[0], volumes[1], ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI) + 1e-6, "$volumes")
        assertTrue(method.longRunPassesShare(volumes.max(), volumes), "$volumes")
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a week left one run holds one easy run, and a week with every run day away holds none (AC 40)`(method: TrainingMethod) {
        val runDays = desktopSchedule(spec(athleteRequest(method, runs = 3))).runDays
        val (first, second) = runDays.take(2)
        val away = PlanFixtures.away(day(3, first)..day(3, first), day(3, second)..day(3, second), day(6, MONDAY)..day(6, SUNDAY))
        val (plan, noAway) = plans(athleteRequest(method, runs = 3, availability = away))

        val oneLeft = plan.workouts.filter { it.weekIndex == 3 }
        assertEquals(listOf(WorkoutKind.EASY to runDays[2]), oneLeft.map { it.kind to it.date.toJavaLocalDate().dayOfWeek })
        assertEquals(emptyList(), plan.workouts.filter { it.weekIndex == 6 })
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @Test
    fun `an away quality day moves the session to another free run day, and a week without room drops it (AC 42)`() {
        val method = SinglesMethod()
        val sessionDays = desktopSchedule(spec(athleteRequest(method))).qualityDays
        // Week 5 loses one session day; week 6 keeps two run days, the long run and an easy run, so no session.
        val keep = desktopSchedule(spec(athleteRequest(method))).runDays.filter { it == SUNDAY || it == sessionDays.first() }
        val week6 = desktopSchedule(spec(athleteRequest(method))).runDays - keep.toSet()
        val away =
            PlanFixtures.away(
                day(5, sessionDays.first())..day(5, sessionDays.first()),
                *week6.map { day(6, it)..day(6, it) }.toTypedArray(),
            )
        val (plan, noAway) = plans(athleteRequest(method, availability = away))
        val sessions = { p: GeneratedPlan, week: Int -> p.workouts.filter { it.weekIndex == week && it.kind == WorkoutKind.QUALITY } }

        assertEquals(sessions(noAway, 5).size, sessions(plan, 5).size, "${sessions(plan, 5)}")
        assertTrue(sessions(plan, 5).none { it.date.toJavaLocalDate().dayOfWeek == sessionDays.first() })
        // The moved sessions are spaced as the schedule spaces them, round the long run, on the days left.
        val open = desktopSchedule(plan.spec).runDays - setOf(sessionDays.first(), SUNDAY)
        assertEquals(
            desktopPickSpaced(open, sessions(plan, 5).size, setOf(SUNDAY)),
            sessions(plan, 5).map { it.date.toJavaLocalDate().dayOfWeek },
        )
        assertEquals(emptyList(), sessions(plan, 6))
        assertEquals(
            setOf(WorkoutKind.LONG, WorkoutKind.EASY),
            plan.workouts
                .filter { it.weekIndex == 6 }
                .map { it.kind }
                .toSet(),
        )
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `an away day in the peak week leaves the taper targets at shares of the unscaled peak (AC 43, 44)`(method: TrainingMethod) {
        val peak = spec(athleteRequest(method)).peakWeekIndex
        val (plan, noAway) = plans(athleteRequest(method, availability = PlanFixtures.away(day(peak, TUESDAY)..day(peak, WEDNESDAY))))
        val volumes = { p: GeneratedPlan -> (0 until p.spec.weeks).map { PlanFixtures.weekStepVolume(p, it, method.volumeUnit) } }
        val rounding = ProgressionRule.volumeStep(method.volumeUnit)

        assertEquals(peak, plan.spec.peakWeekIndex)
        assertTrue(volumes(plan)[peak] < volumes(noAway)[peak], "the peak is scaled")
        checkNotNull(plan.spec.taper).weekShares.forEachIndexed { i, share ->
            assertEquals(share * volumes(noAway)[peak], volumes(plan)[peak + 1 + i], rounding, "AC 44 taper week ${i + 1}")
        }
        assertEquals(volumes(noAway).drop(peak + 1), volumes(plan).drop(peak + 1), "AC 44 taper and race weeks")
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @Test
    fun `a Daniels 12-week half with Tue-Thu of the first taper week away keeps its taper windows and its race (AC 45)`() {
        val method = DanielsMethod()
        val request = athleteRequest(method, availability = PlanFixtures.away(day(10, TUESDAY)..day(10, THURSDAY)))
        val half = request.copy(goal = assertIs<PlanGoalInput.Race>(request.goal).copy(distanceM = HALF_MARATHON_M))
        val (plan, noAway) = plans(half)
        val spec = plan.spec
        val week = plan.workouts.filter { it.weekIndex == spec.peakWeekIndex + 1 }
        val daysBefore = { w: PlannedWorkout -> ChronoUnit.DAYS.between(w.date.toJavaLocalDate(), spec.raceDate?.toJavaLocalDate()) }

        // A half's one taper week, the last before race week (a 10K tapers in race week alone).
        assertEquals(spec.peakWeekIndex + 1, 10)
        assertTrue(week.none { it.date.toJavaLocalDate().dayOfWeek in TUESDAY..THURSDAY }, "$week")
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.all { daysBefore(it) >= method.qualityMinDaysBeforeRace })
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.LONG }.all { daysBefore(it) >= method.longRunMinDaysBeforeRace })
        assertTrue(volume(week) <= checkNotNull(spec.taper).weekShares[0] * noAway.weekVolume(spec.peakWeekIndex) + 1e-6, "${volume(week)}")
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `before a Monday race the long run and session moved off F-1's away days keep their taper windows (AC 25, 45)`(
        method: TrainingMethod,
    ) {
        val noAwaySpec = spec(athleteRequest(method, raceDay = MONDAY))
        val f1 = noAwaySpec.weeks - 2
        val sessionDay = desktopSchedule(noAwaySpec).qualityDays.first()
        // The long-run day and a session day away: both move to days 1 to 5 before the race, inside their windows.
        val away = PlanFixtures.away(day(f1, SUNDAY)..day(f1, SUNDAY), day(f1, sessionDay)..day(f1, sessionDay))
        val (plan, noAway) = plans(athleteRequest(method, raceDay = MONDAY, availability = away))
        val daysBefore = { w: PlannedWorkout -> ChronoUnit.DAYS.between(w.date.toJavaLocalDate(), plan.spec.raceDate?.toJavaLocalDate()) }

        assertEquals(10, f1)
        assertEquals(MONDAY, assertIs<PlanGoal.Race>(plan.spec.goal).date.toJavaLocalDate().dayOfWeek)
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.LONG }.all { daysBefore(it) >= method.longRunMinDaysBeforeRace })
        assertTrue(plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.all { daysBefore(it) >= method.qualityMinDaysBeforeRace })
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `an away long-run day between two run days moves the long run to the earlier (AC 41)`(method: TrainingMethod) {
        // Saturday and Sunday off leave Monday to Friday as the run days, the long run on Wednesday: Tuesday and Thursday tie.
        val away = PlanFixtures.away(day(4, WEDNESDAY)..day(4, WEDNESDAY))
        val (plan, noAway) =
            plans(
                athleteRequest(method, unavailable = setOf(SATURDAY, SUNDAY), longRunDay = WEDNESDAY, availability = away),
            )

        assertEquals(listOf(MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY), desktopSchedule(plan.spec).runDays)
        val long = plan.workouts.single { it.weekIndex == 4 && it.kind == WorkoutKind.LONG }
        assertEquals(TUESDAY, long.date.toJavaLocalDate().dayOfWeek)
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a low-volume 3-run week with a run day away keeps the one run its volume holds, and the plan is built (COR-2)`(
        method: TrainingMethod,
    ) {
        // 45 min, or 2.5 mi, over 3 runs: the two runs left share two-thirds of it, under two 20 min or 1 mi minima.
        val current = if (method.volumeUnit == VolumeUnit.TIME_SEC) 45.0 * SECONDS_PER_MINUTE else 2.5 * METERS_PER_MILE
        val plain = PlanFixtures.request(method, runsPerWeek = 3, raceDistanceM = FIVE_K_M, ceiling = null, currentVolume = current)
        val ceiling = PlanRequestValidator.defaultCeiling(plain)
        val awayDay = desktopSchedule(spec(plain.copy(volumeCeiling = ceiling))).runDays.first { it != SUNDAY }
        // Away through the plan's first level, which a Daniels plan short of the 5K's needs holds 3 weeks (SHORT_BUILD_HOLD_WEEKS).
        val firstLevel = if (method.id == MethodId.DANIELS) 0..2 else 0..3
        val away = PlanFixtures.away(*firstLevel.map { day(it, awayDay)..day(it, awayDay) }.toTypedArray())

        val spec = spec(plain.copy(volumeCeiling = ceiling, availability = away))
        val plan = PlanGenerator.generate(spec)

        assertEquals(listOf(WorkoutKind.EASY), plan.workouts.filter { it.weekIndex == 0 }.map { it.kind })
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
    }

    @Test
    fun `a Singles week left five of its six run days keeps at most the two sessions five runs allow (COR-3)`() {
        val method = SinglesMethod()
        val sessions = { p: GeneratedPlan, week: Int -> p.workouts.count { it.weekIndex == week && it.kind == WorkoutKind.QUALITY } }
        val full = PlanGenerator.generate(spec(athleteRequest(method, runs = 6)))
        val week = (0 until full.spec.weeks).first { sessions(full, it) == 3 }
        val easy = full.workouts.first { it.weekIndex == week && it.kind == WorkoutKind.EASY }
        val easyDay = easy.date.toJavaLocalDate().dayOfWeek

        val (plan, noAway) =
            plans(
                athleteRequest(method, runs = 6, availability = PlanFixtures.away(day(week, easyDay)..day(week, easyDay))),
            )

        assertEquals(3, sessions(noAway, week))
        assertEquals(2, sessions(plan, week), "${plan.workouts.filter { it.weekIndex == week }}")
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @Test
    fun `no down week falls in or right after a week holding an away day, and the next candidate is placed (AC 96)`() {
        // Full weeks 4 and 7 (indexes 3 and 6 from a Monday start) each hold an away Tuesday.
        val away = PlanFixtures.away(day(3, TUESDAY)..day(3, TUESDAY), day(6, TUESDAY)..day(6, TUESDAY))
        val spec = spec(athleteRequest(DanielsMethod(), weeks = 18, downWeekEvery = 3, availability = away))
        val plan = PlanGenerator.generate(spec)
        val awayOnly = PlanGenerator.generate(spec.copy(downWeekEvery = null))
        val workouts = { p: GeneratedPlan, index: Int -> p.workouts.filter { it.weekIndex == index } }

        assertEquals(listOf(4, 8, 12), DownWeeks.candidates(spec))
        assertEquals(listOf(12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        listOf(3, 7).forEach { assertEquals(workouts(awayOnly, it), workouts(plan, it), "week $it") }
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(downWeekEvery = null, availability = PlanAvailability.NONE)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `an away period over the whole plan but race day leaves only the race, unchanged (AC 25, 40, 208)`(method: TrainingMethod) {
        val raceDate = assertIs<PlanGoal.Race>(spec(athleteRequest(method)).goal).date.toJavaLocalDate()
        val away = PlanFixtures.away(day(0, MONDAY)..raceDate.plusDays(1))
        val (plan, noAway) = plans(athleteRequest(method, availability = away))

        assertEquals(listOf(WorkoutKind.RACE), plan.workouts.map { it.kind })
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a lead-in drops only its away day's run, its long run included (AC 212)`(method: TrainingMethod) {
        val request =
            athleteRequest(
                method,
                unavailable = setOf(WEDNESDAY, FRIDAY),
                availability =
                    PlanFixtures.away(
                        day(0, SUNDAY)..day(0, SUNDAY),
                    ),
            )
        val thursday =
            spec(request).let {
                it.copy(
                    startDate =
                        it.startDate
                            .toJavaLocalDate()
                            .with(TemporalAdjusters.nextOrSame(THURSDAY))
                            .toKotlinLocalDate(),
                )
            }
        val plan = PlanGenerator.generate(thursday)
        val noAway = PlanGenerator.generate(thursday.copy(availability = PlanAvailability.NONE))
        val leadIn = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex == 0 } }

        assertEquals(listOf(THURSDAY, SATURDAY, SUNDAY), leadIn(noAway).map { it.date.toJavaLocalDate().dayOfWeek })
        assertEquals(WorkoutKind.LONG, leadIn(noAway).last().kind)
        assertEquals(leadIn(noAway).dropLast(1), leadIn(plan))
        AwayChecks.assertAwayPlan(plan, noAway)
    }

    @Test
    fun `the Daniels shape check leaves out the weeks holding away days (AC 182)`() {
        // The peak (position 3) scaled under the weeks before it, and a taper week (4) no higher than the week after it.
        val volumes = listOf(10.0, 12.0, 13.0, 8.0, 11.0, 11.0, 5.0)

        assertTrue(!DanielsPlanBuilder.shapeHolds(volumes, 3, emptySet()))
        assertTrue(DanielsPlanBuilder.shapeHolds(volumes, 3, setOf(3, 4)))
        assertTrue(!DanielsPlanBuilder.shapeHolds(volumes, 3, setOf(3)))
    }

    @Test
    fun `the plan's intent holds the away stretches over its days and those before it the request names`() {
        val method = DanielsMethod()
        val start = day(0, MONDAY)
        val earlier = DateStretch(start.minusDays(10), start.minusDays(1))
        val away = PlanFixtures.away(day(2, TUESDAY)..day(2, THURSDAY), day(2, FRIDAY)..day(2, FRIDAY))
        val request = athleteRequest(method, availability = away.copy(earlierStretches = listOf(earlier)))

        val plan = PlanGenerator.generate(spec(request))

        assertEquals(listOf(earlier, DateStretch(day(2, TUESDAY), day(2, FRIDAY))), plan.intent.awayStretches)
        assertNull(
            PlanGenerator
                .generate(spec(athleteRequest(method)))
                .intent.awayStretches
                .firstOrNull(),
        )
    }

    private fun volume(workouts: List<PlannedWorkout>): Double = workouts.sumOf { it.volume }

    companion object {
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
        fun cases(): List<Case> =
            PlanFixtures.methods().flatMap { method ->
                listOf(3, 5).flatMap { runs ->
                    listOf(1.0, 1e6).flatMap { ceiling -> PATTERNS.keys.map { Case(method, runs, ceiling, it) } }
                }
            }
    }
}
