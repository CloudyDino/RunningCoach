package com.runningcoach.ui

import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.Zone
import kotlinx.datetime.LocalDate
import kotlin.time.Instant

/** Weeks of planned volume the dashboard chart shows after the current week. */
const val PLANNED_WEEKS_AHEAD = 4

/** Days the dashboard lists from today, today included. */
const val UPCOMING_DAYS = 7

/**
 * The selected athlete's calendar around today and the plan applied to them: [planId] is null when no plan is applied;
 * [thisWeek] holds this week's chips, [upcoming] the planned workouts from today over [UPCOMING_DAYS] days,
 * [plannedWeeks] the planned distance of each week after this one, [paces] the plan's pace bands by zone (sec/mi),
 * [activeSpan] the INJURED or SICK span covering today, INJURED first, and [planWeek] today's "week n of N" of the plan.
 * Only planned workouts count as planned runs; notes and other calendar events never do. [season] is the plan's season
 * strip, null without a start date or workouts, and [weekSplits] the easy and harder running, by week's Monday, of the
 * runs paired with the plan's workouts. [pacesEstimated] marks a plan whose record says its paces were estimated from the
 * easy runs (QA-1). [pacesStartDate] and [pacesBeforeStart] let the paces card distinguish a plan whose requested start
 * is still in the future.
 */
data class PlanContext(
    val planId: Long?,
    val planName: String?,
    val thisWeek: List<DayEntry>,
    val upcoming: List<DayEntry>,
    val plannedWeeks: List<Pair<LocalDate, Double>>,
    val paces: Map<Zone, PaceBand>,
    val activeSpan: CalendarSpan? = null,
    val planWeek: String? = null,
    val season: Season? = null,
    val weekSplits: Map<LocalDate, WeekSplit> = emptyMap(),
    val pacesEstimated: Boolean = false,
    val pacesProjected: Boolean = false,
    val pacesStartDate: LocalDate? = null,
    val pacesBeforeStart: Boolean = false,
) {
    val plannedDistanceThisWeekM: Double get() = thisWeek.sumOf { it.plannedDistanceM ?: 0.0 }
}

/**
 * The selected athlete's last `DASHBOARD_WEEKS` weeks; [recent] is their runs, newest first. [plan] is null until it is
 * read, and stays null with [planUnavailable] set when it could not be read; [noPlanApplied] says the athlete has no
 * applied plan, which the training-plan read knows even when the calendar around today could not be read (QA-17).
 * [ceilingM] is the effective ceiling the weekly chart marks, null for none; [loadedAt] is when the last load finished
 * reading everything, kept as it was by a load that could not (QA-17: never "Updated just now" over a failed read).
 * [wellness] runs through today; [fitness] is null until wellness is read.
 */
data class DashboardState(
    val loading: Boolean = false,
    val error: String? = null,
    val today: LocalDate? = null,
    val recent: List<RunActivity> = emptyList(),
    val weeks: List<WeekVolume> = emptyList(),
    val wellness: List<WellnessSeries> = emptyList(),
    val fitness: FitnessView? = null,
    val plan: PlanContext? = null,
    val planUnavailable: Boolean = false,
    val noPlanApplied: Boolean = false,
    val ceilingM: Double? = null,
    val loadedAt: Instant? = null,
    /** This device keeps no record of the applied plan, so its own settings may differ from what is shown. */
    val localRecordMissing: Boolean = false,
)
