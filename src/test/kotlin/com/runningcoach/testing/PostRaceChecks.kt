package com.runningcoach.testing

import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIFTEEN_K_M
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.desktopSchedule
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.volume
import kotlinx.datetime.toJavaLocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SPEC AC 122–128 on a Post-race plan built without time away, from its steps and the AC's own tables, never from the
 * generator's recovery code.
 */
object PostRaceChecks {
    private const val EPSILON = 1e-6

    // Keeps an exact whole unit from flooring one short.
    private const val FLOOR_SLACK = 1e-9

    /** Recovery length in days by race distance (SPEC AC 122). */
    val RECOVERY_DAYS =
        mapOf(METERS_PER_MILE to 7, FIVE_K_M to 7, TEN_K_M to 7, FIFTEEN_K_M to 14, HALF_MARATHON_M to 35, MARATHON_M to 35)

    /** The marathon's most runs by recovery week (SPEC AC 125). */
    val MARATHON_RUNS = listOf(3, 3, 4, 4, 5)

    // The labels a recovery run may carry after its easy step: Daniels' strides (SPEC AC 126).
    private val STRIDE_LABELS = setOf(StepLabels.STRIDES, StepLabels.WALK_BACK)

    /** Recovery day [day]'s share of V_race after a [distanceM] race, null on a rest day (SPEC AC 123, 124). */
    fun share(
        distanceM: Double,
        day: Int,
    ): Double? =
        when (distanceM) {
            HALF_MARATHON_M ->
                when (day) {
                    in 1..5 -> null
                    in 6..12 -> 0.50
                    in 13..19 -> 0.75
                    else -> 1.00
                }
            MARATHON_M ->
                when (day) {
                    in 1..2 -> null
                    in 3..18 -> 0.50
                    else -> 0.75
                }
            FIFTEEN_K_M -> if (day <= 7) 0.50 else 0.75
            else -> if (day <= 4) 0.50 else 0.75
        }

