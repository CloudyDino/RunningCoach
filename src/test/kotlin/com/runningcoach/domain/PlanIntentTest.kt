package com.runningcoach.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

class PlanIntentTest {
    // A folder Monday, and a Tuesday start with its six-day lead-in.
    private val monday = LocalDate.of(2027, 3, 8)
    private val tuesday = monday.plusDays(1)

    private fun away(
        first: LocalDate,
        last: LocalDate,
    ) = DateStretch(first, last)

    @Test
    fun `a stretch wholly in the lead-in has a return window only when it is the six-day lead-in (AC 213)`() {
        val sixDays = away(tuesday, tuesday.plusDays(5))
        val fiveDays = away(tuesday.plusDays(1), tuesday.plusDays(5))

        assertEquals(listOf(ReturnWindow(sixDays)), PlanIntent(awayStretches = listOf(sixDays)).returnWindows(tuesday))
        assertEquals(emptyList(), PlanIntent(awayStretches = listOf(fiveDays)).returnWindows(tuesday))
        // From a Monday start there is no lead-in, and without a start date none is known.
        assertEquals(
            listOf(ReturnWindow(fiveDays)),
            PlanIntent(awayStretches = listOf(fiveDays)).returnWindows(monday),
        )
        assertEquals(listOf(ReturnWindow(fiveDays)), PlanIntent(awayStretches = listOf(fiveDays)).returnWindows(null))
    }

    @Test
    fun `a stretch running into full week 1 keeps its whole length, and short stretches add none (AC 31, 213)`() {
        val intoWeek1 = away(monday.plusDays(5), monday.plusDays(8))
        val twoDays = away(monday.plusDays(20), monday.plusDays(21))

        val windows = PlanIntent(awayStretches = listOf(intoWeek1, twoDays)).returnWindows(tuesday)

        assertEquals(listOf(ReturnWindow(intoWeek1)), windows)
        assertEquals(4, windows.single().stretch.days)
    }

    @Test
    fun `down weeks and the weeks after them, and weeks holding away or return days are exempt (AC 180-182)`() {
        val intent =
            PlanIntent(
                downWeekIndexes = setOf(7),
                awayStretches =
                    listOf(
                        // 24-30 Mar in weeks 2 and 3; its return window, 31 Mar to 6 Apr, in weeks 3 and 4.
                        away(LocalDate.of(2027, 3, 24), LocalDate.of(2027, 3, 30)),
                        // 19 Apr in week 6, with no return window.
                        away(LocalDate.of(2027, 4, 19), LocalDate.of(2027, 4, 19)),
                        // Before the folder: only its return window's days from the folder Monday count, in weeks 0 and 1.
                        away(LocalDate.of(2027, 2, 20), LocalDate.of(2027, 3, 3)),
                    ),
            )

        assertEquals(setOf(0, 1, 2, 3, 4, 6), intent.heldWeekIndexes(monday, monday))
        assertEquals(setOf(0, 1, 2, 3, 4, 6, 7, 8), intent.exemptWeekIndexes(monday, monday))
        assertEquals(emptySet(), PlanIntent.NONE.exemptWeekIndexes(monday, tuesday))
    }
}
