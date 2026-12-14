package com.runningcoach.testing

import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.volume
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SPEC AC 88–100 on a generated plan, measured from its steps and never from the generator's own down-week code. */
object DownWeekChecks {
    // A down week's volume and long run as a share of the full week before it (SPEC AC 91, 94).
    private const val SHARE = 0.8

    // Plans this long or shorter, lead-in included, have no down week (SPEC AC 90).
    private const val MAX_WEEKS_WITHOUT = 8

    // The last full week a down week may fall on is B − 2 (SPEC AC 88, 89), B − 1 in a Base plan.
    private const val WEEKS_BEFORE_PEAK = 2
    private const val WEEKS_BEFORE_BASE_END = 1

    private const val EPSILON = 1e-6

    // The labels a down-week run may carry: its easy running and, in Daniels plans, strides (SPEC AC 93).
    private val DOWN_WEEK_LABELS = setOf(StepLabels.EASY, StepLabels.LONG, StepLabels.STRIDES, StepLabels.WALK_BACK)

    /**
     * AC 88–100 on [plan] against [off], the same spec with down weeks Off. [lowerBound] asserts AC 92, which holds
     * for the marathon-capable fixture athlete. Every full week that is not a down week equals [off]'s (AC 95) but for a
     * Daniels Base plan's hill-sprint reps, which pause on its down weeks (AC 115): a run carrying them is compared by its
     * day and the whole units it was planned at, every other workout exactly. The per-run guard counts each down week as
     * the week it replaced ([PlanFixtures.perRunGuards]). A later week's equality is waived only when the down week
     * changed that run's 30-day reference; those runs still have to pass the spike cap.
     */
    fun assertDownWeeks(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        lowerBound: Boolean = true,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val rounding = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        // A hill-sprint run counts at the whole units it was planned at, its reps riding inside them (AC 115).
        val volume = { index: Int -> PlanFixtures.plannedWeekVolume(plan, index, unit) }
        val runs = { p: GeneratedPlan, index: Int -> p.workouts.filter { it.weekIndex == index && it.kind != WorkoutKind.RACE } }
        val run = { w: PlannedWorkout -> PlanFixtures.stepVolume(w, unit) }
        val longest = { index: Int -> runs(plan, index).single { it.kind == WorkoutKind.LONG }.let(run) }
        val flagged = plan.weeks.filter { it.downWeek }

        assertTrue(off.weeks.none { it.downWeek }, "AC 90 a plan with down weeks Off has none")
        // AC 88-90, 97, 100: full weeks m(N + 1) through B − 2, through B − 1 in a Base plan, which has no peak to rest
        // for, less those whose week before cannot hold a long run and an easy run at the method minimum.
        val every = spec.downWeekEvery
        val lastDownWeek = spec.buildWeeks - if (spec.goal.type == PlanType.BASE) WEEKS_BEFORE_BASE_END else WEEKS_BEFORE_PEAK
        val expected =
            if (every == null || spec.weeks <= MAX_WEEKS_WITHOUT) {
                emptyList()
            } else {
                (1..lastDownWeek).filter { it % (every + 1) == 0 }.filter { w ->
                    val previous = spec.weekIndex(w - 1)
                    floorUnits(SHARE * volume(previous), rounding) >= 2 * floorUnits(method.easyRunMinimum, rounding) &&
                        floorUnits(SHARE * longest(previous), rounding) * rounding >= method.easyRunMinimum - EPSILON
                }
            }
        assertEquals(expected, flagged.map { it.fullWeek }, "AC 88-90, 97, 100 down weeks")
        assertEquals(off.weeks.map { it.phase }, plan.weeks.map { it.phase }, "AC 100 phases")

        val guards = PlanFixtures.perRunGuards(plan, off)
        val spikeReferences = { candidate: GeneratedPlan ->
            val history =
                RunSpikeGuard
                    .withPostRace(candidate.spec.basis.recentRuns, candidate.intent, unit)
                    .toMutableList()
            candidate.workouts
                .filter { it.kind != WorkoutKind.RACE }
                .sortedBy { it.date }
                .associate { run ->
                    val reference = RunSpikeGuard.recentLongest(run.date, history)
                    history += RunVolume(run.date, PlanFixtures.stepVolume(run, unit))
                    run.date to reference
                }
        }
        val planReferences = spikeReferences(plan)
        val offReferences = spikeReferences(off)

        for (week in flagged) {
            val i = week.index
            val previous = i - 1
            val label = "down week ${week.fullWeek}"
            val down = runs(plan, i)
            assertTrue(volume(i) <= SHARE * volume(previous) + EPSILON, "AC 91 $label ${volume(i)} vs ${volume(previous)}")
            if (lowerBound) {
                val floor = SHARE * volume(previous) - ProgressionRule.roundingTolerance(unit)
                // After a Daniels Upper week whose runs all sit at the band's longest run, every down-week run sits at
                // its long-run cap, within the rounding tolerance (strides' walk backs go uncounted): it holds no more.
                val cap = floorUnits(SHARE * longest(previous) + EPSILON * rounding, rounding) * rounding
                val full =
                    plan.intent.danielsMaxRun != null &&
                        down.all { run(it) >= cap - ProgressionRule.roundingTolerance(unit) - EPSILON }
                assertTrue(volume(i) >= floor - EPSILON || full, "AC 92 $label ${volume(i)} under $floor")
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
                runs(plan, index).forEach { assertTrue(run(it) <= guards[index] + EPSILON, "AC 99 week $index run $it") }
            }
        }

        val hills = { w: PlannedWorkout -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.HILL_SPRINTS) } }
        for (week in plan.weeks.filter { it.fullWeek != null && !it.downWeek }) {
            val i = week.index
            val changedSpikeHistory =
                runs(plan, i).any { run ->
                    planReferences[run.date] != offReferences[run.date]
                }
            val same = { p: GeneratedPlan ->
                p.workouts.filter { it.weekIndex == i }.map {
                    if (hills(
                            it,
                        )
                    ) {
                        listOf(
                            it.day,
                            StepLabels.HILL_SPRINTS,
                            plannedUnits(it, unit),
                        )
                    } else {
                        listOf(it.day, it.name, it.description, it.volume)
                    }
                }
            }
            if (changedSpikeHistory) {
                for (run in runs(plan, i)) {
                    val reference = planReferences[run.date]
                    if (reference != null) {
                        assertTrue(
                            PlanFixtures.stepVolume(run, unit) <= RunSpikeGuard.LIMIT * reference + EPSILON,
                            "AC 95 spike week $i run $run",
                        )
                    }
                }
            } else {
                assertEquals(same(off), same(plan), "AC 95 week $i")
            }
            if (!changedSpikeHistory && plan.workouts.none { it.weekIndex == i && hills(it) }) {
                assertEquals(off.weeks[i].volume, week.volume, "AC 95 week $i volume")
            } else if (!changedSpikeHistory) {
                val planned = { p: GeneratedPlan -> PlanFixtures.plannedWeekVolume(p, i, unit) }
                assertEquals(planned(off), planned(plan), EPSILON, "AC 95 week $i planned volume")
            }
        }
    }

    /** The whole [ProgressionRule.roundingUnit]s [run] was planned at, its hill-sprint reps riding inside them (AC 115). */
    private fun plannedUnits(
        run: PlannedWorkout,
        unit: VolumeUnit,
    ): Int = ceil(PlanFixtures.stepVolume(run, unit) / ProgressionRule.roundingUnit(unit, DistanceUnit.MI) - EPSILON).toInt()

    private fun floorUnits(
        volume: Double,
        unit: Double,
    ): Int = floor(volume / unit + EPSILON).toInt()
}
