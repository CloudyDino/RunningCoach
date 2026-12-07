package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.syntheticSuggestion
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Moving and deleting a calendar workout that is not part of a plan (DOMAIN "Moving and deleting calendar workouts"):
 * its hard blocks, a swap with another loose workout, the weeks' planned distance and the findings it brings. Synthetic
 * athlete only.
 */
class CalendarWorkoutEditsTest {
    private val today = PlanFixtures.TODAY
    private val friday = today.plusDays(2)
    private val loose = run(1, friday, "Easy Run")

    private fun run(
        id: Long,
        date: java.time.LocalDate,
        name: String,
        distanceM: Double? = 8000.0,
        folder: Long? = null,
        workout: Long? = null,
    ) = CalendarEvent(id, CalendarEvent.WORKOUT, date, name, folder, workout, type = "Run", distanceM = distanceM)

    private fun check(
        destination: java.time.LocalDate?,
        vararg others: CalendarEvent,
        event: CalendarEvent = loose,
        today: java.time.LocalDate? = this.today,
        ranToday: Boolean = false,
        planned: Set<Long> = emptySet(),
    ) = LooseEdits.check(LooseEditInput(event, destination, listOf(event) + others, planned, today, ranToday))

    @Test
    fun `a move into a free future day has no block and moves the one event`() {
        val result = check(friday.plusDays(1))

        assertEquals(emptyList(), result.hardBlocks)
        assertNull(result.partner)
        assertEquals(listOf(MoveChange(1, 1, "Easy Run", friday, friday.plusDays(1))), result.changes)
    }

    @Test
    fun `every hard block of a move`() {
        val past = today.minusDays(1)
        assertEquals(listOf(MoveCheck.PAST), check(past).hardBlocks)
        assertEquals(listOf(MoveCheck.PAST), check(friday, event = run(1, past, "Easy Run")).hardBlocks)
        assertEquals(listOf(MoveCheck.RAN_TODAY), check(today, ranToday = true).hardBlocks)
        assertEquals(listOf(MoveCheck.RAN_TODAY), check(friday, event = run(1, today, "Easy Run"), ranToday = true).hardBlocks)
        assertEquals(listOf(MoveCheck.NO_TIME_ZONE), check(friday.plusDays(1), today = null).hardBlocks)
        assertEquals(listOf(LooseEdits.NO_TIME_ZONE_DELETE), check(null, today = null).hardBlocks)
        assertEquals(listOf(LooseEdits.SAME_DAY), check(friday).hardBlocks)
        val raceDay = friday.plusDays(2)
        val race = CalendarEvent(5, CalendarEvent.RACE_B, raceDay, "Spring 10K", null, null, type = "Run")
        assertEquals(listOf("Race day (Spring 10K)"), check(raceDay, race).hardBlocks)
        // A run named a race is that race: its day is blocked, and it is fixed itself.
        val raceRun = run(6, raceDay, "Parkrun race")
        assertEquals(listOf("Race day (Parkrun race)"), check(raceDay, raceRun).hardBlocks)
        assertEquals(listOf(MoveCheck.RACE_FIXED), check(raceDay.plusDays(1), event = run(1, friday, "Race: 5K")).hardBlocks)
        // A loose workout on a race event's day is that race (RR-2).
        val onRaceDay = CalendarEvent(7, CalendarEvent.RACE_C, friday, "Club 5K", null, null)
        assertEquals(listOf(MoveCheck.RACE_FIXED), check(friday.plusDays(1), onRaceDay).hardBlocks)
        // No longer loose: linked to a plan, or mapped by its record to a moved plan workout.
        assertEquals(listOf(LooseEdits.NOT_LOOSE), check(friday.plusDays(1), planned = setOf(1)).hardBlocks)
    }

    @Test
    fun `a day holding a workout blocks the move unless it is one loose workout, which it swaps with`() {
        val day = friday.plusDays(1)
        val other = run(2, day, "Tempo Run")
        val swap = check(day, other)
        assertEquals(emptyList(), swap.hardBlocks)
        assertSame(other, swap.partner)
        assertEquals(
            listOf(MoveChange(1, 1, "Easy Run", friday, day), MoveChange(2, 2, "Tempo Run", day, friday)),
            swap.changes,
        )

        val plan = run(3, day, "Long Run", folder = 40, workout = 400)
        assertEquals(listOf(LooseEdits.PLAN_SWAP), check(day, plan).hardBlocks)
        assertEquals(listOf(LooseEdits.PLAN_SWAP), check(day, other, planned = setOf(2)).hardBlocks)
        val ride = other.copy(type = "Ride")
        assertEquals(listOf(LooseEdits.OCCUPIED), check(day, ride).hardBlocks)
        assertEquals(listOf(LooseEdits.OCCUPIED), check(day, other, run(4, day, "Strides")).hardBlocks)
    }

