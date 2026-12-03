package com.runningcoach.testing

import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.volume
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SPEC AC 88–100 on a generated plan, measured from its steps and never from the generator's own down-week code. */
object DownWeekChecks {
    // A down week's volume and long run as a share of the full week before it (SPEC AC 91, 94).
    private const val SHARE = 0.8

    // Plans this long or shorter, lead-in included, have no down week (SPEC AC 90).
    private const val MAX_WEEKS_WITHOUT = 8

    // The last full week a down week may fall on is B − 2 (SPEC AC 88, 89).
    private const val WEEKS_BEFORE_PEAK = 2

    private const val EPSILON = 1e-6

    // The labels a down-week run may carry: its easy running and, in Daniels plans, strides (SPEC AC 93).
    private val DOWN_WEEK_LABELS = setOf(StepLabels.EASY, StepLabels.LONG, StepLabels.STRIDES, StepLabels.WALK_BACK)

    /**
     * AC 88–100 on [plan] against [off], the same spec with down weeks Off. [lowerBound] asserts AC 92, which holds
     * for the marathon-capable fixture athlete. A non-down week must equal [off]'s whenever the per-run guard the weeks
     * before it give is [off]'s, and when it is not, a week before it was a down week.
     */
    fun assertDownWeeks(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        lowerBound: Boolean = true,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val rounding = ProgressionRule.roundingUnit(unit)
        val volume = { index: Int -> PlanFixtures.weekStepVolume(plan, index, unit) }
        val runs = { p: GeneratedPlan, index: Int -> p.workouts.filter { it.weekIndex == index && it.kind != WorkoutKind.RACE } }
        val run = { w: PlannedWorkout -> PlanFixtures.stepVolume(w, unit) }
        val longest = { index: Int -> runs(plan, index).single { it.kind == WorkoutKind.LONG }.let(run) }
        val flagged = plan.weeks.filter { it.downWeek }

        assertTrue(off.weeks.none { it.downWeek }, "AC 90 a plan with down weeks Off has none")
        // AC 88-90, 97, 100: full weeks m(N + 1) through B − 2, less those whose week before cannot hold a long run and
        // an easy run at the method minimum.
        val every = spec.downWeekEvery
        val expected =
            if (every == null || spec.weeks <= MAX_WEEKS_WITHOUT) {
                emptyList()
            } else {
                (1..spec.buildWeeks - WEEKS_BEFORE_PEAK).filter { it % (every + 1) == 0 }.filter { w ->
                    val previous = spec.weekIndex(w - 1)
                    floorUnits(SHARE * volume(previous), rounding) >= 2 * floorUnits(method.easyRunMinimum, rounding) &&
                        floorUnits(SHARE * longest(previous), rounding) * rounding >= method.easyRunMinimum - EPSILON
                }
            }
        assertEquals(expected, flagged.map { it.fullWeek }, "AC 88-90, 97, 100 down weeks")
        assertEquals(off.weeks.map { it.phase }, plan.weeks.map { it.phase }, "AC 100 phases")

        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val baseline =
            ProgressionRule.baselineRun(
                spec.recentLongestRun,
                spec.currentVolume,
                spec.runsPerWeek,
                spec.currentVolumeEdited,
                ProgressionRule.volumeStep(unit),
                method.easyRunMinimum,
            )
        // The per-run guard (2a AC 56) of week [index]: the full weeks' runs before it, as the plan holds them.
        val guard = { p: GeneratedPlan, index: Int ->
            val earlier = (spec.leadInWeeks until index).flatMap { runs(p, it) }.maxOfOrNull(run) ?: 0.0
            ProgressionRule.perRunLimit(baseline, earlier, step)
        }

        for (week in flagged) {
            val i = week.index
            val previous = i - 1
            val label = "down week ${week.fullWeek}"
            val down = runs(plan, i)
            assertTrue(volume(i) <= SHARE * volume(previous) + EPSILON, "AC 91 $label ${volume(i)} vs ${volume(previous)}")
            if (lowerBound) {
                val floor = SHARE * volume(previous) - ProgressionRule.roundingTolerance(unit)
                assertTrue(volume(i) >= floor - EPSILON, "AC 92 $label ${volume(i)} under $floor")
            }
            assertTrue(down.all { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }, "AC 93 $label kinds $down")
            down.flatMap(PlanFixtures::leaves).forEach { leaf ->
                assertTrue(DOWN_WEEK_LABELS.any { leaf.hasLabel(it) }, "AC 93 $label step $leaf")
            }
            val strides = down.count { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
            assertTrue(strides <= if (method.id == MethodId.DANIELS) 1 else 0, "AC 93 $label $strides runs with strides")
            val longCap = floorUnits(SHARE * longest(previous) + EPSILON * rounding, rounding) * rounding
            assertTrue(down.maxOf(run) <= longCap + EPSILON, "AC 94 $label longest ${down.maxOf(run)} over $longCap")
            down.forEach { assertTrue((it.steps.first() as LeafStep).volume(unit) >= method.easyRunMinimum - EPSILON, "AC 98 $label $it") }
            assertEquals(1, down.count { it.kind == WorkoutKind.LONG }, "AC 98 $label keeps its long run")
            assertTrue(down.any { it.kind == WorkoutKind.EASY }, "AC 98 $label keeps an easy run")
            for (index in listOf(i, i + 1)) {
                runs(plan, index).forEach { assertTrue(run(it) <= guard(plan, index) + EPSILON, "AC 99 week $index run $it") }
            }
        }

        val downIndexes = flagged.map { it.index }
        for (week in plan.weeks.filter { it.fullWeek != null && !it.downWeek }) {
            val i = week.index
            val same = { p: GeneratedPlan ->
                p.workouts.filter { it.weekIndex == i }.map { listOf(it.day, it.name, it.description, it.volume) }
            }
            if (guard(plan, i) == guard(off, i)) {
                assertEquals(same(off), same(plan), "AC 95 week $i")
                assertEquals(off.weeks[i].volume, week.volume, "AC 95 week $i volume")
            } else {
                assertTrue(downIndexes.any { it < i }, "week $i guard differs with no down week before it")
            }
        }
    }

    private fun floorUnits(
        volume: Double,
        unit: Double,
    ): Int = floor(volume / unit + EPSILON).toInt()
}
