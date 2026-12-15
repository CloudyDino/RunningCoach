package com.runningcoach.domain

import com.runningcoach.testing.AwayChecks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.withBasis
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Race readiness judged on the generated plan ([RacePlanFit], [PlanReadiness]) and the 3-week hold a Daniels race plan
 * short of its needs takes ([PlanRequestValidator]).
 */
class RacePlanFitTest {
    private val mile = METERS_PER_MILE

    private fun case(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        longestMiles: Double,
        vdot: Double,
        method: TrainingMethod = DanielsMethod(),
    ) = PlanGrid.Case(
        method,
        distanceM,
        runs,
        weeks,
        miles,
        PlanGrid.Ceiling.BLANK,
        vdot,
        DistanceUnit.MI,
        downWeeks = false,
        pastPeak = false,
        longestMiles = longestMiles,
    )

    // The user's Daniels half: 19 weeks from 5.8 mi a week and a 7.1 mi longest run, VDOT 33.8, the ceiling blank.
    private fun usersHalf(runs: Int) = case(HALF_MARATHON_M, runs, 19, 5.8, 7.1, 33.8)

    private fun plan(case: PlanGrid.Case): GeneratedPlan = (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan

    private fun assess(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): GeneratedPlanReadiness? = runBlocking { PlanReadiness.assess(request, plan) }

    private fun value(
        signal: ReadinessSignal,
        v: Double,
    ): String =
        when (signal) {
            ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN -> "${formatDecimal(v / mile)} mi"
            else -> formatDecimal(v)
        }

    private fun threshold(
        signal: ReadinessSignal,
        v: Double,
    ): String = value(signal, v)

    private fun raceName(distanceM: Double): String =
        when (distanceM) {
            HALF_MARATHON_M -> "half marathon"
            MARATHON_M -> "marathon"
            TEN_K_M -> "10K"
            FIVE_K_M -> "5K"
            else -> "mile"
        }

    /** [case]'s note lines with its plan judged, from recent running that alone puts the athlete in a good spot. */
    private fun lines(case: PlanGrid.Case): List<ReadinessLine> {
        val plan = plan(case)
        val readiness = assertNotNull(assess(PlanGrid.request(case), plan))
        return note(case, plan).lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(readiness))
    }

    private fun note(
        case: PlanGrid.Case,
        plan: GeneratedPlan,
    ): ReadinessNote {
        val signals =
            ReadinessSignals(case.miles * mile, checkNotNull(case.longestMiles) * mile, case.runs, null, RaceReadiness.HISTORY_WEEKS)
        return RaceReadiness.note(case.distanceM, signals, case.method.id, plan.spec.startDate, checkNotNull(plan.spec.raceDate), false)
    }

    @Test
    fun `the user's half falls short at 4 and 5 runs, and the note never says it is in a good spot`() {
        // Recent running alone reads a good spot: a beginner's plan takes 18 weeks and there are 19.
        val four = usersHalf(4)
        assertTrue(note(four, plan(four)).lines(::value, ::threshold, ::raceName).first().good)

        val fourLines = lines(four)
        assertTrue(fourLines.none { it.good }, "$fourLines")
        val line = fourLines.single().text
        assertTrue(line.startsWith("Not yet in a good spot to finish a half marathon with this plan."), line)
        assertTrue("a finishing plan peaks at 30 mi a week and reaches a 10 mi long run" in line, line)
        assertTrue("Consider a race on or after " in line && ", or a shorter race." in line, line)

        // At 5 runs too: each rise is at most 30% of the week before (user decision 2026-12-14), so the fifth run adds no
        // volume and a sixth would not meet the needs either.
        val fiveLines = lines(usersHalf(5))
        assertTrue(fiveLines.none { it.good }, "$fiveLines")
        val five = fiveLines.single().text
        assertTrue(five.startsWith("Not yet in a good spot to finish a half marathon with this plan."), five)
        assertFalse("runs a week, this plan would meet those needs" in five, five)
    }

