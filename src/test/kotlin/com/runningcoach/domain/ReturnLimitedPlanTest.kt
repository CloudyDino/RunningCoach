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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek.FRIDAY
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SATURDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.DayOfWeek.WEDNESDAY
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Return windows, limited days, limited weekdays and the later-race note in the generator (SPEC AC 28, 30–38, 46–48,
 * 50–53, 58, 96, 213), measured against the same plan without them.
 */
class ReturnLimitedPlanTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a limited or normal race day keeps the race unchanged (AC 28)`(method: TrainingMethod) {
        val raceDate = assertIs<PlanGoal.Race>(spec(athleteRequest(method)).goal).date.toJavaLocalDate()
        for (availability in listOf(Availability.LIMITED, Availability.NORMAL)) {
            val (plan, plain) =
                plans(
                    athleteRequest(
                        method,
                        availability = PlanFixtures.away(raceDate..raceDate, availability = availability, capSec = HALF_HOUR),
                    ),
                )
            val race = { p: GeneratedPlan -> p.workouts.single { it.kind == WorkoutKind.RACE } }

            assertEquals(race(plain), race(plan), "$availability")
            AwayChecks.assertAwayPlan(plan, plain)
        }
    }

    @Test
    fun `back-to-back periods form one 7-day stretch whose return window runs 17-23 Mar (AC 30)`() {
        val first = LocalDate.of(2027, 3, 10)..LocalDate.of(2027, 3, 12)
        val second = LocalDate.of(2027, 3, 13)..LocalDate.of(2027, 3, 16)
        val (plan, plain) = plans(athleteRequest(DanielsMethod(), availability = PlanFixtures.away(first, second)))

        assertEquals(listOf(DateStretch(first.start, second.endInclusive)), plan.intent.awayStretches)
        val window = plan.intent.returnWindows(plan.spec.startDate).single()
        assertEquals(
            LocalDate.of(2027, 3, 17) to LocalDate.of(2027, 3, 23),
            window.first.toJavaLocalDate() to window.last.toJavaLocalDate(),
        )
        assertEquals(listOf(3), PlanFixtures.away(first).awayStretches().map { it.days })
        assertEquals(listOf(4), PlanFixtures.away(second).awayStretches().map { it.days })
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 2-day stretch adds no return window, so the week after it is as without it (AC 31)`(method: TrainingMethod) {
        val (plan, plain) = plans(athleteRequest(method, availability = PlanFixtures.away(day(3, TUESDAY)..day(3, WEDNESDAY))))

        assertEquals(emptyList(), plan.intent.returnWindows(plan.spec.startDate))
        assertEquals(week(plain, 4), week(plan, 4))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `the window after a 4-day stretch runs easy only, its session moved off it (AC 32, 42)`(method: TrainingMethod) {
        // Thursday to Sunday of week 3: the window runs Monday to Thursday of week 4.
        val (plan, plain) = plans(athleteRequest(method, availability = PlanFixtures.away(day(3, THURSDAY)..day(3, SUNDAY))))
        val window = assertNotNull(plan.intent.returnWindows(plan.spec.startDate).singleOrNull())
        val inWindow = { p: GeneratedPlan -> p.workouts.filter { window.covers(it.date.toJavaLocalDate().toKotlinLocalDate()) } }

        assertEquals(ReturnKind.EASY_ONLY, window.kind)
        assertTrue(inWindow(plain).any { it.kind == WorkoutKind.QUALITY }, "the plan without it has a session in the window")
        inWindow(plan).forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "$it")
            assertEquals(listOf(StepLabels.EASY), PlanFixtures.leaves(it).map { leaf -> leaf.label }, "$it")
        }
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `the window after a 10-day stretch caps its runs at halves of the clean week before it (AC 33, 35, 36)`(method: TrainingMethod) {
        // Monday of week 5 to Wednesday of week 6; week 4 is the last clean week, above the current volume on the ramp.
        val (plan, plain) =
            plans(
                athleteRequest(
                    method,
                    ceilingFactor = UNCAPPED,
                    availability =
                        PlanFixtures.away(
                            day(5, MONDAY)..day(6, WEDNESDAY),
                        ),
                ),
            )
        val vPre = PlanFixtures.weekStepVolume(plan, 4, method.volumeUnit)

        assertTrue(vPre > plan.spec.currentVolume, "week 4 is above the current volume")
        assertCaps(plan, plan.intent.returnWindows(plan.spec.startDate).single(), vPre, listOf(0.50, 0.75))
        assertEquals(plain.bands, plan.bands, "AC 36")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `the window after a 35-day stretch caps its runs in thirds, with Daniels strides only in the last (AC 34)`(method: TrainingMethod) {
        val away = PlanFixtures.away(day(1, MONDAY)..day(5, SUNDAY))
        val (plan, plain) = plans(athleteRequest(method, weeks = 18, ceilingFactor = UNCAPPED, availability = away))
        val window = plan.intent.returnWindows(plan.spec.startDate).single()

        assertEquals(ReturnKind.THIRDS, window.kind)
        assertCaps(plan, window, PlanFixtures.weekStepVolume(plan, 0, method.volumeUnit), listOf(0.33, 0.50, 0.75))
        val withStrides =
            plan.workouts.filter {
                window.covers(it.date.toJavaLocalDate().toKotlinLocalDate()) &&
                    PlanFixtures.leaves(it).any { leaf -> leaf.hasLabel(StepLabels.STRIDES) }
            }
        withStrides.forEach {
            assertTrue(
                GradedReturn.stridesAllowed(window, it.date.toJavaLocalDate().toKotlinLocalDate()),
                "strides outside the last third: $it",
            )
        }
        assertEquals(withStrides.map { it.weekIndex }.distinct(), withStrides.map { it.weekIndex }, "one run a week with strides")
        assertEquals(method.id == MethodId.DANIELS, withStrides.isNotEmpty(), "strides in the last third")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a down week right before the stretch stands for the week it replaced in V_pre (AC 35, 96)`(method: TrainingMethod) {
        // Full week 5 (index 4) away; full week 4, the clean week before it, is a down week.
        val away = PlanFixtures.away(day(4, MONDAY)..day(4, SUNDAY))
        val (plan, plain) = plans(athleteRequest(method, weeks = 18, ceilingFactor = UNCAPPED, downWeekEvery = 3, availability = away))
        val off = PlanGenerator.generate(plan.spec.copy(downWeekEvery = null))
        val unit = method.volumeUnit
        val vPre = PlanFixtures.weekStepVolume(off, 3, unit)

        assertEquals(4, plan.weeks[3].fullWeek)
        assertTrue(plan.weeks[3].downWeek, "full week 4 is a down week")
        assertTrue(PlanFixtures.weekStepVolume(plan, 3, unit) < vPre, "the down week is under the week it replaced")
        assertCaps(plan, plan.intent.returnWindows(plan.spec.startDate).single(), vPre, listOf(0.50, 0.75))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `with no clean full week before the stretch, V_pre is the current volume (AC 35)`(method: TrainingMethod) {
        val (plan, plain) =
            plans(
                athleteRequest(method, ceilingFactor = UNCAPPED, availability = PlanFixtures.away(day(0, MONDAY)..day(0, SUNDAY))),
            )

        assertCaps(
            plan,
            plan.intent.returnWindows(plan.spec.startDate).single(),
            plan.spec.currentVolume,
            listOf(0.50, 0.75),
        )
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `V_pre skips a week holding a limited day for the clean week before it (AC 35)`(method: TrainingMethod) {
        // Week 4, the first above the current volume on the ramp, holds the limited day; week 3 is the clean week.
        val limitedTuesday = PlanFixtures.away(day(4, TUESDAY)..day(4, TUESDAY), availability = Availability.LIMITED)
        val away = PlanFixtures.away(day(5, MONDAY)..day(5, SUNDAY))
        val (plan, plain) =
            plans(
                athleteRequest(method, ceilingFactor = UNCAPPED, availability = PlanAvailability(limitedTuesday.days + away.days)),
            )
        val unit = method.volumeUnit
        val vPre = PlanFixtures.weekStepVolume(plan, 3, unit)

        assertTrue(PlanFixtures.weekStepVolume(plan, 4, unit) > vPre, "the limited week is above the clean week")
        assertCaps(plan, plan.intent.returnWindows(plan.spec.startDate).single(), vPre, listOf(0.50, 0.75))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a day in two return windows takes the lower cap, and the later stretch starts its own window (AC 37)`(method: TrainingMethod) {
        // A 30-day stretch from week 1; a 6-day one on its window's days 21-26, whose own window's days 1-3 (50%) fall
        // on the first window's days 27-29 (75%).
        val first = day(1, MONDAY)..day(1, MONDAY).plusDays(29)
        val firstWindow = ReturnWindow(DateStretch(first.start, first.endInclusive))
        val second = firstWindow.first.toJavaLocalDate().plusDays(20)..firstWindow.first.toJavaLocalDate().plusDays(25)
        val (plan, plain) =
            plans(
                athleteRequest(method, weeks = 18, ceilingFactor = UNCAPPED, availability = PlanFixtures.away(first, second)),
            )
        val windows = plan.intent.returnWindows(plan.spec.startDate)
        val vPre = PlanFixtures.weekStepVolume(plan, 0, method.volumeUnit)
        val overlap = (26L..28L).map { firstWindow.first.toJavaLocalDate().plusDays(it) }
        val runs = plan.workouts.filter { it.date.toJavaLocalDate() in overlap }

        assertEquals(listOf(firstWindow, ReturnWindow(DateStretch(second.start, second.endInclusive))), windows)
        assertTrue(runs.isNotEmpty(), "runs on the overlapping days")
        val lower =
            GradedReturn.cap(0.50, vPre, plan.spec.runsPerWeek, method.volumeUnit, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        runs.forEach { assertTrue(PlanFixtures.stepVolume(it, method.volumeUnit) <= lower + EPSILON, "$it over $lower") }
        assertEquals(lower, runs.maxOf { PlanFixtures.stepVolume(it, method.volumeUnit) }, EPSILON, "the lower cap binds")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 10-day run of limited days adds no return window and holds its weeks (AC 38, 96)`(method: TrainingMethod) {
        val limited = PlanFixtures.away(day(2, MONDAY)..day(3, WEDNESDAY), availability = Availability.LIMITED)
        val (plan, plain) = plans(athleteRequest(method, availability = limited))

        assertEquals(emptyList(), plan.intent.returnWindows(plan.spec.startDate))
        assertEquals(listOf(DateStretch(day(2, MONDAY), day(3, WEDNESDAY))), plan.intent.limitedStretches)
        assertEquals(
            setOf(2, 3),
            plan.intent.exemptWeekIndexes(plan.spec.folderStart, plan.spec.startDate),
        )
        val after = (1L..7L).map { day(3, WEDNESDAY).plusDays(it) }
        assertTrue(
            plan.workouts.any { it.date.toJavaLocalDate() in after && it.kind != WorkoutKind.EASY },
            "a long run or session right after",
        )
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `a 35-day stretch ending 2 May before a 5 Jun 10K gives the later-race note for 19 Jun (AC 46, 47)`() {
        val away = PlanFixtures.away(LocalDate.of(2027, 3, 29)..LocalDate.of(2027, 5, 2))
        val request = athleteRequest(DanielsMethod(), weeks = 13, availability = away)
        val (plan, plain) = plans(request)

        assertEquals(LocalDate.of(2027, 6, 5), assertIs<PlanGoalInput.Race>(request.goal).date?.toJavaLocalDate())
        assertEquals(
            LocalDate.of(2027, 6, 6),
            plan.intent
                .returnWindows(plan.spec.startDate)
                .single()
                .last
                .toJavaLocalDate(),
        )
        // The 10K peaks the week before race week, so the peak week of 7 Jun, after the window, races on 19 Jun.
        assertEquals(LaterRaceNote(LocalDate.of(2027, 6, 19).toKotlinLocalDate()), plan.laterRaceNote)
        assertEquals(
            "Your return from time away runs into the peak and taper; consider a later race, on or after Sat 19 Jun 2027.",
            plan.laterRaceNote?.message(),
        )
        assertNull(plain.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `a return window ending before the peak week gives no later-race note (AC 46)`() {
        val (plan, plain) =
            plans(
                athleteRequest(
                    DanielsMethod(),
                    weeks = 18,
                    availability =
                        PlanFixtures.away(
                            day(2, MONDAY)..day(3, SUNDAY),
                        ),
                ),
            )

        assertNull(plan.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 60-day period from full week 2 of an 18-week race plan validates Ok and generates (AC 48)`(method: TrainingMethod) {
        val away = PlanFixtures.away(day(1, MONDAY)..day(1, MONDAY).plusDays(59))
        val (plan, plain) = plans(athleteRequest(method, weeks = 18, availability = away))

        assertNotNull(plan.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `validation judges the ceiling without the time away, which neither blocks nor rescues a plan (AC 48)`() {
        // 50 min a week over 3 runs to a 5K, under a 35 min ceiling, away its first 4 weeks.
        val ceiling = 35.0 * SECONDS_PER_MINUTE
        val away = PlanFixtures.away(LocalDate.of(2027, 3, 8)..LocalDate.of(2027, 4, 4))
        val request =
            PlanFixtures.request(
                SinglesMethod(),
                weeks = 8,
                runsPerWeek = 3,
                raceDistanceM = FIVE_K_M,
                currentVolume = 50.0 * SECONDS_PER_MINUTE,
                ceiling = ceiling,
                availability = away,
            )
        val spec = spec(request.copy(volumeCeiling = PlanFixtures.GENEROUS_CEILING)).copy(volumeCeiling = ceiling)

        // The weeks away decide: built around them, which keep runs at the minimum under any ceiling, the plan fits the
        // ceiling; without them it does not.
        assertTrue(PlanGenerator.fitsAt(spec, ceiling), "fits with its away days")
        assertTrue(!PlanGenerator.fitsAt(spec.copy(availability = PlanAvailability.NONE), ceiling), "does not fit without them")
        assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request))
        assertEquals(
            PlanRequestValidator.validate(request.copy(availability = PlanAvailability.NONE)),
            PlanRequestValidator.validate(request),
        )
    }

    @Test
    fun `a limited day's cap converts to whole minutes, or to tenths of a mile at the E band's slow edge (AC 51)`() {
        assertEquals(
            4.2 * METERS_PER_MILE,
            ProgressionRule.capVolume(2700, VolumeUnit.DISTANCE_M, 630.0, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI),
            EPSILON,
        )
        assertEquals(
            2700.0,
            ProgressionRule.capVolume(2759, VolumeUnit.TIME_SEC, 630.0, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.TIME_SEC, DistanceUnit.MI),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a limited week runs one easy step a day within its cap, with no long run or session (AC 50, 51)`(method: TrainingMethod) {
        val limited = PlanFixtures.away(day(4, MONDAY)..day(4, SUNDAY), availability = Availability.LIMITED, capSec = THREE_QUARTER_HOUR)
        val (plan, plain) = plans(athleteRequest(method, availability = limited))
        val cap =
            ProgressionRule.capVolume(THREE_QUARTER_HOUR, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        val week = week(plan, 4)

        assertTrue(week.isNotEmpty())
        week.forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "$it")
            assertEquals(1, PlanFixtures.leaves(it).size, "$it")
            assertTrue(PlanFixtures.stepVolume(it, method.volumeUnit) <= cap + EPSILON, "$it over $cap")
        }
        assertEquals(cap, week.maxOf { PlanFixtures.stepVolume(it, method.volumeUnit) }, EPSILON, "the cap binds")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a limited day capped under the method minimum holds no run (AC 52)`(method: TrainingMethod) {
        val runDay = desktopSchedule(spec(athleteRequest(method))).runDays.first { it != SUNDAY }
        val limited = PlanFixtures.away(day(4, runDay)..day(4, runDay), availability = Availability.LIMITED, capSec = TEN_MINUTES)
        val (plan, plain) = plans(athleteRequest(method, availability = limited))

        assertTrue(plain.workouts.any { it.date.toJavaLocalDate() == day(4, runDay) })
        assertTrue(plan.workouts.none { it.date.toJavaLocalDate() == day(4, runDay) })
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0} cap {1}")
    @MethodSource("methodsAndCaps")
    fun `limited days keep their week's unscaled volume less what their caps take (AC 53)`(
        method: TrainingMethod,
        capSec: Int?,
    ) {
        val runDays = desktopSchedule(spec(athleteRequest(method))).runDays.filter { it != SUNDAY }.take(2)
        val limited =
            PlanAvailability(runDays.associate { day(4, it).toKotlinLocalDate() to DayAvailability(Availability.LIMITED, capSec) })
        val (plan, plain) = plans(athleteRequest(method, availability = limited))
        val unit = method.volumeUnit
        val cap =
            capSec?.let {
                ProgressionRule.capVolume(it, unit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                    ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
            }
                ?: Double.POSITIVE_INFINITY
        val removed =
            runDays.sumOf { day ->
                week(plain, 4)
                    .filter { it.date.toJavaLocalDate() == day(4, day) }
                    .sumOf {
                        PlanFixtures.stepVolume(it, unit) -
                            cap
                    }.coerceAtLeast(0.0)
            }
        val volume = PlanFixtures.weekStepVolume(plan, 4, unit)
        val kept = PlanFixtures.weekStepVolume(plain, 4, unit) - removed

        assertEquals(capSec != null, removed > 0.0, "the caps bind")
        assertTrue(volume >= kept - ProgressionRule.roundingTolerance(unit) - EPSILON, "$volume under $kept")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0} dated {1} s")
    @MethodSource("methodsAndDatedCaps")
    fun `a limited Thursday holds one capped easy run each week, the smaller cap where a span also covers it (AC 13, 58, 233)`(
        method: TrainingMethod,
        datedSec: Int,
    ) {
        val dated = PlanFixtures.away(day(5, THURSDAY)..day(5, THURSDAY), availability = Availability.LIMITED, capSec = datedSec)
        val request =
            athleteRequest(
                method,
                downWeekEvery = if (method.id == MethodId.DANIELS) 3 else 4,
                availability = dated,
                limitedWeekdays =
                    mapOf(
                        THURSDAY to HALF_HOUR,
                    ),
            )
        val plan = PlanGenerator.generate(spec(request))
        val unlimited = PlanGenerator.generate(spec(request.copy(availability = PlanAvailability.NONE, limitedWeekdays = emptyMap())))
        val capOf = { sec: Int ->
            ProgressionRule.capVolume(sec, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        }
        val thursdays = plan.workouts.filter { it.date.toJavaLocalDate().dayOfWeek == THURSDAY && it.kind != WorkoutKind.RACE }

        assertTrue(thursdays.isNotEmpty())
        thursdays.forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "$it")
            // The smaller of the dated span's cap and the weekday's binds, whichever it is (AC 13).
            val cap = capOf(if (it.date.toJavaLocalDate() == day(5, THURSDAY)) minOf(datedSec, HALF_HOUR) else HALF_HOUR)
            assertEquals(cap, PlanFixtures.stepVolume(it, method.volumeUnit), EPSILON, "$it at $cap")
        }
        // Only the dated span's week is held; the limited weekday holds none and moves no down week.
        assertEquals(
            setOf(5),
            plan.intent.heldWeekIndexes(plan.spec.folderStart, plan.spec.startDate),
        )
        assertEquals(unlimited.weeks.filter { it.downWeek }.map { it.index }, plan.weeks.filter { it.downWeek }.map { it.index })
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(plan.spec.copy(availability = PlanAvailability.NONE)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a limited weekday capped under the method minimum holds no run in any week (AC 52, 58)`(method: TrainingMethod) {
        val request = athleteRequest(method, limitedWeekdays = mapOf(THURSDAY to TEN_MINUTES))
        val plan = PlanGenerator.generate(spec(request))
        val unlimited = PlanGenerator.generate(spec(request.copy(limitedWeekdays = emptyMap())))

        assertTrue(
            unlimited.workouts.any { it.date.toJavaLocalDate().dayOfWeek == THURSDAY },
            "the plan without the limit runs on Thursdays",
        )
        assertTrue(
            plan.workouts.none {
                it.date.toJavaLocalDate().dayOfWeek == THURSDAY
            },
            "${plan.workouts.filter { it.date.toJavaLocalDate().dayOfWeek == THURSDAY }}",
        )
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(plan.spec.copy(availability = PlanAvailability.NONE)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 3-run week keeps its capped limited Thursday and its session, lengthening no other run (AC 42, 50, 53, 58)`(
        method: TrainingMethod,
    ) {
        val request = athleteRequest(method, runs = 3, limitedWeekdays = mapOf(THURSDAY to HALF_HOUR))
        val plan = PlanGenerator.generate(spec(request))
        val off = PlanGenerator.generate(spec(request.copy(limitedWeekdays = emptyMap())))
        val cap =
            ProgressionRule.capVolume(HALF_HOUR, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        val build = plan.spec.leadInWeeks..plan.spec.peakWeekIndex

        assertEquals(listOf(TUESDAY, THURSDAY, SUNDAY), desktopSchedule(plan.spec).runDays)
        for (week in build) {
            val thursday = week(plan, week).single { it.date.toJavaLocalDate().dayOfWeek == THURSDAY }
            assertEquals(WorkoutKind.EASY, thursday.kind, "week $week $thursday")
            assertTrue(PlanFixtures.stepVolume(thursday, method.volumeUnit) <= cap + EPSILON, "week $week $thursday over $cap")
        }
        assertSessionsKept(plan, off, build)
        assertNoRunLengthened(plan, off, build) { it.dayOfWeek == THURSDAY }
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a 3-run week with a capped Thursday is judged as a 2-run week, so it keeps the Off week less the cap's loss (batch D ruling)`(
        method: TrainingMethod,
    ) {
        // 60 mi (420 min) a week over Tue, Thu and Sun, Thursday limited to 30 min: the long run and the other uncapped run
        // split the rest evenly within the share of the week's target, instead of a 35% share over the whole week.
        val request = athleteRequest(method, runs = 3, limitedWeekdays = mapOf(THURSDAY to HALF_HOUR))
        val plan = PlanGenerator.generate(spec(request))
        val off = PlanGenerator.generate(spec(request.copy(limitedWeekdays = emptyMap())))
        val unit = method.volumeUnit
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val guards = PlanFixtures.perRunGuards(plan)
        val training = plan.spec.leadInWeeks until plan.spec.weeks - 1
        val thursday = {
            p: GeneratedPlan,
            w: Int,
            ->
            week(p, w).filter { it.date.toJavaLocalDate().dayOfWeek == THURSDAY }.sumOf { it.volume }
        }

        for (w in training) {
            val volume = plan.weekVolume(w)
            val lessTheCap = off.weekVolume(w) - (thursday(off, w) - thursday(plan, w))
            assertEquals(lessTheCap, volume, step, "week $w: the Off week less the cap's loss")
            assertTrue(volume <= off.weekVolume(w) + EPSILON, "week $w stays under its target")
            week(plan, w).forEach { assertTrue(it.volume <= guards[w] + EPSILON, "week $w $it over the per-run guard ${guards[w]}") }
        }
        // The session the Off plan puts on Thursday moves to an open day: every week keeps the Off week's sessions.
        assertSessionsKept(plan, off, training)
        PlanFixtures.assertIntentHolds(plan)
        // The analysis exempts the week only knowing Thursday is capped: without it, rule 2 and the verifier flag it.
        val uncapped = plan.intent.copy(runCaps = emptyMap())
        assertTrue(PlanFixtures.analyse(plan, uncapped).any { it.ruleId == Rule.R2.id }, "rule 2 without the capped Thursday")
        val longRun = { p: GeneratedPlan ->
            PlanVerifier.preWrite(p, PlanFixtures.TODAY.toKotlinLocalDate()).checks.single { it.name == CheckNames.LONG_RUN }
        }
        assertEquals(CheckStatus.FAIL, longRun(plan.copy(intent = uncapped)).status, "the verifier without the capped Thursday")
        assertEquals(CheckStatus.PASS, longRun(plan).status)
        assertTrue(PlanFixtures.analyse(plan, plan.intent).none { it.ruleId == Rule.R1.id || it.ruleId == Rule.R2.id })
        // A record written before run caps were stored judges its capped days by date: its limited Thursday.
        val legacy = plan.intent.copy(runCaps = null)
        assertTrue(PlanFixtures.analyse(plan, legacy).none { it.ruleId == Rule.R1.id || it.ruleId == Rule.R2.id }, "the legacy record")
        assertEquals(CheckStatus.PASS, longRun(plan.copy(intent = legacy)).status, "the verifier on the legacy record")
        val legacyUncapped = legacy.copy(limitedWeekdays = emptyMap())
        assertTrue(
            PlanFixtures.analyse(plan, legacyUncapped).any { it.ruleId == Rule.R2.id },
            "rule 2 on the legacy record without the limit",
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a capped Thursday edited past its cap counts as a run like any other, so rule 2 and the verifier flag its weeks`(
        method: TrainingMethod,
    ) {
        val plan = PlanGenerator.generate(spec(athleteRequest(method, runs = 3, limitedWeekdays = mapOf(THURSDAY to HALF_HOUR))))
        val unit = method.volumeUnit
        val cap =
            ProgressionRule.capVolume(HALF_HOUR, unit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        // Every training week's Thursday past its cap and the rounding tolerance, too many weeks for the method's exceptions.
        val over = cap + 2 * ProgressionRule.roundingTolerance(unit)
        val edited =
            plan.workouts
                .filter {
                    it.date.toJavaLocalDate().dayOfWeek == THURSDAY && it.weekIndex in plan.spec.leadInWeeks until plan.spec.weeks - 1
                }.fold(plan) { p, thursday -> PlanFixtures.withRun(p, thursday.date.toJavaLocalDate(), over) }
        val longRun = { p: GeneratedPlan ->
            PlanVerifier.preWrite(p, PlanFixtures.TODAY.toKotlinLocalDate()).checks.single { it.name == CheckNames.LONG_RUN }
        }

        assertEquals(CheckStatus.PASS, longRun(plan).status, "the generated plan")
        assertTrue(PlanFixtures.analyse(edited, plan.intent).any { it.ruleId == Rule.R2.id }, "rule 2 on the edited plan")
        assertEquals(CheckStatus.FAIL, longRun(edited).status, "the verifier on the edited plan")
        // The boundary: each Thursday at its recorded cap plus the rounding tolerance is still capped; a unit more is not.
        val caps = checkNotNull(plan.intent.runCaps)
        val thursdays =
            plan.workouts.filter {
                it.date.toJavaLocalDate().dayOfWeek == THURSDAY &&
                    it.weekIndex in plan.spec.leadInWeeks until plan.spec.weeks - 1
            }
        val at = { extra: Double ->
            thursdays.fold(plan) { p, thursday ->
                PlanFixtures.withRun(
                    p,
                    thursday.date.toJavaLocalDate(),
                    caps.getValue(thursday.date.toJavaLocalDate().toKotlinLocalDate()) + extra,
                )
            }
        }
        val tolerance = ProgressionRule.roundingTolerance(unit)
        val atTolerance = at(tolerance)
        assertTrue(PlanFixtures.analyse(atTolerance, plan.intent).none { it.ruleId == Rule.R2.id }, "rule 2 at the cap plus the tolerance")
        assertEquals(CheckStatus.PASS, longRun(atTolerance).status, "the verifier at the cap plus the tolerance")
        val past = at(tolerance + ProgressionRule.roundingUnit(unit, DistanceUnit.MI))
        assertTrue(PlanFixtures.analyse(past, plan.intent).any { it.ruleId == Rule.R2.id }, "rule 2 a unit past the tolerance")
        assertEquals(CheckStatus.FAIL, longRun(past).status, "the verifier a unit past the tolerance")
    }

    @Test
    fun `limited Monday and Tuesday in a 5-run week keep their capped runs, the session and the rest of the week (AC 50, 53)`() {
        val method = DanielsMethod()
        val limited = PlanFixtures.away(day(4, MONDAY)..day(4, TUESDAY), availability = Availability.LIMITED, capSec = HALF_HOUR)
        val (plan, plain) = plans(athleteRequest(method, availability = limited))
        val unit = method.volumeUnit
        val cap =
            ProgressionRule.capVolume(HALF_HOUR, unit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        val capped = listOf(day(4, MONDAY), day(4, TUESDAY))

        capped.forEach { date ->
            assertEquals(
                cap,
                PlanFixtures.stepVolume(
                    week(plan, 4).single {
                        it.date.toJavaLocalDate() == date
                    },
                    unit,
                ),
                EPSILON,
                "the cap binds on $date",
            )
        }
        assertSessionsKept(plan, plain, listOf(4))
        assertNoRunLengthened(plan, plain, listOf(4)) { it in capped }
        // AC 53: only the caps take volume.
        val removed =
            capped.sumOf { date ->
                PlanFixtures.stepVolume(week(plain, 4).single { it.date.toJavaLocalDate() == date }, unit) -
                    cap
            }
        val volume = PlanFixtures.weekStepVolume(plan, 4, unit)
        val kept = PlanFixtures.weekStepVolume(plain, 4, unit) - removed
        assertTrue(volume >= kept - ProgressionRule.roundingTolerance(unit) - EPSILON, "AC 53 week 4 $volume under $kept")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `a week left two runs, one capped by its limited day, splits them evenly at the cap (AC 39, 50)`() {
        val method = DanielsMethod()
        // Runs Tue, Thu and Sun: Tuesday away and Thursday limited to 150 min leave the long run and one capped easy run.
        val week4 =
            PlanAvailability(
                mapOf(
                    day(4, TUESDAY).toKotlinLocalDate() to DayAvailability(Availability.UNAVAILABLE),
                    day(4, THURSDAY).toKotlinLocalDate() to DayAvailability(Availability.LIMITED, TWO_AND_A_HALF_HOURS),
                ),
            )
        val (plan, plain) = plans(athleteRequest(method, runs = 3, availability = week4))
        val cap =
            ProgressionRule.capVolume(TWO_AND_A_HALF_HOURS, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        val runs = week(plan, 4)

        assertEquals(listOf(TUESDAY, THURSDAY, SUNDAY), desktopSchedule(plan.spec).runDays)
        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.LONG), runs.map { it.kind })
        val volumes = runs.map { PlanFixtures.stepVolume(it, method.volumeUnit) }
        assertEquals(volumes.first(), volumes.last(), EPSILON, "an even split")
        assertTrue(volumes.first() in cap - ProgressionRule.roundingTolerance(method.volumeUnit)..cap + EPSILON, "$volumes at $cap")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `no down week falls in or right after a week holding a limited day (AC 96)`() {
        val limited = PlanFixtures.away(day(3, TUESDAY)..day(3, TUESDAY), availability = Availability.LIMITED)
        val plan = PlanGenerator.generate(spec(athleteRequest(DanielsMethod(), weeks = 18, downWeekEvery = 3, availability = limited)))

        assertEquals(listOf(8, 12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
    }

    @Test
    fun `no down week falls right after a week holding only return-window days (AC 96)`() {
        // Thursday to Sunday of full week 2 away: its easy-only window holds Monday to Thursday of full week 3 and nothing else.
        val away = PlanFixtures.away(day(1, THURSDAY)..day(1, SUNDAY))
        val (plan, plain) = plans(athleteRequest(DanielsMethod(), weeks = 18, downWeekEvery = 3, availability = away))
        val window = plan.intent.returnWindows(plan.spec.startDate).single()

        assertEquals(day(2, MONDAY) to day(2, THURSDAY), window.first.toJavaLocalDate() to window.last.toJavaLocalDate())
        assertEquals(listOf(4, 8, 12), plain.weeks.filter { it.downWeek }.map { it.fullWeek }, "candidate 4 is a down week without it")
        assertEquals(listOf(8, 12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a stretch in a Tuesday-start lead-in adds a window only at 6 days or when it runs into full week 1 (AC 213)`(
        method: TrainingMethod,
    ) {
        val cases =
            listOf(
                day(0, WEDNESDAY)..day(0, SATURDAY) to null,
                day(0, TUESDAY)..day(0, SUNDAY) to ReturnKind.HALVES,
                day(0, FRIDAY)..day(1, TUESDAY) to ReturnKind.EASY_ONLY,
            )
        for ((stretch, kind) in cases) {
            val base = spec(athleteRequest(method, availability = PlanFixtures.away(stretch)))
            val spec =
                base.copy(
                    startDate =
                        base.startDate
                            .toJavaLocalDate()
                            .with(TemporalAdjusters.nextOrSame(TUESDAY))
                            .toKotlinLocalDate(),
                )
            val plan = PlanGenerator.generate(spec)
            val plain = PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE))

            assertEquals(
                kind,
                plan.intent
                    .returnWindows(spec.startDate)
                    .singleOrNull()
                    ?.kind,
                "$stretch",
            )
            if (kind == null) assertEquals(week(plain, 1), week(plan, 1), "$stretch: full week 1 as without it")
            AwayChecks.assertAwayPlan(plan, plain)
        }
    }

    /**
     * Every run in [window] at most its share of [vPre] ÷ runs per week; the largest run in the window's first part
     * exactly at its cap, so that cap, from that V_pre, is the one that binds; and the largest run of every later part
     * above the part before's cap, so each later tier lifts its runs past the one before (AC 33, 34). A later tier's own
     * cap may sit above what the week's other bounds (the per-run guard) leave its runs.
     */
    private fun assertCaps(
        plan: GeneratedPlan,
        window: ReturnWindow,
        vPre: Double,
        shares: List<Double>,
    ) {
        val unit = plan.spec.method.volumeUnit
        val runs = plan.workouts.filter { window.covers(it.date.toJavaLocalDate().toKotlinLocalDate()) && it.kind != WorkoutKind.RACE }
        val byShare = runs.groupBy { assertNotNull(GradedReturn.share(window, it.date.toJavaLocalDate().toKotlinLocalDate())) }

        assertEquals(shares.toSet(), byShare.keys, "every part of the window holds a run")
        val cap = { share: Double ->
            GradedReturn.cap(share, vPre, plan.spec.runsPerWeek, unit, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        }
        for ((share, inPart) in byShare) {
            inPart.forEach { assertTrue(PlanFixtures.stepVolume(it, unit) <= cap(share) + EPSILON, "$it over ${cap(share)}") }
        }
        val largest = { share: Double -> byShare.getValue(share).maxOf { PlanFixtures.stepVolume(it, unit) } }
        assertEquals(cap(shares.first()), largest(shares.first()), EPSILON, "the ${shares.first()} cap binds")
        shares.zipWithNext().forEach { (earlier, later) ->
            assertTrue(
                largest(later) > cap(earlier) + EPSILON,
                "the $later part's runs ${largest(later)} pass the $earlier cap ${cap(earlier)}",
            )
        }
    }

    /** Each of [weeks] holds as many sessions in [plan] as in [off], the same plan without its limits. */
    private fun assertSessionsKept(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        weeks: Iterable<Int>,
    ) = weeks.forEach { week ->
        val sessions = { p: GeneratedPlan -> week(p, week).count { it.kind == WorkoutKind.QUALITY } }
        assertEquals(sessions(off), sessions(plan), "week $week keeps its sessions")
    }

    /**
     * No easy or long run of [weeks] off a [limited] day is longer than [off]'s run that day plus its share of what the
     * limited days lost against [off], and none above the long-run share of [off]'s week (SPEC AC 42, 50, 53).
     */
    private fun assertNoRunLengthened(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        weeks: Iterable<Int>,
        limited: (LocalDate) -> Boolean,
    ) {
        val unit = plan.spec.method.volumeUnit
        val on = {
            p: GeneratedPlan,
            date: LocalDate,
            ->
            p.workouts.filter { it.date.toJavaLocalDate() == date }.sumOf { PlanFixtures.stepVolume(it, unit) }
        }
        for (week in weeks) {
            val runs =
                week(plan, week).filter {
                    !limited(it.date.toJavaLocalDate()) &&
                        (it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG)
                }
            val lost =
                week(
                    off,
                    week,
                ).map { it.date.toJavaLocalDate() }.filter(limited).sumOf { (on(off, it) - on(plan, it)).coerceAtLeast(0.0) }
            val share = plan.spec.method.longRunMaxShare * PlanFixtures.weekStepVolume(off, week, unit)
            val others = week(plan, week).count { !limited(it.date.toJavaLocalDate()) }
            for (run in runs) {
                val bound = minOf(on(off, run.date.toJavaLocalDate()) + lost / others, share)
                assertTrue(PlanFixtures.stepVolume(run, unit) <= bound + EPSILON, "week $week $run over $bound")
            }
        }
    }

    private fun week(
        plan: GeneratedPlan,
        index: Int,
    ): List<PlannedWorkout> = plan.workouts.filter { it.weekIndex == index }

    companion object {
        private const val EPSILON = 1e-6
        private const val UNCAPPED = 1e6
        private const val TEN_MINUTES = 600
        private const val TWENTY_FIVE_MINUTES = 1500
        private const val HALF_HOUR = 1800
        private const val THREE_QUARTER_HOUR = 2700
        private const val TWO_AND_A_HALF_HOURS = 9000
        private const val THIRTY_FIVE_MINUTES = 2100

        /** Both methods with limited days uncapped and capped at half an hour (SPEC AC 53). */
        @JvmStatic
        fun methodsAndCaps(): List<Arguments> =
            PlanFixtures.methods().flatMap { method -> listOf(null, HALF_HOUR).map { Arguments.of(method, it) } }

        /** Both methods with a dated limited Thursday capped above and under the weekday's half hour (SPEC AC 13). */
        @JvmStatic
        fun methodsAndDatedCaps(): List<Arguments> =
            PlanFixtures.methods().flatMap { method -> listOf(THIRTY_FIVE_MINUTES, TWENTY_FIVE_MINUTES).map { Arguments.of(method, it) } }
    }
}
