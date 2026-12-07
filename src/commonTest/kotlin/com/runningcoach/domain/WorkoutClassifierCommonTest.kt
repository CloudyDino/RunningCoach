package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkoutClassifierCommonTest {
    @Test
    fun `race dates and negative days classify consistently`() {
        val start = LocalDate(2027, 3, 1)
        val race = LocalDate(2027, 3, 8)
        val workouts =
            listOf(
                PlanWorkout(1, 7, -1, "Easy", null, null),
                PlanWorkout(2, 7, 7, "Race day", null, null),
                PlanWorkout(3, 7, 8, "Easy", null, null),
            )
        val plan = WorkoutClassifier.classify(FolderSnapshot(7, "Plan", start), workouts, DanielsMethod(), race)

        assertEquals(listOf(LocalDate(2027, 2, 28), race, LocalDate(2027, 3, 9)), plan.workouts.map { it.date })
        assertEquals(listOf(-1, 1, 1), plan.workouts.map { it.weekIndex })
        assertEquals(WorkoutKind.RACE, plan.workouts[1].kind)
    }

    @Test
    fun `a generated race week never gets a fallback long run`() {
        val start = LocalDate(2027, 3, 1)
        val race = LocalDate(2027, 3, 7)
        val workouts =
            listOf(0, 1, 2).map { day ->
                val step = LeafStep("Easy", null, (day + 1) * 1000.0, DistanceUnit.KM, null, StepIntensity.ACTIVE)
                PlanWorkout(day.toLong(), 7, day, "Easy", null, WorkoutDoc(listOf(step)))
            }
        val folder = FolderSnapshot(7, "Plan", start)

        val generated = WorkoutClassifier.classify(folder, workouts, DanielsMethod(), race)
        assertEquals(List(3) { WorkoutKind.EASY }, generated.workouts.map { it.kind })
        val external = WorkoutClassifier.classify(folder, workouts, DanielsMethod(), race, external = true)
        assertEquals(listOf(WorkoutKind.EASY, WorkoutKind.EASY, WorkoutKind.LONG), external.workouts.map { it.kind })
    }
}
