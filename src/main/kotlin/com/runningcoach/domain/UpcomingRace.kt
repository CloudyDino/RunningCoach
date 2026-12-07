package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import java.time.LocalDate

/**
 * The athlete's upcoming goal race on the intervals.icu calendar (SPEC D11, AC 150, 151). Using only running or
 * untyped RACE_A events, then RACE_B, and never RACE_C, is an app default (no book source).
 */
object UpcomingRace {
    /**
     * The earliest RACE_A event that is a run (its `type` null or a running type) and whose date makes a plan of
     * [PlanRequestValidator.PLAN_WEEKS] from the default start after [today] ([PlanRequestValidator.defaultStartDate]);
     * else the earliest such RACE_B; else null. Such a date is always after [today].
     */
    fun find(
        events: List<CalendarEvent>,
        today: LocalDate,
    ): CalendarEvent? {
        val defaultStart = PlanRequestValidator.defaultStartDate(today)
        val races =
            events
                .filter { it.type == null || it.type in RUN_TYPES }
                .filter { PlanRequestValidator.planWeeks(defaultStart, it.date.toJavaLocalDate()) in PlanRequestValidator.PLAN_WEEKS }
                .sortedBy { it.date }
        return races.firstOrNull { it.category == CalendarEvent.RACE_A } ?: races.firstOrNull { it.category == CalendarEvent.RACE_B }
    }

    /**
     * [event]'s race distance: its `distance` when positive, else its `distance_target` when positive, snapped to the
     * standard distance within 5% of it ([AnchorSelector.standardDistance]); null when neither is usable.
     */
    fun distanceM(event: CalendarEvent): Double? {
        val distance = event.distanceM?.takeIf { it > 0.0 } ?: event.distanceTargetM?.takeIf { it > 0.0 } ?: return null
        return AnchorSelector.standardDistance(distance)
    }
}
