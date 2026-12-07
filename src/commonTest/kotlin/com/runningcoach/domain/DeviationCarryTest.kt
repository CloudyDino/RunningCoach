package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviationCarryTest {
    private val date = LocalDate(2026, 12, 1)
    private val session = PlanWorkout(1, 2, 0, "Easy", "text", null)
    private val replacement = FolderWorkout(0, date, "Easy", "text")
    private val deviation = AcceptedDeviation(1, date, "check", null, "reason")

    @Test
    fun `plan facade retains only live unchanged deviations`() {
        val classified = ClassifiedWorkout(session, date, 0, WorkoutKind.EASY, emptyMap(), emptyMap(), 0.0, false, false, true)
        val plan = AnalysedPlan(FolderSnapshot(2, "Plan", date), DanielsMethod(), emptyMap(), listOf(classified))
        val changed = deviation.copy(date = LocalDate(2026, 12, 2))
        assertEquals(listOf(deviation), PlanDeviations.live(listOf(deviation, changed), plan))
        assertEquals(listOf(IndexedValue(0, deviation)), PlanDeviations.carry(listOf(deviation), plan, listOf(replacement)).carried)
        assertEquals(
            listOf(deviation),
            PlanDeviations.carry(listOf(deviation), plan, listOf(replacement.copy(description = "changed"))).dropped,
        )
    }

    @Test
    fun `only live unchanged sessions are carried`() {
        val sessions = mapOf(1L to (session to date))
        val otherDay = LocalDate(2026, 12, 2)
        val result =
            carryDeviations(listOf(deviation, deviation.copy(date = otherDay)), sessions, listOf(replacement)) { true }
        assertEquals(listOf(IndexedValue(0, deviation)), result.carried)
        assertEquals(mapOf(1L to 0), result.heldAt)
        assertEquals(emptyList(), result.dropped)
        assertEquals(
            listOf(deviation),
            carryDeviations(listOf(deviation), sessions, listOf(replacement.copy(description = "changed"))) {
                true
            }.dropped,
        )
        val peak = deviation.copy(label = checkNotNull(Rule.R5.checkName(PlanIntent(taperWeeks = 1))))
        assertEquals(listOf(peak), carryDeviations(listOf(peak), sessions, listOf(replacement)) { false }.dropped)
        assertEquals(
            listOf(IndexedValue(0, deviation)),
            carryDeviations(listOf(deviation), sessions, listOf(replacement)) { false }.carried,
        )
    }

    @Test
    fun `identical replacement sessions cannot be claimed by two different workouts`() {
        val sessions = mapOf(1L to (session to date), 2L to (session.copy(id = 2) to date))
        val another = deviation.copy(workoutId = 2)
        val result = carryDeviations(listOf(deviation, another), sessions, listOf(replacement)) { true }
        assertEquals(listOf(IndexedValue(0, deviation)), result.carried)
        assertEquals(listOf(another), result.dropped)
        assertEquals(mapOf(1L to 0), result.heldAt)
    }

    @Test
    fun `all target sessions must remain unchanged and retain their new indexes`() {
        val next = LocalDate(2026, 12, 2)
        val second = session.copy(id = 2, name = "Long", description = null)
        val sessions = mapOf(1L to (session to date), 2L to (second to next))
        val targeted = deviation.copy(targets = mapOf(2L to next))
        val revised = listOf(FolderWorkout(1, next, "Long", ""), replacement)
        val result = carryDeviations(listOf(targeted), sessions, revised) { true }
        assertEquals(listOf(IndexedValue(1, targeted)), result.carried)
        assertEquals(mapOf(1L to 1, 2L to 0), result.heldAt)
        assertEquals(listOf(targeted), carryDeviations(listOf(targeted), sessions, revised.drop(1)) { true }.dropped)
    }
}