    @Test
    fun `a deletion is blocked only for the past, today once run, a race, no time zone or a plan workout`() {
        assertEquals(emptyList(), check(null).hardBlocks)
        assertEquals(emptyList(), check(null).changes)
        assertEquals(listOf(MoveCheck.PAST), check(null, event = run(1, today.minusDays(1), "Easy Run")).hardBlocks)
        assertEquals(listOf(MoveCheck.RAN_TODAY), check(null, event = run(1, today, "Easy Run"), ranToday = true).hardBlocks)
        assertEquals(emptyList(), check(null, event = run(1, today, "Easy Run")).hardBlocks)
        assertEquals(listOf(MoveCheck.RACE_FIXED), check(null, event = run(1, friday, "Race")).hardBlocks)
    }

    @Test
    fun `the weeks' planned distance follows the moved runs, and a deletion's week drops its run`() {
        val nextWeek = friday.plusDays(7)
        val other = run(2, friday.minusDays(1), "Easy Run", 6000.0)
        val changes = check(nextWeek, other).changes

        assertEquals(
            listOf(
                MoveWeekVolume(mondayOnOrBefore(friday), 14000.0, 6000.0),
                MoveWeekVolume(mondayOnOrBefore(nextWeek), 0.0, 8000.0),
            ),
            LooseEdits.weekVolumes(listOf(loose, other), changes),
        )
        assertEquals(
            listOf(MoveWeekVolume(mondayOnOrBefore(friday), 14000.0, 6000.0)),
            LooseEdits.weekVolumes(listOf(loose, other), emptyList(), loose),
        )
        // Within one week a move changes nothing, and a week with no planned distance is left out.
        assertEquals(emptyList(), LooseEdits.weekVolumes(listOf(run(1, friday, "Easy", null)), check(friday.plusDays(1)).changes))
    }

    @Test
    fun `only findings the edit brings are listed, one per week or per workout and day, paces left out`() {
        val monday = mondayOnOrBefore(friday)
        val week = syntheticSuggestion(ruleId = RuleIds.rule(1), reason = "Week over.", targetWorkoutId = 9, targetDate = friday)
        val before =
            listOf(
                week,
                syntheticSuggestion(ruleId = RuleIds.PACE, targetWorkoutId = 1, targetDate = friday),
                syntheticSuggestion(ruleId = RuleIds.AWAY, targetWorkoutId = 1, targetDate = friday),
            )
        val after =
            listOf(
                // The same week over, by another run: not new.
                week.copy(targetWorkoutId = 8),
                // The next week over now, two trims of it one row.
                week.copy(targetDate = friday.plusDays(7), targetWorkoutId = 1, problem = "Weekly volume above the safe build rate"),
                week.copy(targetDate = friday.plusDays(8), targetWorkoutId = 2),
                syntheticSuggestion(ruleId = RuleIds.PACE, targetWorkoutId = 1, targetDate = friday.plusDays(7)),
                syntheticSuggestion(ruleId = RuleIds.AWAY, reason = "Away.", targetWorkoutId = 1, targetDate = friday.plusDays(7)),
                syntheticSuggestion(
                    ruleId = RuleIds.HARD_DAYS,
                    reason = "Back to back.",
                    targetWorkoutId = 1,
                    targetDate = friday.plusDays(7),
                ),
                syntheticSuggestion(ruleId = RuleIds.rule(2), reason = "Share.", targetWorkoutId = 5, targetDate = friday),
                syntheticSuggestion(ruleId = RuleIds.rule(0), targetWorkoutId = 1, targetDate = friday.plusDays(7)),
            )

        val found = LooseEdits.newFindings(before, after)

        assertEquals(
            listOf(
                "Weekly volume above the safe build rate" to setOf(1L, 2L),
                MoveCheck.UNAVAILABLE_DAY to setOf(1L),
                "Back-to-back hard days" to setOf(1L),
                "Long run over its share of the week" to setOf(5L),
            ),
            found.map { it.problem to it.workoutIds },
        )
        assertEquals(monday.plusWeeks(1), found.first().weekMonday)
        assertTrue(found.none { it.reason.isBlank() })
    }

    @Test
    fun `a run over the per-run step is judged by its workout, whatever its date`() {
        val step = syntheticSuggestion(ruleId = RuleIds.rule(1), targetWorkoutId = 1, targetDate = friday)
        val flagged = step.copy(problem = "Run above the safe build rate")

        assertEquals(emptyList(), LooseEdits.newFindings(listOf(flagged), listOf(flagged.copy(targetDate = friday.plusDays(1)))))
        assertEquals(
            listOf("Run above the safe build rate"),
            LooseEdits.newFindings(emptyList(), listOf(flagged)).map { it.problem },
        )
    }
}
