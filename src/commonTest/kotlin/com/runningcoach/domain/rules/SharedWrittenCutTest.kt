package com.runningcoach.domain.rules

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SharedWrittenCutTest {
    @Test
    fun `equal but distinct steps retain their own rounded cuts`() {
        val first = LeafStep(StepLabels.EASY, null, METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE)
        val steps =
            listOf(
                first,
                first.copy(),
                first.copy(distanceM = 0.7 * METERS_PER_MILE),
            )
        val workout = PlanWorkout(7, 10, 0, "Easy", null, WorkoutDoc(steps))
        val plan = WorkoutClassifier.classify(FolderSnapshot(10, "Plan", LocalDate(2027, 3, 1)), listOf(workout), DanielsMethod(), null)
        val cut = assertNotNull(shortened(plan, plan.workouts.single(), steps, 0.9 * METERS_PER_MILE))
        assertEquals(listOf(0.67, 0.66, 0.47), cut.map { kotlin.math.round((it as LeafStep).distanceM!! / METERS_PER_MILE * 100) / 100 })
    }

    @Test
    fun `a repeated reference mapped to a zero cut is removed at every occurrence`() {
        val short = LeafStep(StepLabels.EASY, null, 0.01 * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE)
        val long = short.copy(distanceM = 10.0 * METERS_PER_MILE)
        val steps = listOf(short, short, long)
        val workout = PlanWorkout(7, 10, 0, "Easy", null, WorkoutDoc(steps))
        val plan = WorkoutClassifier.classify(FolderSnapshot(10, "Plan", LocalDate(2027, 3, 1)), listOf(workout), DanielsMethod(), null)
        val cut = assertNotNull(shortened(plan, plan.workouts.single(), steps, 9.92 * METERS_PER_MILE))
        assertEquals(1, cut.size)
        assertEquals(0.1, kotlin.math.round((cut.single() as LeafStep).distanceM!! / METERS_PER_MILE * 100) / 100)
    }

    @Test
    fun `multiple easy steps are cut without exceeding the requested volume`() {
        val steps =
            listOf(
                LeafStep(StepLabels.EASY, null, 0.7 * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE),
                LeafStep(StepLabels.EASY, null, 2.9 * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE),
            )
        val workout = PlanWorkout(7, 10, 0, "Easy", null, WorkoutDoc(steps))
        val plan = WorkoutClassifier.classify(FolderSnapshot(10, "Plan", LocalDate(2027, 3, 1)), listOf(workout), DanielsMethod(), null)
        val cut = assertNotNull(shortened(plan, plan.workouts.single(), steps, 0.9 * METERS_PER_MILE))
        val distances = cut.map { (it as LeafStep).distanceM!! / METERS_PER_MILE }
        assertEquals(listOf(0.53, 2.17), distances.map { kotlin.math.round(it * 100) / 100 })
        assertTrue(distances.sum() <= 2.7 + 1e-9)
    }

    @Test
    fun `percentage rounding keeps a small violation visible`() {
        assertEquals("35.4", percentageAboveLimit(0.3531, 0.35))
        assertEquals("36", percentageAboveLimit(0.358, 0.35))
    }
}