    @Test
    fun `one more run is offered only when its plan meets the needs, at its own default ceiling, within 7 runs and the free days`() {
        // A 14-week half from 18 mi a week over 5 runs: its rises are the 5 runs' steps, under 30% of the week, so with a
        // sixth run each rise is a mile more and the plan meets the needs. (The user's half from 5.8 mi rises 30% a level
        // whatever its runs, so no run more helps it.)
        val five = case(HALF_MARATHON_M, 5, 14, 18.0, 6.3, 40.0)
        val request = PlanGrid.request(five)
        assertEquals(6, assertNotNull(assess(request, plan(five))).moreRuns)
        // The 5-run plan's own default typed in holds the 6-run plan to it, short of the needs.
        val typed = request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request))
        val atTyped = PlanGenerator.generate(PlanFixtures.spec(typed))
        assertNull(assertNotNull(assess(typed, atTyped)).moreRuns)
        // Two days unavailable leave no sixth run day.
        val busy = request.copy(unavailableDays = setOf(kotlinx.datetime.DayOfWeek.MONDAY, kotlinx.datetime.DayOfWeek.FRIDAY))
        val busyPlan = PlanGenerator.generate(PlanFixtures.spec(busy.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(busy))))
        assertNull(assertNotNull(assess(busy, busyPlan)).moreRuns)
        // No eighth run.
        val seven = case(MARATHON_M, 7, 12, 20.0, 6.0, 40.0)
        assertNull(assertNotNull(assess(PlanGrid.request(seven), plan(seven))).moreRuns)
    }

    @Test
    fun `a Daniels race plan short of its needs holds its levels 3 weeks at its own default ceiling, and only then`() {
        val four = usersHalf(4)
        val request = PlanGrid.request(four)
        val spec = plan(four).spec
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, spec.buildHoldWeeks)
        val held4 = PlanFixtures.spec(request.copy(volumeCeiling = PlanGenerator.LARGEST_CEILING)).copy(buildHoldWeeks = 4)
        assertTrue(spec.volumeCeiling > PlanGenerator.safeRampPeak(held4) + mile, "the blank ceiling's default is the 3-week plan's")
        assertEquals(listOf(3, 3, 3, 3, 3), levelRuns(checkNotNull(plan(four).intent.levels).weeks).take(5))

        // A plan that meets its needs, and every Singles plan, holds 4.
        assertEquals(4, plan(case(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)).spec.buildHoldWeeks)
        assertEquals(4, plan(case(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8, SinglesMethod())).spec.buildHoldWeeks)
        // A marathon whose long run only the 150-minute cap keeps short of 16 mi gains nothing from it.
        assertEquals(4, plan(case(MARATHON_M, 5, 18, 60.0, 18.0, 33.8)).spec.buildHoldWeeks)
    }

    @Test
    fun `a plan its run cap keeps short of a long-run need keeps its 4-week hold and main's volumes`() {
        // An experienced 40 mi runner's 18-week marathon at VDOT 45: the 40 mi peak need is met, and 150 minutes at easy
        // pace, 15.6 mi, keeps the long run under 16 mi whatever the hold, so 3-week holds would add volume for nothing.
        val experienced = case(MARATHON_M, 5, 18, 40.0, 13.0, 45.0)
        val plan = plan(experienced)
        assertTrue(assertNotNull(RacePlanFit.fit(plan)).capLimited)
        assertEquals(4, plan.spec.buildHoldWeeks)
        assertTrue(RacePlanFit.peak(plan) <= 60 * mile + 1e-6, "${RacePlanFit.peak(plan) / mile}")
        // The 45 mi marathon builds to main's weekly volumes (main b131b522's plan for it).
        val main =
            listOf(44.9, 44.9, 44.9, 44.9, 49.9, 49.9, 49.9, 49.9, 55.0, 55.0, 55.0, 55.0, 59.8, 59.9, 59.9, 52.7, 45.5, 29.9)
        val at45 = plan(case(MARATHON_M, 5, 18, 45.0, 13.5, 45.0))
        assertEquals(4, at45.spec.buildHoldWeeks)
        assertEquals(main, at45.weeks.map { (it.volume / mile * 10).roundToInt() / 10.0 })
        // The user's half misses both needs, and 3-week holds build further toward both.
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, plan(usersHalf(4)).spec.buildHoldWeeks)
    }

    @Test
    fun `a capped plan that misses its peak takes the 3-week hold toward the peak and toward the cap`() {
        // A 20 mi marathon on 4 runs at VDOT 33.8: 150 minutes is 12.4 mi, so the long run is capped; its 4-week peak,
        // about 32 mi, misses the 40 mi need, and 3-week holds take it to about 39.8 mi.
        val twenty = case(MARATHON_M, 4, 19, 20.0, 6.0, 33.8)
        val held = plan(twenty)
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, held.spec.buildHoldWeeks)
        val four = fourWeek(twenty)
        assertTrue(assertNotNull(RacePlanFit.fit(four)).capLimited)
        assertTrue(RacePlanFit.peak(held) > RacePlanFit.peak(four) + 5 * mile, "${RacePlanFit.peak(held) / mile}")
        // A 25 mi marathon on 5 runs: its long run, well under the 12.4 mi cap, grows toward it with the hold.
        val below = case(MARATHON_M, 5, 19, 25.0, 8.0, 33.8)
        val fourBelow = assertNotNull(RacePlanFit.fit(fourWeek(below)))
        assertTrue(fourBelow.capLimited && fourBelow.longRunTargetMissed, "$fourBelow")
        val heldBelow = plan(below)
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, heldBelow.spec.buildHoldWeeks)
        assertTrue(RacePlanFit.longest(heldBelow) > fourBelow.longest + fourBelow.tolerance)
        assertTrue(RacePlanFit.longest(heldBelow) <= assertNotNull(fourBelow.runCap) + 1e-6)
    }

    /** [case]'s plan held 4 weeks a level, at its own default ceiling. */
    private fun fourWeek(case: PlanGrid.Case): GeneratedPlan {
        val unbounded =
            PlanFixtures
                .spec(
                    PlanGrid.request(case).copy(volumeCeiling = PlanGenerator.LARGEST_CEILING),
                ).copy(buildHoldWeeks = 4)
        return PlanGenerator.generate(unbounded.copy(volumeCeiling = PlanGenerator.safeRampPeak(unbounded)))
    }

    @Test
    fun `a level above the past year's biggest week keeps its 4-week hold`() {
        // From 20 mi, where 5 steps are under 30% of each level: past 26 mi a level holds 4 weeks.
        assertEquals(
            listOf(20, 20, 20, 25, 25, 25, 30, 30, 30, 30, 35, 35, 35, 35).map { it * mile },
            ProgressionRule.levels(20 * mile, null, 5, mile, 14, buildHoldWeeks = 3, fullHoldAbove = 26 * mile),
        )
        // A 16 mi past-year peak: the user's levels to 12.7 mi hold 3 weeks, the first above it, 16.6 mi, 4.
        val request = PlanGrid.request(usersHalf(4)).withBasis { copy(peakWeek = 16 * mile) }
        val plan = PlanGenerator.generate(PlanFixtures.spec(request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request))))
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, plan.spec.buildHoldWeeks)
        val runs = levelRuns(checkNotNull(plan.intent.levels).weeks)
        assertEquals(listOf(3, 3, 3, 3, 4), runs.take(5))
        assertNull(NewTerritory.shortHoldWeek(plan))
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a 5K or mile plan short of its needs never suggests a shorter race`() {
        for (distance in listOf(FIVE_K_M, PlanGrid.MILE_M)) {
            val short = case(distance, 3, 6, 3.0, 1.5, 33.8)
            val line = lines(short).single()
            assertFalse(line.good)
            assertFalse("shorter" in line.text, line.text)
            assertFalse("later race" in line.text, line.text)
        }
    }

    @Test
    fun `a long run a run cap keeps short of its need, at any distance, advises walk breaks, a shorter race or later`() {
        // The marathon at 45 mi a week, VDOT 45: 150 minutes at its easy pace is 15.6 mi, under 16. A slow half, VDOT 24
        // at 30 mi a week: 150 minutes is under 10 mi. A marathon at 25 mi on 4 runs, VDOT 30: 150 minutes is 11.3 mi,
        // and its 11.1 mi long run is under even that, yet nothing would take it to 16.
        val cases =
            listOf(
                case(MARATHON_M, 5, 18, 45.0, 13.5, 45.0),
                case(HALF_MARATHON_M, 5, 16, 30.0, 9.0, 24.0),
                case(MARATHON_M, 4, 18, 25.0, 8.0, 30.0),
            )
        for (case in cases) {
            val fit = assertNotNull(RacePlanFit.fit(plan(case)))
            assertTrue(fit.capLimited, "$fit")
            val readiness = assertNotNull(assess(PlanGrid.request(case), plan(case)))
            assertNull(readiness.moreRuns)
            assertNull(readiness.laterRaceDate)
            val line = lines(case).single()
            val race = raceName(case.distanceM)
            assertFalse(line.good)
            assertTrue(line.text.startsWith("You may not be ready to finish a $race comfortably with this plan."), line.text)
            assertTrue(
                line.text.endsWith("plan walk breaks, choose a shorter race, or come back to this distance once your easy pace is faster."),
                line.text,
            )
            listOf(
                "Consider",
                "runs a week",
                "on or after",
                "weekly mileage",
                "ceiling",
            ).forEach { assertFalse(it in line.text, line.text) }
        }
    }

    @Test
    fun `a long run a waived cap keeps short names the plan's own cap, not the 150 minutes it went past`() {
        // 60 mi a week on 4 runs at VDOT 30: 150 minutes is about 11.3 mi; holding the volume waives it to 15 mi a run,
        // still under the marathon's 16.
        val case = case(MARATHON_M, 4, 18, 60.0, 15.0, 30.0)
        val fit = assertNotNull(RacePlanFit.fit(plan(case)))
        assertTrue(fit.capWaived && fit.capLimited, "$fit")
        val text = lines(case).first { !it.good && "long run" in it.text }.text
        assertTrue("This plan's runs go to 15 mi, past Daniels' 150 minutes only to hold your current volume" in text, text)
        assertFalse("Daniels caps a long run at" in text, text)
        assertTrue(text.endsWith("come back to this distance once your easy pace is faster."), text)
    }

    @Test
    fun `a marathon whose volume holds its long run back keeps the levers, offering more runs only when they meet the needs`() {
        // VDOT 65: 150 minutes is past 16 mi. 30 mi a week over 4 runs in 12 weeks falls short by volume, not by the cap.
        val fast = case(MARATHON_M, 4, 12, 30.0, 9.0, 65.0)
        val fit = assertNotNull(RacePlanFit.fit(plan(fast)))
        assertFalse(fit.meets)
        assertFalse(fit.capLimited)
        val readiness = assertNotNull(assess(PlanGrid.request(fast), plan(fast)))
        val text = lines(fast).single().text
        assertTrue(text.startsWith("You may not be ready to finish a marathon comfortably with this plan."), text)
        assertFalse("weekly mileage" in text, text)
        assertFalse("walk breaks" in text, text)
        assertEquals(readiness.moreRuns != null, "runs a week, this plan would meet those needs" in text, text)
        assertTrue("Consider" in text, text)
    }

    @Test
    fun `a later race is offered only where one meets the needs`() {
        // VDOT 65 at 10 mi a week on 3 runs: 150 minutes is past 16 mi, but no plan within the 30-week longest builds to
        // the marathon's needs, so only a shorter race is left.
        val volume = case(MARATHON_M, 3, 26, 10.0, 5.0, 65.0)
        val readiness = assertNotNull(assess(PlanGrid.request(volume), plan(volume)))
        assertFalse(readiness.fit.capLimited)
        assertNull(readiness.laterRaceDate)
        val text = lines(volume).single().text
        assertFalse("later race" in text || "on or after" in text, text)
        assertTrue(text.endsWith("Consider a shorter race."), text)
    }

    @Test
    fun `a typed ceiling is named only when the plan at the default builds further toward a missed need`() {
        val half = case(HALF_MARATHON_M, 5, 12, 15.0, 5.0, 45.0)
        val blank = assertNotNull(assess(PlanGrid.request(half), plan(half)))
        assertNull(blank.limitingCeiling)
        val typed = PlanGrid.request(half).copy(volumeCeiling = 18 * mile)
        val readiness = assertNotNull(assess(typed, PlanGenerator.generate(PlanFixtures.spec(typed))))
        assertEquals(18 * mile, readiness.limitingCeiling)
        val note = note(half, plan(half)).lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(readiness))
        assertTrue("Your weekly ceiling of 18 mi holds this plan back" in note.single().text, note.single().text)

        // A marathon at 35 mi a week from a 3 mi long run: the per-run guard, not the ceiling, holds its 10 mi long run,
        // so the plan at the default builds no further toward the 16 mi it misses.
        val guarded = case(MARATHON_M, 5, 10, 35.0, 3.0, 33.8)
        val default = checkNotNull(PlanRequestValidator.defaultCeiling(PlanGrid.request(guarded)))
        val atTyped = PlanGrid.request(guarded).copy(volumeCeiling = default - 4 * mile)
        val held = assertNotNull(assess(atTyped, PlanGenerator.generate(PlanFixtures.spec(atTyped))))
        assertFalse(held.fit.meets)
        assertNull(held.limitingCeiling)
    }

    @Test
    fun `a pending preview checks instead of reading a good spot, and a plan meeting the needs leaves the note as it was`() {
        val ten = case(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)
        val note = note(ten, plan(ten))
        val unjudged = note.lines(::value, ::threshold, ::raceName)
        assertTrue(unjudged.first().good)

        val pending = note.lines(::value, ::threshold, ::raceName, PlanReadinessState.Pending)
        assertEquals(CHECKING_LINE, pending.first().text)
        assertTrue(pending.none { it.good }, "$pending")

        val met = assertNotNull(assess(PlanGrid.request(ten), plan(ten)))
        assertTrue(met.fit.meets)
        assertEquals(unjudged, note.lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(met)))
    }

    @Test
    fun `a Singles plan's needs are their distances at the middle of its E band`() {
        val singles = case(HALF_MARATHON_M, 5, 16, 20.0, 6.0, 45.0, SinglesMethod())
        val plan = plan(singles)
        val fit = assertNotNull(RacePlanFit.fit(plan))
        assertEquals(VolumeUnit.TIME_SEC, fit.unit)
        assertEquals(10 * plan.bands.e.midSecPerMi, fit.neededLongRun, 1e-6)
        assertEquals(30 * plan.bands.e.midSecPerMi, fit.neededPeak, 1e-6)
    }

    @Test
    fun `a 3-week plan whose time away would take a week past n - k of n keeps the 4-week hold`() {
        // 4 mi a week over 4 runs to a 5K: the 3-week plan's first rise lands in week 3, away its first run day each
        // of weeks 0 to 3, and its three runs left would hold more than three-quarters of the week without the time away.
        // (From 2.5 mi over 3 runs, its first rise, at most 30% of 2.5 mi, is now too small to.) The athlete ran their
        // 4 mi in one run the day before, so the spike guard holds none of the first weeks' runs: with no run to read, it
        // would hold the plan's runs to its own short ones, and the runs left would stay small.
        val plain =
            PlanFixtures
                .request(
                    DanielsMethod(),
                    runsPerWeek = 4,
                    raceDistanceM = FIVE_K_M,
                    ceiling = null,
                    currentVolume =
                        4.0 * mile,
                ).withBasis { copy(recentRuns = listOf(RunVolume(PlanFixtures.START.minusDays(1).toKotlinLocalDate(), 4.0 * mile))) }
        val ceiling = PlanRequestValidator.defaultCeiling(plain)
        val unheld = PlanFixtures.spec(plain.copy(volumeCeiling = ceiling))
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, unheld.buildHoldWeeks)
        val awayDay = java.time.DayOfWeek.valueOf(schedule(unheld).runDays.first { it != kotlinx.datetime.DayOfWeek.SUNDAY }.name)
        val away = PlanFixtures.away(*(0..3).map { PlanFixtures.day(it, awayDay)..PlanFixtures.day(it, awayDay) }.toTypedArray())
        val shortPlan = PlanGenerator.generate(unheld.copy(availability = away))
        assertFalse(PlanGenerator.keepsAwayShare(shortPlan, PlanGenerator.generate(unheld)))

        val spec = PlanFixtures.spec(plain.copy(volumeCeiling = ceiling, availability = away))
        assertEquals(ProgressionRule.BUILD_HOLD_WEEKS, spec.buildHoldWeeks)
        val plan = PlanGenerator.generate(spec)
        AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
    }

    @Test
    fun `the search for a fix yields between plans, so a single-threaded UI draws and the next input change cancels it`() =
        runTest {
            val four = usersHalf(4)
            val request = PlanGrid.request(four)
            val plan = plan(four)
            var ticks = 0
            val ticker =
                launch {
                    while (true) {
                        ticks++
                        yield()
                    }
                }
            assertNotNull(PlanReadiness.assess(request, plan))
            ticker.cancel()
            assertTrue(ticks > 2, "the UI ran $ticks times during the search")

            var finished = false
            val search = launch { PlanReadiness.assess(request, plan).also { finished = true } }
            yield()
            search.cancel()
            search.join()
            assertFalse(finished)
        }

    /** How many weeks each level of [levels] runs, in order. */
    private fun levelRuns(levels: List<Double>): List<Int> =
        levels
            .fold(mutableListOf<Pair<Double, Int>>()) { runs, level ->
                if (runs.lastOrNull()?.first == level) runs[runs.size - 1] = level to runs.last().second + 1 else runs += level to 1
                runs
            }.map { it.second }
}
