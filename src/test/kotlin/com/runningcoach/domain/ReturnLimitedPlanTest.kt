package com.runningcoach.domain

import com.runningcoach.testing.AwayChecks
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
    @MethodSource("methods")
    fun `a limited or normal race day keeps the race unchanged (AC 28)`(method: TrainingMethod) {
        val raceDate = checkNotNull(spec(request(method)).raceDate)
        for (availability in listOf(Availability.LIMITED, Availability.NORMAL)) {
            val (plan, plain) =
                plans(
                    request(method, availability = PlanFixtures.away(raceDate..raceDate, availability = availability, capSec = HALF_HOUR)),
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
        val (plan, plain) = plans(request(DanielsMethod(), availability = PlanFixtures.away(first, second)))

        assertEquals(listOf(DateStretch(first.start, second.endInclusive)), plan.intent.awayStretches)
        val window = plan.intent.returnWindows(plan.spec.startDate).single()
        assertEquals(LocalDate.of(2027, 3, 17) to LocalDate.of(2027, 3, 23), window.first to window.last)
        assertEquals(listOf(3), PlanFixtures.away(first).awayStretches().map { it.days })
        assertEquals(listOf(4), PlanFixtures.away(second).awayStretches().map { it.days })
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a 2-day stretch adds no return window, so the week after it is as without it (AC 31)`(method: TrainingMethod) {
        val (plan, plain) = plans(request(method, availability = PlanFixtures.away(day(3, TUESDAY)..day(3, WEDNESDAY))))

        assertEquals(emptyList(), plan.intent.returnWindows(plan.spec.startDate))
        assertEquals(week(plain, 4), week(plan, 4))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `the window after a 4-day stretch runs easy only, its session moved off it (AC 32, 42)`(method: TrainingMethod) {
        // Thursday to Sunday of week 3: the window runs Monday to Thursday of week 4.
        val (plan, plain) = plans(request(method, availability = PlanFixtures.away(day(3, THURSDAY)..day(3, SUNDAY))))
        val window = assertNotNull(plan.intent.returnWindows(plan.spec.startDate).singleOrNull())
        val inWindow = { p: GeneratedPlan -> p.workouts.filter { window.covers(it.date) } }

        assertEquals(ReturnKind.EASY_ONLY, window.kind)
        assertTrue(inWindow(plain).any { it.kind == WorkoutKind.QUALITY }, "the plan without it has a session in the window")
        inWindow(plan).forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "$it")
            assertEquals(listOf(StepLabels.EASY), PlanFixtures.leaves(it).map { leaf -> leaf.label }, "$it")
        }
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `the window after a 10-day stretch caps its runs at halves of the clean week before it (AC 33, 35, 36)`(method: TrainingMethod) {
        // Monday of week 5 to Wednesday of week 6; week 4 is the last clean week, above the current volume on the ramp.
        val (plan, plain) =
            plans(
                request(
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
    @MethodSource("methods")
    fun `the window after a 35-day stretch caps its runs in thirds, with Daniels strides only in the last (AC 34)`(method: TrainingMethod) {
        val away = PlanFixtures.away(day(1, MONDAY)..day(5, SUNDAY))
        val (plan, plain) = plans(request(method, weeks = 18, ceilingFactor = UNCAPPED, availability = away))
        val window = plan.intent.returnWindows(plan.spec.startDate).single()

        assertEquals(ReturnKind.THIRDS, window.kind)
        assertCaps(plan, window, PlanFixtures.weekStepVolume(plan, 0, method.volumeUnit), listOf(0.33, 0.50, 0.75))
        val withStrides =
            plan.workouts.filter { window.covers(it.date) && PlanFixtures.leaves(it).any { leaf -> leaf.hasLabel(StepLabels.STRIDES) } }
        withStrides.forEach { assertTrue(GradedReturn.stridesAllowed(window, it.date), "strides outside the last third: $it") }
        assertEquals(withStrides.map { it.weekIndex }.distinct(), withStrides.map { it.weekIndex }, "one run a week with strides")
        assertEquals(method.id == MethodId.DANIELS, withStrides.isNotEmpty(), "strides in the last third")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a down week right before the stretch stands for the week it replaced in V_pre (AC 35, 96)`(method: TrainingMethod) {
        // Full week 5 (index 4) away; full week 4, the clean week before it, is a down week.
        val away = PlanFixtures.away(day(4, MONDAY)..day(4, SUNDAY))
        val (plan, plain) = plans(request(method, weeks = 18, ceilingFactor = UNCAPPED, downWeekEvery = 3, availability = away))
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
    @MethodSource("methods")
    fun `with no clean full week before the stretch, V_pre is the current volume (AC 35)`(method: TrainingMethod) {
        val (plan, plain) =
            plans(
                request(method, ceilingFactor = UNCAPPED, availability = PlanFixtures.away(day(0, MONDAY)..day(0, SUNDAY))),
            )

        assertCaps(plan, plan.intent.returnWindows(plan.spec.startDate).single(), plan.spec.currentVolume, listOf(0.50, 0.75))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `V_pre skips a week holding a limited day for the clean week before it (AC 35)`(method: TrainingMethod) {
        // Week 4, the first above the current volume on the ramp, holds the limited day; week 3 is the clean week.
        val limitedTuesday = PlanFixtures.away(day(4, TUESDAY)..day(4, TUESDAY), availability = Availability.LIMITED)
        val away = PlanFixtures.away(day(5, MONDAY)..day(5, SUNDAY))
        val (plan, plain) =
            plans(
                request(method, ceilingFactor = UNCAPPED, availability = PlanAvailability(limitedTuesday.days + away.days)),
            )
        val unit = method.volumeUnit
        val vPre = PlanFixtures.weekStepVolume(plan, 3, unit)

        assertTrue(PlanFixtures.weekStepVolume(plan, 4, unit) > vPre, "the limited week is above the clean week")
        assertCaps(plan, plan.intent.returnWindows(plan.spec.startDate).single(), vPre, listOf(0.50, 0.75))
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a day in two return windows takes the lower cap, and the later stretch starts its own window (AC 37)`(method: TrainingMethod) {
        // A 30-day stretch from week 1; a 6-day one on its window's days 21-26, whose own window's days 1-3 (50%) fall
        // on the first window's days 27-29 (75%).
        val first = day(1, MONDAY)..day(1, MONDAY).plusDays(29)
        val firstWindow = ReturnWindow(DateStretch(first.start, first.endInclusive))
        val second = firstWindow.first.plusDays(20)..firstWindow.first.plusDays(25)
        val (plan, plain) = plans(request(method, weeks = 18, ceilingFactor = UNCAPPED, availability = PlanFixtures.away(first, second)))
        val windows = plan.intent.returnWindows(plan.spec.startDate)
        val vPre = PlanFixtures.weekStepVolume(plan, 0, method.volumeUnit)
        val overlap = (26L..28L).map { firstWindow.first.plusDays(it) }
        val runs = plan.workouts.filter { it.date in overlap }

        assertEquals(listOf(firstWindow, ReturnWindow(DateStretch(second.start, second.endInclusive))), windows)
        assertTrue(runs.isNotEmpty(), "runs on the overlapping days")
        val lower = GradedReturn.cap(0.50, vPre, plan.spec.runsPerWeek, method.volumeUnit)
        runs.forEach { assertTrue(PlanFixtures.stepVolume(it, method.volumeUnit) <= lower + EPSILON, "$it over $lower") }
        assertEquals(lower, runs.maxOf { PlanFixtures.stepVolume(it, method.volumeUnit) }, EPSILON, "the lower cap binds")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a 10-day run of limited days adds no return window and holds its weeks (AC 38, 96)`(method: TrainingMethod) {
        val limited = PlanFixtures.away(day(2, MONDAY)..day(3, WEDNESDAY), availability = Availability.LIMITED)
        val (plan, plain) = plans(request(method, availability = limited))

        assertEquals(emptyList(), plan.intent.returnWindows(plan.spec.startDate))
        assertEquals(listOf(DateStretch(day(2, MONDAY), day(3, WEDNESDAY))), plan.intent.limitedStretches)
        assertEquals(setOf(2, 3), plan.intent.exemptWeekIndexes(plan.spec.folderStart, plan.spec.startDate))
        val after = (1L..7L).map { day(3, WEDNESDAY).plusDays(it) }
        assertTrue(plan.workouts.any { it.date in after && it.kind != WorkoutKind.EASY }, "a long run or session right after")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `a 35-day stretch ending 2 May before a 5 Jun race gives the later-race note for 3 Jul (AC 46, 47)`() {
        val away = PlanFixtures.away(LocalDate.of(2027, 3, 29)..LocalDate.of(2027, 5, 2))
        val request = request(DanielsMethod(), weeks = 13, availability = away)
        val (plan, plain) = plans(request)

        assertEquals(LocalDate.of(2027, 6, 5), request.raceDate)
        assertEquals(
            LocalDate.of(2027, 6, 6),
            plan.intent
                .returnWindows(plan.spec.startDate)
                .single()
                .last,
        )
        assertEquals(LaterRaceNote(LocalDate.of(2027, 7, 3)), plan.laterRaceNote)
        assertEquals(
            "Your return from time away runs into the peak and taper; consider a later race, on or after Sat 3 Jul 2027.",
            plan.laterRaceNote?.message(),
        )
        assertNull(plain.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `a return window ending before the peak week gives no later-race note (AC 46)`() {
        val (plan, plain) = plans(request(DanielsMethod(), weeks = 18, availability = PlanFixtures.away(day(2, MONDAY)..day(3, SUNDAY))))

        assertNull(plan.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a 60-day period from full week 2 of an 18-week race plan validates Ok and generates (AC 48)`(method: TrainingMethod) {
        val away = PlanFixtures.away(day(1, MONDAY)..day(1, MONDAY).plusDays(59))
        val (plan, plain) = plans(request(method, weeks = 18, availability = away))

        assertNotNull(plan.laterRaceNote)
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `validation judges the ceiling without the time away, which neither blocks nor rescues a plan (AC 48)`() {
        val ceiling = 7.5 * METERS_PER_MILE
        val away = PlanFixtures.away(LocalDate.of(2027, 6, 20)..LocalDate.of(2027, 6, 21))
        val request =
            PlanFixtures.request(
                DanielsMethod(),
                weeks = 15,
                runsPerWeek = 3,
                currentVolume = 7 * METERS_PER_MILE,
                ceiling = ceiling,
                availability = away,
            )
        val spec = spec(request.copy(volumeCeiling = PlanFixtures.GENEROUS_CEILING)).copy(volumeCeiling = ceiling)

        // The guard decides: built around its away days the plan fits the ceiling, without them it does not.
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
        assertEquals(4.2 * METERS_PER_MILE, ProgressionRule.capVolume(2700, VolumeUnit.DISTANCE_M, 630.0), EPSILON)
        assertEquals(2700.0, ProgressionRule.capVolume(2759, VolumeUnit.TIME_SEC, 630.0))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a limited week runs one easy step a day within its cap, with no long run or session (AC 50, 51)`(method: TrainingMethod) {
        val limited = PlanFixtures.away(day(4, MONDAY)..day(4, SUNDAY), availability = Availability.LIMITED, capSec = THREE_QUARTER_HOUR)
        val (plan, plain) = plans(request(method, availability = limited))
        val cap = ProgressionRule.capVolume(THREE_QUARTER_HOUR, method.volumeUnit, plan.bands.e.slowSecPerMi)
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
    @MethodSource("methods")
    fun `a limited day capped under the method minimum holds no run (AC 52)`(method: TrainingMethod) {
        val runDay = schedule(spec(request(method))).runDays.first { it != SUNDAY }
        val limited = PlanFixtures.away(day(4, runDay)..day(4, runDay), availability = Availability.LIMITED, capSec = TEN_MINUTES)
        val (plan, plain) = plans(request(method, availability = limited))

        assertTrue(plain.workouts.any { it.date == day(4, runDay) })
        assertTrue(plan.workouts.none { it.date == day(4, runDay) })
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `uncapped limited days keep their week's unscaled volume (AC 53)`(method: TrainingMethod) {
        val runDays = schedule(spec(request(method))).runDays.filter { it != SUNDAY }.take(2)
        val limited = PlanAvailability(runDays.associate { day(4, it) to DayAvailability(Availability.LIMITED) })
        val (plan, plain) = plans(request(method, availability = limited))
        val unit = method.volumeUnit
        val volume = PlanFixtures.weekStepVolume(plan, 4, unit)
        val unscaled = PlanFixtures.weekStepVolume(plain, 4, unit)

        assertTrue(volume >= unscaled - ProgressionRule.roundingTolerance(unit) - EPSILON, "$volume under $unscaled")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a limited Thursday holds one capped easy run each week, the smaller cap where a span also covers it (AC 13, 58, 233)`(
        method: TrainingMethod,
    ) {
        val dated = PlanFixtures.away(day(5, THURSDAY)..day(5, THURSDAY), availability = Availability.LIMITED, capSec = TWENTY_FIVE_MINUTES)
        val request =
            request(
                method,
                downWeekEvery = method.defaultDownWeekEvery,
                availability = dated,
                limitedWeekdays =
                    mapOf(
                        THURSDAY to HALF_HOUR,
                    ),
            )
        val plan = PlanGenerator.generate(spec(request))
        val unlimited = PlanGenerator.generate(spec(request.copy(availability = PlanAvailability.NONE, limitedWeekdays = emptyMap())))
        val capOf = { sec: Int -> ProgressionRule.capVolume(sec, method.volumeUnit, plan.bands.e.slowSecPerMi) }
        val thursdays = plan.workouts.filter { it.date.dayOfWeek == THURSDAY && it.kind != WorkoutKind.RACE }

        assertTrue(thursdays.isNotEmpty())
        thursdays.forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "$it")
            val cap = capOf(if (it.date == day(5, THURSDAY)) TWENTY_FIVE_MINUTES else HALF_HOUR)
            assertTrue(PlanFixtures.stepVolume(it, method.volumeUnit) <= cap + EPSILON, "$it over $cap")
        }
        // Only the dated span's week is held; the limited weekday holds none and moves no down week.
        assertEquals(setOf(5), plan.intent.heldWeekIndexes(plan.spec.folderStart, plan.spec.startDate))
        assertEquals(unlimited.weeks.filter { it.downWeek }.map { it.index }, plan.weeks.filter { it.downWeek }.map { it.index })
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(plan.spec.copy(availability = PlanAvailability.NONE)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a 3-run week keeps its capped limited Thursday and its session, lengthening no other run (AC 42, 50, 53, 58)`(
        method: TrainingMethod,
    ) {
        val request = request(method, runs = 3, limitedWeekdays = mapOf(THURSDAY to HALF_HOUR))
        val plan = PlanGenerator.generate(spec(request))
        val off = PlanGenerator.generate(spec(request.copy(limitedWeekdays = emptyMap())))
        val cap = ProgressionRule.capVolume(HALF_HOUR, method.volumeUnit, plan.bands.e.slowSecPerMi)
        val build = plan.spec.leadInWeeks..plan.spec.peakWeekIndex

        assertEquals(listOf(TUESDAY, THURSDAY, SUNDAY), schedule(plan.spec).runDays)
        for (week in build) {
            val thursday = week(plan, week).single { it.date.dayOfWeek == THURSDAY }
            assertEquals(WorkoutKind.EASY, thursday.kind, "week $week $thursday")
            assertTrue(PlanFixtures.stepVolume(thursday, method.volumeUnit) <= cap + EPSILON, "week $week $thursday over $cap")
        }
        assertSessionsKept(plan, off, build)
        assertNoRunLengthened(plan, off, build) { it.dayOfWeek == THURSDAY }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `limited Monday and Tuesday in a 5-run week keep their capped runs, the session and the rest of the week (AC 50, 53)`() {
        val method = DanielsMethod()
        val limited = PlanFixtures.away(day(4, MONDAY)..day(4, TUESDAY), availability = Availability.LIMITED, capSec = HALF_HOUR)
        val (plan, plain) = plans(request(method, availability = limited))
        val unit = method.volumeUnit
        val cap = ProgressionRule.capVolume(HALF_HOUR, unit, plan.bands.e.slowSecPerMi)
        val capped = listOf(day(4, MONDAY), day(4, TUESDAY))

        capped.forEach { date ->
            assertEquals(cap, PlanFixtures.stepVolume(week(plan, 4).single { it.date == date }, unit), EPSILON, "the cap binds on $date")
        }
        assertSessionsKept(plan, plain, listOf(4))
        assertNoRunLengthened(plan, plain, listOf(4)) { it in capped }
        // AC 53: only the caps take volume.
        val removed = capped.sumOf { date -> PlanFixtures.stepVolume(week(plain, 4).single { it.date == date }, unit) - cap }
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
                    day(4, TUESDAY) to DayAvailability(Availability.UNAVAILABLE),
                    day(4, THURSDAY) to DayAvailability(Availability.LIMITED, TWO_AND_A_HALF_HOURS),
                ),
            )
        val (plan, plain) = plans(request(method, runs = 3, availability = week4))
        val cap = ProgressionRule.capVolume(TWO_AND_A_HALF_HOURS, method.volumeUnit, plan.bands.e.slowSecPerMi)
        val runs = week(plan, 4)

        assertEquals(listOf(TUESDAY, THURSDAY, SUNDAY), schedule(plan.spec).runDays)
        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.LONG), runs.map { it.kind })
        val volumes = runs.map { PlanFixtures.stepVolume(it, method.volumeUnit) }
        assertEquals(volumes.first(), volumes.last(), EPSILON, "an even split")
        assertTrue(volumes.first() in cap - ProgressionRule.roundingTolerance(method.volumeUnit)..cap + EPSILON, "$volumes at $cap")
        AwayChecks.assertAwayPlan(plan, plain)
    }

    @Test
    fun `no down week falls in or right after a week holding a limited day (AC 96)`() {
        val limited = PlanFixtures.away(day(3, TUESDAY)..day(3, TUESDAY), availability = Availability.LIMITED)
        val plan = PlanGenerator.generate(spec(request(DanielsMethod(), weeks = 18, downWeekEvery = 3, availability = limited)))

        assertEquals(listOf(8, 12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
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
            val base = spec(request(method, availability = PlanFixtures.away(stretch)))
            val spec = base.copy(startDate = base.startDate.with(TemporalAdjusters.nextOrSame(TUESDAY)))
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
     * Every run in [window] at most its share of [vPre] ÷ runs per week, and the largest run in the window's first part
     * exactly at its cap, so that cap, from that V_pre, is the one that binds.
     */
    private fun assertCaps(
        plan: GeneratedPlan,
        window: ReturnWindow,
        vPre: Double,
        shares: List<Double>,
    ) {
        val unit = plan.spec.method.volumeUnit
        val runs = plan.workouts.filter { window.covers(it.date) && it.kind != WorkoutKind.RACE }
        val byShare = runs.groupBy { assertNotNull(GradedReturn.share(window, it.date)) }

        assertEquals(shares.toSet(), byShare.keys, "every part of the window holds a run")
        val cap = { share: Double -> GradedReturn.cap(share, vPre, plan.spec.runsPerWeek, unit) }
        for ((share, inPart) in byShare) {
            inPart.forEach { assertTrue(PlanFixtures.stepVolume(it, unit) <= cap(share) + EPSILON, "$it over ${cap(share)}") }
        }
        val first = shares.first()
        assertEquals(cap(first), byShare.getValue(first).maxOf { PlanFixtures.stepVolume(it, unit) }, EPSILON, "the $first cap binds")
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
        val on = { p: GeneratedPlan, date: LocalDate -> p.workouts.filter { it.date == date }.sumOf { PlanFixtures.stepVolume(it, unit) } }
        for (week in weeks) {
            val runs = week(plan, week).filter { !limited(it.date) && (it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG) }
            val lost = week(off, week).map { it.date }.filter(limited).sumOf { (on(off, it) - on(plan, it)).coerceAtLeast(0.0) }
            val share = plan.spec.method.longRunMaxShare * PlanFixtures.weekStepVolume(off, week, unit)
            val others = week(plan, week).count { !limited(it.date) }
            for (run in runs) {
                val bound = minOf(on(off, run.date) + lost / others, share)
                assertTrue(PlanFixtures.stepVolume(run, unit) <= bound + EPSILON, "week $week $run over $bound")
            }
        }
    }

    private fun request(
        method: TrainingMethod,
        runs: Int = 5,
        weeks: Int = 12,
        ceilingFactor: Double = 1.0,
        downWeekEvery: Int? = null,
        availability: PlanAvailability = PlanAvailability.NONE,
        limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    ): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = weeks,
            runsPerWeek = runs,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
            ceiling = minOf(ceilingFactor * PlanFixtures.athleteVolume(method), PlanFixtures.GENEROUS_CEILING),
            downWeekEvery = downWeekEvery,
            availability = availability,
            limitedWeekdays = limitedWeekdays,
        )

    private fun spec(request: PlanRequest): PlanSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

    /** The plan for [request] and the same spec without its availability. */
    private fun plans(request: PlanRequest): Pair<GeneratedPlan, GeneratedPlan> {
        val spec = spec(request)
        return PlanGenerator.generate(spec) to PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE))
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
        private val START: LocalDate = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY)

        /** [day] of week [week] from the default start's Monday. */
        private fun day(
            week: Int,
            day: DayOfWeek,
        ): LocalDate = START.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day))

        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())
    }
}