    /**
     * AC 122–128 on [plan]: every run an easy step on a scheduled, kept, non-rest recovery day from the start date through
     * the last recovery day; each exactly share × V_race (the plan's current volume) ÷ the runs its recovery week keeps,
     * floored to the unit, within the per-run guard, however it compares with its week's other runs, as none is a long
     * run (AC 126); every such day whose run reaches the method minimum holding one; and Daniels' strides on exactly one
     * run of the last 7 days.
     */
    fun assertRecoveryPlan(plan: GeneratedPlan) {
        val spec = plan.spec
        val postRace = assertIs<PlanGoal.PostRace>(spec.goal).race
        val raceDate = postRace.raceDate.toJavaLocalDate()
        val method = spec.method
        val unit = method.volumeUnit
        val step = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        val distance = postRace.raceDistanceM
        val vRace = spec.currentVolume
        val days = RECOVERY_DAYS.getValue(distance)
        val lastDay = raceDate.plusDays(days.toLong())
        val dayOf = { w: PlannedWorkout -> ChronoUnit.DAYS.between(raceDate, w.date.toJavaLocalDate()).toInt() }
        val runDays = desktopSchedule(spec).runDays
        val guards = PlanFixtures.perRunGuards(plan)
        val floorToStep = { v: Double -> floor(v / step + FLOOR_SLACK) * step }

        assertEquals(PlanType.POST_RACE, plan.intent.planType)
        assertNull(plan.laterRaceNote, "AC 49")
        assertEquals(lastDay, spec.endDate.toJavaLocalDate(), "AC 122 end")
        assertTrue(plan.weeks.none { it.downWeek }, "AC 126 no down week")
        plan.weeks.forEach { assertEquals(if (it.fullWeek == null) null else PlanPhaseName.BASE, it.phase, "AC 126 phase $it") }

        // Each recovery week's kept run days: its scheduled ones nearest its end, at most the marathon's count (AC 125).
        val kept =
            (1..days / DAYS_PER_WEEK).associateWith { r ->
                val scheduled =
                    (DAYS_PER_WEEK * (r - 1) + 1..DAYS_PER_WEEK * r).filter {
                        raceDate.plusDays(it.toLong()).dayOfWeek in
                            runDays
                    }
                scheduled.takeLast(if (distance == MARATHON_M) minOf(scheduled.size, MARATHON_RUNS[r - 1]) else scheduled.size)
            }
        val expectedBase =
            kept
                .flatMap { (_, keptDays) -> keptDays.map { it to keptDays.size } }
                .mapNotNull { (day, runs) ->
                    val date = raceDate.plusDays(day.toLong())
                    val share = share(distance, day) ?: return@mapNotNull null
                    if (date < spec.startDate.toJavaLocalDate()) return@mapNotNull null
                    val guard = floorToStep(guards[ChronoUnit.WEEKS.between(spec.folderStart.toJavaLocalDate(), date).toInt()] + EPSILON)
                    date to minOf(floorToStep(vRace * share / runs), guard)
                }.toMap()
        val expected = expectedBase

        if (distance == MARATHON_M) {
            for ((r, keptDays) in kept) {
                val count = plan.workouts.count { (dayOf(it) + DAYS_PER_WEEK - 1) / DAYS_PER_WEEK == r }
                assertTrue(count <= minOf(MARATHON_RUNS[r - 1], spec.runsPerWeek) && count <= keptDays.size, "AC 125 week $r: $count")
            }
        }
        for (workout in plan.workouts) {
            val leaves = PlanFixtures.leaves(workout)
            val day = dayOf(workout)
            assertEquals(WorkoutKind.EASY, workout.kind, "AC 126 $workout")
            assertTrue(leaves.first().hasLabel(StepLabels.EASY) && leaves.first().pace == plan.bands.e, "AC 126 $workout")
            leaves.drop(1).forEach { leaf -> assertTrue(STRIDE_LABELS.any { leaf.hasLabel(it) }, "AC 126 $leaf in $workout") }
            assertTrue(
                workout.date.toJavaLocalDate() >= spec.startDate.toJavaLocalDate() && workout.date.toJavaLocalDate() <= lastDay,
                "AC 128 $workout",
            )
            assertTrue(day >= 1 && share(distance, day) != null, "AC 123 day $day: $workout")
            assertTrue(leaves.first().volume(unit) >= method.easyRunMinimum - EPSILON, "AC 124 minimum $workout")

            val want =
                expected[workout.date.toJavaLocalDate()] ?: throw AssertionError("AC 125 run on a day its week does not keep: $workout")
            val actual = PlanFixtures.stepVolume(workout, unit)
            if (actual > want + EPSILON) {
                assertEquals(WorkoutKind.EASY, workout.kind, "only an easy run can receive volume")
                val weekTarget =
                    expected
                        .filterKeys { date ->
                            ChronoUnit.WEEKS.between(spec.folderStart.toJavaLocalDate(), date).toInt() == workout.weekIndex
                        }.values
                        .sum()
                val weekActual = plan.workouts.filter { it.weekIndex == workout.weekIndex }.sumOf { PlanFixtures.stepVolume(it, unit) }
                assertTrue(weekActual <= weekTarget + EPSILON, "AC 124 redistributed week $weekActual over $weekTarget")
            } else {
                assertTrue(actual <= want + EPSILON, "AC 124 $workout $actual over $want")
            }
        }
        expected.entries
            .groupBy { (date, _) -> ChronoUnit.WEEKS.between(spec.folderStart.toJavaLocalDate(), date).toInt() }
            .forEach { (week, entries) ->
                val target = entries.sumOf { it.value }
                val actual = plan.workouts.filter { it.weekIndex == week }.sumOf { PlanFixtures.stepVolume(it, unit) }
                assertTrue(actual <= target + EPSILON, "AC 124 week $week $actual over its recovery target $target")
            }
        val planned = plan.workouts.map { it.date.toJavaLocalDate() }.toSet()
        expected.filterValues { it >= method.easyRunMinimum - EPSILON }.keys.forEach { assertTrue(it in planned, "AC 124 no run on $it") }

        val history = RunSpikeGuard.withPostRace(spec.basis.recentRuns, plan.intent, unit).toMutableList()
        plan.workouts.sortedBy { it.date }.forEach { run ->
            assertTrue(RunSpikeGuard.passes(run.date, run.volume, history), "AC 126 spike $run")
            history += RunVolume(run.date, run.volume)
        }

        val withStrides = plan.workouts.filter { PlanFixtures.leaves(it).size > 1 }
        when (method.id) {
            MethodId.DANIELS -> {
                assertEquals(1, withStrides.size, "AC 126 strides on $withStrides")
                assertTrue(dayOf(withStrides.single()) > days - DAYS_PER_WEEK, "AC 126 strides in the last 7 days")
            }
            MethodId.SINGLES -> assertEquals(emptyList(), withStrides, "AC 126 Singles strides")
        }
    }
}
