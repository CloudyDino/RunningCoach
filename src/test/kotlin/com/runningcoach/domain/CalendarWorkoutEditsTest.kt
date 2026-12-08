package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.syntheticSuggestion
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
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
    private val today = PlanFixtures.TODAY.toKotlinLocalDate()
    private val friday = today.plusDays(2)
    private val loose = run(1, friday, "Easy Run")

    private fun run(
        id: Long,
        date: LocalDate,
        name: String,
        distanceM: Double? = 8000.0,
        folder: Long? = null,
        workout: Long? = null,
    ) = CalendarEvent(id, CalendarEvent.WORKOUT, date, name, folder, workout, type = "Run", distanceM = distanceM)

    private fun check(
        destination: LocalDate?,
        vararg others: CalendarEvent,
        event: CalendarEvent = loose,
        today: LocalDate? = this.today,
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
        assertEquals(listOf(LooseEdits.SAME_DAY), check(friday).hardBlocks)
        val raceDay = friday.plusDays(2)
        val race = CalendarEvent(5, CalendarEvent.RACE_B, raceDay, "Spring 10K", null, null, type = "Run")
        assertEquals(listOf("Race day (Spring 10K)"), check(raceDay, race).hardBlocks)
        // A multi-day race that began before the destination still covers it (LEC-2).
        val weekend =
            CalendarEvent(8, CalendarEvent.RACE_A, raceDay.minusDays(1), "Trail weekend", null, null, lastDate = raceDay.plusDays(1))
        assertEquals(listOf("Race day (Trail weekend)"), check(raceDay.plusDays(1), weekend).hardBlocks)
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
    fun `a swap's partner is held to the blocks of the day it lands on, the workout's own day (LEC-1)`() {
        val day = friday.plusDays(1)
        val partner = run(2, day, "Tempo Run")
        // A race workout, a plan workout or another workout beside the moved one on its own day, each refusal naming that day
        // (RR-1): the chosen day holds only the partner.
        assertEquals(
            listOf("Swapping would put Tempo Run on a race day (Parkrun race, Fri 5 Mar); move this workout to a free day instead."),
            check(day, partner, run(3, friday, "Parkrun race")).hardBlocks,
        )
        val onPlan = "Swapping would put Tempo Run on Fri 5 Mar, which holds a plan workout; move this workout to a free day instead."
        assertEquals(listOf(onPlan), check(day, partner, run(3, friday, "Long Run", folder = 40, workout = 400)).hardBlocks)
        assertEquals(listOf(onPlan), check(day, partner, run(3, friday, "Long Run"), planned = setOf(3)).hardBlocks)
        assertEquals(
            listOf("Swapping would put Tempo Run on Fri 5 Mar, which holds another workout; move this workout to a free day instead."),
            check(day, partner, run(3, friday, "Strides")).hardBlocks,
        )
        // A race event of any type covering the workout's day, one that began earlier included.
        val ride = CalendarEvent(4, CalendarEvent.RACE_B, friday.minusDays(1), "Gran fondo", null, null, type = "Ride", lastDate = friday)
        assertEquals(listOf(LooseEdits.swapOntoRace(partner, friday, "Gran fondo")), check(day, partner, ride).hardBlocks)
        // A plain move leaves the workout's day as it is.
        assertEquals(emptyList(), check(day.plusDays(1), run(3, friday, "Parkrun race")).hardBlocks)
    }

    @Test
    fun `a deletion is blocked only for the past, today once run, a race, no time zone or a plan workout`() {
        assertEquals(emptyList(), check(null).hardBlocks)
        assertEquals(emptyList(), check(null).changes)
        assertEquals(listOf(MoveCheck.PAST), check(null, event = run(1, today.minusDays(1), "Easy Run")).hardBlocks)
        assertEquals(listOf(MoveCheck.RAN_TODAY), check(null, event = run(1, today, "Easy Run"), ranToday = true).hardBlocks)
        assertEquals(emptyList(), check(null, event = run(1, today, "Easy Run")).hardBlocks)
        assertEquals(listOf(MoveCheck.RACE_FIXED), check(null, event = run(1, friday, "Race")).hardBlocks)
        assertEquals(listOf(LooseEdits.NO_TIME_ZONE_DELETE), check(null, today = null).hardBlocks)
        assertEquals(listOf(LooseEdits.NOT_LOOSE), check(null, planned = setOf(1)).hardBlocks)
        assertEquals(listOf(LooseEdits.NOT_LOOSE), check(null, event = run(1, friday, "Long Run", folder = 40, workout = 400)).hardBlocks)
    }

    @Test
    fun `only findings the edit brings are listed, one per week or per workout and day, paces left out`() {
        val monday = mondayOnOrBefore(friday)
        val week =
            syntheticSuggestion(ruleId = RuleIds.rule(1), reason = "Week over.", targetWorkoutId = 9, targetDate = friday.toJavaLocalDate())
        val before =
            listOf(
                week,
                syntheticSuggestion(ruleId = RuleIds.PACE, targetWorkoutId = 1, targetDate = friday.toJavaLocalDate()),
                syntheticSuggestion(ruleId = RuleIds.AWAY, targetWorkoutId = 1, targetDate = friday.toJavaLocalDate()),
            )
        val after =
            listOf(
                // The same week over, by another run: not new.
                week.copy(targetWorkoutId = 8),
                // The next week over now, two trims of it one row.
                week.copy(targetDate = friday.plusDays(7), targetWorkoutId = 1, problem = "Weekly volume above the safe build rate"),
                week.copy(targetDate = friday.plusDays(8), targetWorkoutId = 2),
                syntheticSuggestion(ruleId = RuleIds.PACE, targetWorkoutId = 1, targetDate = friday.plusDays(7).toJavaLocalDate()),
                syntheticSuggestion(
                    ruleId = RuleIds.AWAY,
                    reason = "Away.",
                    targetWorkoutId = 1,
                    targetDate = friday.plusDays(7).toJavaLocalDate(),
                ),
                syntheticSuggestion(
                    ruleId = RuleIds.HARD_DAYS,
                    reason = "Back to back.",
                    targetWorkoutId = 1,
                    targetDate = friday.plusDays(7).toJavaLocalDate(),
                ),
                syntheticSuggestion(
                    ruleId = RuleIds.rule(2),
                    reason = "Share.",
                    targetWorkoutId = 5,
                    targetDate = friday.toJavaLocalDate(),
                ),
                syntheticSuggestion(ruleId = RuleIds.rule(0), targetWorkoutId = 1, targetDate = friday.plusDays(7).toJavaLocalDate()),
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
    fun `an advisory with no target is read by the workout and day it is about`() {
        val away = { id: Long, date: LocalDate ->
            syntheticSuggestion(
                ruleId = RuleIds.AWAY,
                targetWorkoutId = null,
                targetDate = null,
            ).copy(subjectWorkoutId = id, subjectDate = date)
        }

        val found = LooseEdits.newFindings(listOf(away(2, friday)), listOf(away(2, friday), away(1, friday.plusDays(1))))

        assertEquals(listOf(setOf(1L)), found.map { it.workoutIds })
    }

    @Test
    fun `a run over the per-run step is judged by its workout, whatever its date`() {
        val step = syntheticSuggestion(ruleId = RuleIds.rule(1), targetWorkoutId = 1, targetDate = friday.toJavaLocalDate())
        val flagged = step.copy(problem = "Run above the safe build rate")

        assertEquals(emptyList(), LooseEdits.newFindings(listOf(flagged), listOf(flagged.copy(targetDate = friday.plusDays(1)))))
        assertEquals(
            listOf("Run above the safe build rate"),
            LooseEdits.newFindings(emptyList(), listOf(flagged)).map { it.problem },
        )
    }
}

private fun LocalDate.plusDays(days: Long): LocalDate = toJavaLocalDate().plusDays(days).toKotlinLocalDate()

private fun LocalDate.minusDays(days: Long): LocalDate = toJavaLocalDate().minusDays(days).toKotlinLocalDate()

private fun LocalDate.plusWeeks(weeks: Long): LocalDate = toJavaLocalDate().plusWeeks(weeks).toKotlinLocalDate()
