package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.FOLDER_ID
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.workout
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Accepted deviations through a revision (move SPEC AC 126, 147–152) on a synthetic week from Mon 7 Dec 2026. */
class PlanDeviationTest {
    private val start = LocalDate.of(2026, 12, 7)

    private fun dec(day: Int) = LocalDate.of(2026, 12, day)

    private val plan =
        WorkoutClassifier.classify(
            FolderSnapshot(FOLDER_ID, "Winter", start),
            listOf(
                workout(1, 1, listOf(easyMi(4.0)), "Easy 4 mi"),
                workout(2, 3, listOf(easyMi(5.0)), "Easy 5 mi"),
                workout(3, 6, listOf(longMi(9.0)), "Long Run 9 mi"),
            ),
            DANIELS,
            null,
        )

    private fun deviation(
        workoutId: Long,
        date: LocalDate,
        label: String = "Limited day",
    ) = AcceptedDeviation(workoutId, date, label, null, "Kept short")

    /** [plan]'s workout [id] as a revised folder from [folderStart] holds it, with [name] if given. */
    private fun revised(
        id: Long,
        folderStart: LocalDate,
        name: String? = null,
    ): FolderWorkout {
        val w = plan.workouts.single { it.workout.id == id }
        val day = ChronoUnit.DAYS.between(folderStart, w.date.toJavaLocalDate()).toInt()
        return FolderWorkout(day, w.date, name ?: w.workout.name, w.workout.description.orEmpty())
    }

    @Test
    fun `RR-2 a rule 5 deviation acknowledges only the check of the plan's own taper, and a revision changing it drops it`() {
        val twoWeeks = PlanIntent(taperWeeks = 2)
        val threeWeeks = PlanIntent(taperWeeks = 3)
        val peak = deviation(3, dec(13), checkNotNull(Rule.R5.checkName(twoWeeks)))

        assertTrue(PlanDeviations.acknowledges(listOf(peak), Rule.R5, null, null, twoWeeks))
        assertFalse(PlanDeviations.acknowledges(listOf(peak), Rule.R5, null, null, threeWeeks))
        assertFalse(PlanDeviations.acknowledges(listOf(peak), Rule.R5, null, null))

        val revisedFolder = listOf(revised(3, start))
        assertEquals(listOf(IndexedValue(0, peak)), PlanDeviations.carry(listOf(peak), plan, revisedFolder).carried)
        val changed = PlanDeviations.carry(listOf(peak), plan, revisedFolder) { it == Rule.R5.checkName(threeWeeks) }
        assertEquals(DeviationCarry(emptyList(), listOf(peak)), changed)
    }

    @Test
    fun `AC 147 to 149 an unchanged session carries its deviation to the revised workout holding it, whatever its id or place`() {
        val deviations = listOf(deviation(2, dec(10)), deviation(2, dec(10), "Back-to-back hard days"))
        // A revised folder from Wed 9 Dec holding the Thursday run second, after a new workout.
        val revisedFolder =
            listOf(FolderWorkout(0, dec(9).toKotlinLocalDate(), "Easy 3 mi", "- 3mi easy"), revised(2, dec(9)), revised(3, dec(9)))

        val carry = PlanDeviations.carry(deviations, plan, revisedFolder)

        assertEquals(deviations.map { IndexedValue(1, it) }, carry.carried)
        assertEquals(emptyList(), carry.dropped)
    }

    @Test
    fun `AC 150 to 152 a renamed, rewritten, moved or left-out session drops its deviation`() {
        val deviations = listOf(deviation(1, dec(8)), deviation(2, dec(10)), deviation(3, dec(13)))
        val rewritten = revised(3, start).copy(description = "- 6mi easy")

        val carry = PlanDeviations.carry(deviations, plan, listOf(revised(2, start, "Easy 5 mi (revised)"), rewritten))

        assertEquals(emptyList(), carry.carried)
        assertEquals(deviations, carry.dropped)
        assertEquals("Dropped accepted deviation: Limited day — Kept short", PlanDeviations.droppedNote(deviations.first()))
    }

    @Test
    fun `AC 126 a deviation whose workout left its stored date has lapsed, so it is neither carried nor dropped`() {
        val lapsed = deviation(2, dec(11))

        assertEquals(emptyList(), PlanDeviations.live(listOf(lapsed, deviation(9, dec(10))), plan))
        assertEquals(DeviationCarry(emptyList(), emptyList()), PlanDeviations.carry(listOf(lapsed), plan, listOf(revised(2, start))))
    }

    @Test
    fun `move C COR-2 a deviation with targets applies while each workout it involves is on its date, and a revision carries them all`() {
        // Accepted for the Monday run's move, its rule targeting Sunday's long run.
        val targeted = AcceptedDeviation(1, dec(8), "Long run within its share of each week", dec(7), "Short week", mapOf(3L to dec(13)))

        assertEquals(listOf(targeted), PlanDeviations.live(listOf(targeted), plan))
        assertEquals(emptyList(), PlanDeviations.live(listOf(targeted.copy(targets = mapOf(3L to dec(12).toKotlinLocalDate()))), plan))
        assertEquals(listOf(targeted), PlanDeviations.involving(listOf(targeted), 3))
        assertEquals(emptyList(), PlanDeviations.involving(listOf(targeted), 2))

        // A revised folder from Wed 9 Dec holding the Monday run and the long run unchanged, after a new workout.
        val revisedFolder =
            listOf(FolderWorkout(0, dec(9).toKotlinLocalDate(), "Easy 3 mi", "- 3mi easy"), revised(1, start), revised(3, start))
        val carry = PlanDeviations.carry(listOf(targeted), plan, revisedFolder)
        assertEquals(listOf(IndexedValue(1, targeted)), carry.carried)
        assertEquals(mapOf(1L to 1, 3L to 2), carry.heldAt)
        // A revision that rewrites the long run drops it.
        val rewritten = revised(3, start).copy(description = "- 6mi easy")
        assertEquals(listOf(targeted), PlanDeviations.carry(listOf(targeted), plan, listOf(revised(1, start), rewritten)).dropped)
    }

    @Test
    fun `AC 66 a stored reason is trimmed and holds at most 200 characters`() {
        assertEquals("Work trip", PlanDeviations.storedReason("  Work trip \n"))
        assertEquals(PlanDeviations.MAX_REASON_LENGTH, PlanDeviations.storedReason("x".repeat(250)).length)
    }
}
