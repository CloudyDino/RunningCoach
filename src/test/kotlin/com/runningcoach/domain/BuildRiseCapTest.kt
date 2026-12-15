package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The weekly build-rise cap (DOMAIN "Weekly build-rise cap", user decision 2026-12-14): no full week rises more than the
 * lesser of a per-session step per weekly run and 30% of the full week before it, as the generator builds a plan and as
 * rule 1 judges one.
 */
class BuildRiseCapTest {
    private val mile = METERS_PER_MILE

    // Half a rounding unit of slack, as a week's runs are whole units.
    private val tolerance = 0.05 * mile

    /** [block] with the generator building plans as it did before the cap. */
    private fun <T> withoutCap(block: () -> T): T {
        ProgressionRule.riseCapping = false
        try {
            return block()
        } finally {
            ProgressionRule.riseCapping = true
        }
    }

    /** Full week [index]'s volume as the cap reads it: a down week as the week it replaced. */
    private fun capVolume(
        plan: GeneratedPlan,
        index: Int,
    ): Double = plan.intent.replacedVolumes[index]?.takeIf { plan.weeks[index].downWeek } ?: plan.weeks[index].volume

    /** Each full week after full week 1 of [plan], to its peak, at most 30% over the full week before it. */
    private fun assertRisesCapped(plan: GeneratedPlan) {
        val spec = plan.spec
        for (fullWeek in 2..spec.buildWeeks) {
            val index = spec.weekIndex(fullWeek)
            val cap = ProgressionRule.riseCap(capVolume(plan, index - 1))
            assertTrue(capVolume(plan, index) <= cap + tolerance, "full week $fullWeek ${capVolume(plan, index)} over $cap")
        }
    }

    /** Each week's volume, in the plan's unit per [unit]. */
    private fun weeks(
        plan: GeneratedPlan,
        unit: Double,
    ): String = plan.weeks.joinToString { "%.1f%s".format(it.volume / unit, if (it.downWeek) "↓" else "") }

