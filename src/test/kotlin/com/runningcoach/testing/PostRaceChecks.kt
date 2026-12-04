package com.runningcoach.testing

import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.FIFTEEN_K_M
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.schedule
import com.runningcoach.domain.volume
import java.time.temporal.ChronoUnit
import kotlin.math.floor
import kotlin.test.assertEquals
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
     * the last recovery day; each at share × V_race ÷ the runs its recovery week keeps, floored to the unit, within the
     * per-run guard, and shortened only as the longest run of a full week held to the long-run share; every such day
     * whose run reaches the method minimum holding one; and Daniels' strides on exactly one run of the last 7 days.
     */
    fun assertRecoveryPlan(plan: GeneratedPlan) {
        val spec = plan.spec
        val postRace = checkNotNull(spec.postRace)
        val method = spec.method
        val unit = method.volumeUnit
        val step = ProgressionRule.roundingUnit(unit)
        val distance = postRace.raceDistanceM
        val vRace = checkNotNull(postRace.vRace)
        val days = RECOVERY_DAYS.getValue(distance)
        val lastDay = postRace.raceDate.plusDays(days.toLong())
        val dayOf = { w: PlannedWorkout -> ChronoUnit.DAYS.between(postRace.raceDate, w.date).toInt() }
        val runDays = schedule(spec).runDays
        val guards = PlanFixtures.perRunGuards(plan)
        val floorToStep = { v: Double -> floor(v / step + FLOOR_SLACK) * step }

        assertEquals(PlanType.POST_RACE, plan.intent.planType)
        assertNull(plan.laterRaceNote, "AC 49")
        assertEquals(lastDay, spec.endDate, "AC 122 end")
        assertTrue(plan.weeks.none { it.downWeek }, "AC 126 no down week")
        plan.weeks.forEach { assertEquals(if (it.fullWeek == null) null else PlanPhaseName.BASE, it.phase, "AC 126 phase $it") }

        // Each recovery week's kept run days: its scheduled ones nearest its end, at most the marathon's count (AC 125).
        val kept =
            (1..days / DAYS_PER_WEEK).associateWith { r ->
                val scheduled =
                    (DAYS_PER_WEEK * (r - 1) + 1..DAYS_PER_WEEK * r).filter {
                        postRace.raceDate.plusDays(it.toLong()).dayOfWeek in
                            runDays
                    }
                scheduled.takeLast(if (distance == MARATHON_M) minOf(scheduled.size, MARATHON_RUNS[r - 1]) else scheduled.size)
            }
        val expected =
            kept
                .flatMap { (_, keptDays) -> keptDays.map { it to keptDays.size } }
                .mapNotNull { (day, runs) ->
                    val date = postRace.raceDate.plusDays(day.toLong())
                    val share = share(distance, day) ?: return@mapNotNull null
                    if (date < spec.startDate) return@mapNotNull null
                    val guard = floorToStep(guards[ChronoUnit.WEEKS.between(spec.folderStart, date).toInt()] + EPSILON)
                    date to minOf(floorToStep(vRace * share / runs), guard)
                }.toMap()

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
            assertTrue(workout.date >= spec.startDate && workout.date <= lastDay, "AC 128 $workout")
            assertTrue(day >= 1 && share(distance, day) != null, "AC 123 day $day: $workout")
            assertTrue(leaves.first().volume(unit) >= method.easyRunMinimum - EPSILON, "AC 124 minimum $workout")

            val want = expected[workout.date] ?: throw AssertionError("AC 125 run on a day its week does not keep: $workout")
            val actual = PlanFixtures.stepVolume(workout, unit)
            val week = plan.workouts.filter { it.weekIndex == workout.weekIndex }.map { PlanFixtures.stepVolume(it, unit) }
            // A full week held to the long-run share may shorten its longest run to it.
            val shortened = workout.weekIndex >= spec.leadInWeeks && method.longRunShareBinds(week.size) && actual >= week.max() - step
            val strides = leaves.size > 1
            assertTrue(actual <= want + EPSILON, "AC 124 $workout $actual over $want")
            if (!shortened) {
                // Strides ride inside their run's whole units, so a run with them may land under a unit short.
                if (strides) {
                    assertTrue(
                        actual > want - step,
                        "AC 124 $workout $actual under $want",
                    )
                } else {
                    assertEquals(want, actual, EPSILON, "AC 124 $workout")
                }
            }
        }
        val planned = plan.workouts.map { it.date }.toSet()
        expected.filterValues { it >= method.easyRunMinimum - EPSILON }.keys.forEach { assertTrue(it in planned, "AC 124 no run on $it") }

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
