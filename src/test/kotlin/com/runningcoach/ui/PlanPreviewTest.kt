package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.format
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanPreviewTest {
    private fun plan(
        method: TrainingMethod,
        start: DayOfWeek,
    ): GeneratedPlan {
        val request = PlanFixtures.requestAtMiles(method, 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, start)
        return PlanFixtures.generate(request)
    }

    @Test
    fun `a lead-in with no runs reads as rest until the first full week's Monday (RR-1)`() {
        // Singles 5 mi over 5 runs: a run's share of week 1 is 10 min, under 20 min, so the Saturday lead-in keeps none.
        val plan = plan(SinglesMethod(), DayOfWeek.SATURDAY)
        val monday =
            plan.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(1)

        assertEquals(emptyList(), plan.workouts.filter { it.weekIndex == 0 })
        assertEquals(DayOfWeek.MONDAY, monday.dayOfWeek)
        assertEquals("Lead-in: rest, plan starts Monday ${monday.toKotlinLocalDate().format(Dates.dayMonth)}", emptyLeadInLabel(plan))
    }

    @Test
    fun `a lead-in with a run, or a plan with no lead-in, has no rest label`() {
        assertNull(emptyLeadInLabel(plan(DanielsMethod(), DayOfWeek.SATURDAY)))
        assertNull(emptyLeadInLabel(plan(SinglesMethod(), DayOfWeek.MONDAY)))
    }

    @Test
    fun `empty days in away and limited stretches explain why they are not runs`() {
        val generated = plan(DanielsMethod(), DayOfWeek.MONDAY)
        val awayDate =
            generated.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(AWAY_WEEK_INDEX.toLong())
                .with(DayOfWeek.THURSDAY)
        val limitedDate = awayDate.plusWeeks(LIMITED_WEEK_OFFSET.toLong())
        val away =
            generated.copy(
                intent = generated.intent.copy(awayStretches = listOf(DateStretch(awayDate, awayDate))),
            )
        val limited =
            generated.copy(
                intent =
                    generated.intent
                        .copy(
                            limitedStretches = listOf(DateStretch(limitedDate, limitedDate)),
                            runCaps = mapOf(limitedDate.toKotlinLocalDate() to 2.5),
                        ),
            )
        val uncappedLimited =
            limited.copy(
                intent = limited.intent.copy(runCaps = emptyMap()),
            )

        assertEquals("Away", timeOffDayLabel(away, awayDate.toKotlinLocalDate()) { "$it mi" })
        assertEquals("Limited · ≤ 2.5 mi", timeOffDayLabel(limited, limitedDate.toKotlinLocalDate()) { "$it mi" })
        assertEquals("Limited", timeOffDayLabel(uncappedLimited, limitedDate.toKotlinLocalDate()) { "$it mi" })
        assertNull(timeOffDayLabel(generated, awayDate.toKotlinLocalDate()) { "$it mi" })
    }

    private companion object {
        const val AWAY_WEEK_INDEX = 2
        const val LIMITED_WEEK_OFFSET = 1
    }
}