    @Test
    fun `6 mi a week over 7 runs rises to 7_8 mi, not 13, and holds each level`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 6, weeks = 12, runsPerWeek = 7, raceDistanceM = TEN_K_M)
        val plan = PlanFixtures.generate(request)

        val levels = checkNotNull(plan.intent.levels).weeks.map { it / mile }
        assertEquals(listOf(6.0, 7.8), levels.distinct().take(2).map { (it * 100).toInt() / 100.0 }, "$levels")
        assertTrue(
            levels
                .groupingBy { it }
                .eachCount()
                .values
                .first() >= ProgressionRule.SHORT_BUILD_HOLD_WEEKS,
            "$levels",
        )
        assertRisesCapped(plan)
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Singles hour a week over 6 runs rises 18 minutes, not six steps`() {
        val method = SinglesMethod()
        val request = PlanFixtures.request(method, weeks = 16, runsPerWeek = 6, currentVolume = 3600.0, ceiling = null)
        val plan = PlanFixtures.planAt(request, PlanFixtures.GENEROUS_CEILING)

        val levels = checkNotNull(plan.intent.levels).weeks
        assertEquals(listOf(3600.0, 4680.0), levels.distinct().take(2), "$levels")
        assertRisesCapped(plan)
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a week back from a down week rises from the week the down week replaced, so it is not held back`() {
        val request =
            PlanFixtures
                .requestAtMiles(DanielsMethod(), 10, weeks = 18, runsPerWeek = 6, raceDistanceM = HALF_MARATHON_M)
                .copy(downWeekEvery = 3)
        val plan = PlanFixtures.generate(request)
        val downs = plan.weeks.filter { it.downWeek }.map { it.index }

        assertTrue(downs.isNotEmpty(), weeks(plan, mile))
        val down = downs.first()
        // Each level rises 30% of the one before, under the 6 runs' 6 mi.
        val levels = checkNotNull(plan.intent.levels).weeks
        assertEquals(13.0, levels.distinct()[1] / mile, 1e-9, "$levels")
        assertRisesCapped(plan)
        // The week after the first down week rises from it by more than 30%, back to the level the down week paused.
        assertTrue(plan.weeks[down + 1].volume > ProgressionRule.riseCap(plan.weeks[down].volume), weeks(plan, mile))
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `rule 1 flags a hand-edited week that rises 40%, and its card cuts it back within the cap`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 6, weeks = 12, runsPerWeek = 7, raceDistanceM = TEN_K_M)
        val plan = PlanFixtures.generate(request)
        val spec = plan.spec
        val levels = checkNotNull(plan.intent.levels).weeks
        val rise = spec.weekIndex(levels.indexOfFirst { it > levels.first() } + 1)
        val easy = { p: GeneratedPlan, index: Int -> p.workouts.first { it.weekIndex == index && it.kind == WorkoutKind.EASY } }
        // The week of the first rise, from 6 mi, made 40% larger: within the 13 mi a rise of seven steps would allow.
        val edited =
            easy(plan, rise).let { run ->
                PlanFixtures.withRun(plan, run.date.toJavaLocalDate(), run.volume + 1.4 * plan.weekVolume(rise - 1) - plan.weekVolume(rise))
            }
        val card = { p: GeneratedPlan, index: Int ->
            PlanFixtures
                .analyse(p, p.intent)
                .filter { it.ruleId == Rule.R1.id && it.weekEdits.isNotEmpty() }
                .singleOrNull { s -> s.weekEdits.all { it.date in p.workouts.filter { w -> w.weekIndex == index }.map { w -> w.date } } }
        }

        val cut = checkNotNull(card(edited, rise)) { "no rule 1 card for week $rise" }
        assertTrue("30% over the week before it" in cut.reason, cut.reason)
        val cap = ProgressionRule.riseCap(edited.weekVolume(rise - 1))
        assertTrue(edited.weekVolume(rise) - cut.weekEdits.sumOf { it.cut } <= cap + tolerance, "${cut.weekEdits}")

        // A week the level allows rises past 30% too once the week before it is cut by hand: rule 1 reads the weeks as run.
        val hold = rise + 1
        val skipped =
            plan.workouts
                .filter { it.weekIndex == rise && it.kind == WorkoutKind.EASY }
                .take(3)
                .toSet()
        val cutBefore = plan.copy(workouts = plan.workouts - skipped)
        val slack = ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)
        assertTrue(cutBefore.weekVolume(hold) > ProgressionRule.riseCap(cutBefore.weekVolume(rise)) + slack)
        assertTrue(cutBefore.weekVolume(hold) <= levels[hold - spec.leadInWeeks] + slack, "the level allows it")
        assertTrue(card(cutBefore, hold) != null, "no rule 1 card for week $hold: ${weeks(cutBefore, mile)}")
    }

    /** A 6 mi, 7-run 10K plan, the week of its first rise, and rule 1's week cards on the week after it in [cards]. */
    private fun riseAndHold(): Triple<GeneratedPlan, Int, (List<Suggestion>) -> List<Suggestion>> {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 6, weeks = 12, runsPerWeek = 7, raceDistanceM = TEN_K_M)
        val plan = PlanFixtures.generate(request)
        val levels = checkNotNull(plan.intent.levels).weeks
        val rise = plan.spec.weekIndex(levels.indexOfFirst { it > levels.first() } + 1)
        val dates = plan.workouts.filter { it.weekIndex == rise + 1 }.map { it.date }
        return Triple(plan, rise) { cards ->
            cards.filter { s -> s.ruleId == Rule.R1.id && s.weekEdits.isNotEmpty() && s.weekEdits.all { it.date in dates } }
        }
    }

    @Test
    fun `an empty week sets no build-rise cap, so the week after it is not cut`() {
        val (plan, rise, holdCards) = riseAndHold()
        // Every run of the week deleted, as in intervals.icu: a cap from it would be 0 and cut the next week whole.
        val gap = plan.copy(workouts = plan.workouts.filterNot { it.weekIndex == rise })

        assertEquals(emptyList(), holdCards(PlanFixtures.analyse(gap, gap.intent)).map { it.reason })
    }

    @Test
    fun `a week holding an unreadable run sets no build-rise cap, so the week after it is not cut`() {
        val (plan, rise, holdCards) = riseAndHold()
        // Three of the week's runs unreadable, so it reads as the 3-run cut that a hand edit is flagged after.
        val unread =
            plan.workouts
                .filter { it.weekIndex == rise && it.kind == WorkoutKind.EASY }
                .take(3)
                .map { it.day }
        val written = plan.written().map { if (it.day in unread) it.copy(doc = null) else it }

        assertEquals(emptyList(), holdCards(PlanFixtures.analyse(plan, plan.intent, written = written)).map { it.reason })
    }

    /** [weeks] of five even easy runs each, Monday to Friday from [RuleFixtures.START], [miles] a week. */
    private fun evenWeeks(vararg miles: Double): AnalysedPlan =
        RuleFixtures.plan(
            miles.flatMapIndexed { w, total ->
                (0 until 5).map { d -> RuleFixtures.workout(10L * w + d, 7 * w + d, listOf(RuleFixtures.easyMi(total / 5))) }
            },
        )

    /** Rule 1's suggestions on [input]'s plan. */
    private fun rule1Cards(input: AnalysisInput) = RulesEngine.analyse(input).filter { it.ruleId == Rule.R1.id }

    @Test
    fun `an external plan's cutback week is read as a down week, so the week back is held to its level, not 30% of the cutback`() {
        // 10, 7, 10 mi with no down week recorded: from the 10 mi level, the week back is no rise at all, though it is
        // over 30% more than the 7 mi cutback.
        val walked = { plan: AnalysedPlan ->
            RuleFixtures.input(plan).copy(athleteBasis = ProgressionBasis(currentVolume = 10 * mile), runsPerWeek = 5)
        }

        assertEquals(emptyList(), rule1Cards(walked(evenWeeks(10.0, 7.0, 10.0))).map { it.reason })
        // A rise past 30% of the level is still held to it: 13 mi, under the five runs' 5 mi.
        val steep = rule1Cards(walked(evenWeeks(10.0, 10.0, 10.0, 10.0, 14.0))).single()
        assertTrue("over the 13.0 mi the progression rule allows" in steep.reason, steep.reason)
    }

    @Test
    fun `a calendar week the schedule only partly covers sets no build-rise cap for the week after it`() {
        // Today is Thursday: the 15 mi left this week is not a week the checks judge, so next week's normal 40 mi is not
        // held to 1.3 times it.
        val thursday = RuleFixtures.START.plusDays(3)
        val plan =
            RuleFixtures.plan(
                (3 until 6).map { d -> RuleFixtures.workout(d.toLong(), d, listOf(RuleFixtures.easyMi(5.0))) } +
                    (0 until 5).map { d -> RuleFixtures.workout(10L + d, 7 + d, listOf(RuleFixtures.easyMi(8.0))) },
            )
        val input =
            RuleFixtures.input(plan, today = thursday).copy(
                athleteBasis = ProgressionBasis(currentVolume = 40 * mile),
                runsPerWeek = 5,
                judgedWeeks = setOf(1),
            )

        assertEquals(emptyList(), rule1Cards(input).map { it.reason })
    }

    @Test
    fun `a week the spike guard held is still held to its rise by rule 1, though left out of rule 5's peak`() {
        val volume = 15 * mile
        val request =
            PlanFixtures.request(
                DanielsMethod(),
                weeks = 12,
                runsPerWeek = 4,
                raceDistanceM = MARATHON_M,
                currentVolume = volume,
                ceiling =
                    volume * 3,
            )
        val spec = (PlanRequestValidator.validate(request) as PlanValidation.Ok).spec
        val last =
            spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(spec.peakWeekIndex.toLong())
                .minusDays(15)
        val plan = PlanFixtures.generate(request.copy(availability = PlanFixtures.away(last.minusDays(20)..last)))
        val held = plan.intent.guardHeldWeeks.first()
        val level = checkNotNull(plan.intent.levels).weeks[held - plan.spec.leadInWeeks]
        // The held week's long run lengthened by hand, the week 3 mi over its level, within the ceiling.
        val long = plan.workouts.single { it.weekIndex == held && it.kind == WorkoutKind.LONG }
        val edited = PlanFixtures.withRun(plan, long.date.toJavaLocalDate(), long.volume + level + 3 * mile - plan.weekVolume(held))

        val cards = PlanFixtures.analyse(edited, edited.intent).filter { it.ruleId == Rule.R1.id && it.weekEdits.isNotEmpty() }
        assertTrue(cards.any { card -> card.weekEdits.any { it.date == long.date } }, "no rule 1 card for held week $held")
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `before and after the cap, for the user's half, a 6 mi beginner and a 40 mi runner`() {
        val cases =
            listOf(
                "user's half" to case(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8),
                "6 mi beginner, 7 runs" to case(TEN_K_M, 7, 12, 6.0, 2.0, 33.8),
                "40 mi runner" to case(MARATHON_M, 5, 18, 40.0, 13.0, 45.0),
            )
        for ((name, case) in cases) {
            val with = (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan
            val without = withoutCap { (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan }
            println("$name, weekly volume in mi:\n  before ${weeks(without, mile)}\n  after  ${weeks(with, mile)}")
            assertRisesCapped(with)
            PlanFixtures.assertIntentHolds(with)
        }
    }

    private fun case(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        longestMiles: Double,
        vdot: Double,
    ) = PlanGrid.Case(
        DanielsMethod(),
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
}
