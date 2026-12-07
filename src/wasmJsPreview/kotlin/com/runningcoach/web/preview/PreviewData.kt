package com.runningcoach.web.preview

import com.runningcoach.domain.ActivityInterval
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wellnessSeries
import com.runningcoach.ui.CalendarWeek
import com.runningcoach.ui.DashboardState
import com.runningcoach.ui.MonthGrid
import com.runningcoach.ui.PLANNED_WEEKS_AHEAD
import com.runningcoach.ui.PlanContext
import com.runningcoach.ui.SeasonRace
import com.runningcoach.ui.UPCOMING_DAYS
import com.runningcoach.ui.checkRows
import com.runningcoach.ui.fitnessView
import com.runningcoach.ui.planWeek
import com.runningcoach.ui.season
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.yearMonth
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Synthetic data for the screen previews: a made-up runner five weeks into a Daniels half-marathon plan, with runs,
 * wellness and a holiday on their calendar. Nothing here is read from intervals.icu or any real athlete.
 */
internal object PreviewData {
    /** A Wednesday, five weeks into the plan. */
    val TODAY = LocalDate(2026, 12, 9)

    const val ATHLETE = "Alex Runner"
    private const val PLAN_NAME = "Spring half"
    private const val DASHBOARD_WEEKS = 12
    private const val PLAN_WEEKS = 16
    private const val RUNS_PER_WEEK = 5
    private const val CURRENT_MILES = 30
    private const val CEILING_MILES = 50
    private const val FIVE_K_SEC = 1380.0
    private const val EVENT_ID_OFFSET = 1000L
    private const val HISTORY_DAYS = 120

    /** The plan as the builder would generate it on the day it was created, a few weeks before [TODAY]. */
    val plan: GeneratedPlan by lazy {
        val created = TODAY.minus(5 * 7 + 2, DateTimeUnit.DAY)
        val start = PlanRequestValidator.defaultStartDate(created)
        val request =
            PlanRequest(
                name = PLAN_NAME,
                method = DanielsMethod(),
                anchor = AnchorCandidate(AnchorSource.MANUAL, created.minus(9, DateTimeUnit.DAY), FIVE_K_M, FIVE_K_SEC, null),
                goal =
                    PlanGoalInput.of(
                        PlanType.RACE,
                        start.plus(PLAN_WEEKS - 1, DateTimeUnit.WEEK).plus(DayOfWeek.SUNDAY.ordinal, DateTimeUnit.DAY),
                        HALF_MARATHON_M,
                        PlanRequestValidator.DEFAULT_BASE_WEEKS,
                        null,
                        null,
                    ),
                startDate = null,
                runsPerWeek = RUNS_PER_WEEK,
                unavailableDays = setOf(DayOfWeek.FRIDAY),
                longRunDay = DayOfWeek.SUNDAY,
                volumeCeiling = CEILING_MILES * METERS_PER_MILE,
                today = created,
                basis = ProgressionBasis(currentVolume = CURRENT_MILES * METERS_PER_MILE),
            )
        val validation = PlanRequestValidator.validate(request)
        PlanGenerator.generate((validation as PlanValidation.Ok).spec)
    }

    /** The plan's workouts as its intervals.icu folder holds them. */
    val workouts: List<PlanWorkout> by lazy { plan.written() }

    /** Each workout's calendar event, and a three-day holiday the week after next. */
    val events: List<CalendarEvent> by lazy {
        val holiday = TODAY.plus(10, DateTimeUnit.DAY)
        plan.workouts.zip(workouts).map { (planned, written) ->
            CalendarEvent(
                id = written.id + EVENT_ID_OFFSET,
                category = CalendarEvent.WORKOUT,
                date = planned.date,
                name = written.name,
                planFolderId = written.folderId,
                planWorkoutId = written.id,
            )
        } +
            CalendarEvent(
                id = 1,
                category = "HOLIDAY",
                date = holiday,
                name = "Lisbon",
                planFolderId = null,
                planWorkoutId = null,
                lastDate = holiday.plus(2, DateTimeUnit.DAY),
            )
    }

    /**
     * A run for each planned workout before [TODAY] but one, each paired with its event, and easy runs on four days a
     * week before the plan began.
     */
    val runs: List<RunActivity> by lazy {
        val start = plan.spec.startDate
        val planned =
            plan.workouts.zip(workouts).filter { (p, _) -> p.date < TODAY }.mapIndexedNotNull { i, (p, w) ->
                if (i == MISSED_INDEX) return@mapIndexedNotNull null
                val metres = if (p.kind == WorkoutKind.LONG) p.volume * 0.97 else p.volume * 1.02
                run("p${w.id}", p.date, metres, if (p.kind == WorkoutKind.EASY) EASY_PACE else WORK_PACE, w.id + EVENT_ID_OFFSET, w.name)
            }
        val before =
            (1..HISTORY_DAYS).map { start.minus(it, DateTimeUnit.DAY) }.filter { it.dayOfWeek.ordinal % 2 == 0 }.map { day ->
                run("h$day", day, (if (day.dayOfWeek == DayOfWeek.SUNDAY) 10 else 5) * METERS_PER_MILE, EASY_PACE, null, "Easy run")
            }
        (planned + before).sortedByDescending { it.startDateLocal }
    }

    private const val MISSED_INDEX = 7
    private const val EASY_PACE = 560.0
    private const val WORK_PACE = 470.0

    private fun run(
        id: String,
        day: LocalDate,
        metres: Double,
        secPerMile: Double,
        event: Long?,
        name: String,
    ): RunActivity {
        val seconds = (metres / METERS_PER_MILE * secPerMile).roundToInt()
        return RunActivity(
            id = id,
            startDateLocal = day.atTime(7, 0),
            type = "Run",
            distanceM = metres,
            movingTimeSec = seconds,
            elapsedTimeSec = seconds + 45,
            race = false,
            pairedEventId = event,
            intervals = listOf(ActivityInterval("WORK", seconds, metres)),
            name = name,
            averageHeartrate = 142.0 + (metres / METERS_PER_MILE) % 9,
        )
    }

    /** Daily wellness through two weeks after [TODAY], fitness and fatigue among it, as intervals.icu projects them. */
    val wellness: List<WellnessRecord> by lazy {
        (-90..14).map { offset ->
            val day = TODAY.plus(offset, DateTimeUnit.DAY)
            val wave = sin(offset * 2 * PI / 7)
            val values =
                buildMap {
                    put("ctl", 38.0 + offset * 0.12)
                    put("atl", 42.0 + offset * 0.1 + wave * 6)
                    if (offset <= 0) {
                        put("hrv", 62.0 + wave * 5)
                        put("restingHR", 48.0 - wave * 2)
                        put("sleepSecs", 7.4 * 3600 + wave * 1800)
                    }
                }
            WellnessRecord(day, values)
        }
    }

    /** The dashboard as its holder builds it from the data above. */
    fun dashboard(): DashboardState {
        val monday = mondayOnOrBefore(TODAY)
        val entries = MonthGrid.entries(events, runs.filter { it.startDateLocal.date >= monday }, workouts.associateBy { it.id }, TODAY)
        val inWeek = { date: LocalDate, start: LocalDate -> date >= start && date < start.plus(1, DateTimeUnit.WEEK) }
        val start = plan.spec.startDate
        val race = plan.workouts.filter { it.kind == WorkoutKind.RACE }.minOfOrNull { it.date }
        val context =
            PlanContext(
                planId = 1,
                planName = PLAN_NAME,
                thisWeek = entries.filter { inWeek(it.date, monday) },
                upcoming = entries.filter { it.date >= TODAY && it.date < TODAY.plus(UPCOMING_DAYS, DateTimeUnit.DAY) && it.state.planned },
                plannedWeeks =
                    (1..PLANNED_WEEKS_AHEAD).map { n ->
                        val week = monday.plus(n, DateTimeUnit.WEEK)
                        week to entries.filter { inWeek(it.date, week) }.sumOf { it.plannedDistanceM ?: 0.0 }
                    },
                paces = WorkoutClassifier.labelledPaces(workouts),
                planWeek = planWeek(start, workouts.maxOf { it.day }, TODAY),
                season =
                    season(
                        PLAN_NAME,
                        start,
                        (0 until plan.spec.weeks).map(plan::weekVolume),
                        TODAY,
                        race?.let { SeasonRace(it, HALF_MARATHON_M, GOAL_SEC) },
                    ),
            )
        val from = monday.minus(DASHBOARD_WEEKS - 1, DateTimeUnit.WEEK)
        return DashboardState(
            today = TODAY,
            recent = runs.filter { it.startDateLocal.date <= TODAY },
            weeks = Analytics.weeklyVolumes(runs, from, TODAY),
            wellness = wellnessSeries(wellness.filter { it.date <= TODAY }),
            fitness = fitnessView(wellness, TODAY),
            plan = context,
            ceilingM = CEILING_MILES * METERS_PER_MILE,
            loadedAt = Clock.System.now() - 4.minutes,
        )
    }

    private const val GOAL_SEC = 6300

    /** [month]'s calendar grid as the calendar screen builds it. */
    fun calendar(month: YearMonth = TODAY.yearMonth): List<CalendarWeek> =
        MonthGrid.build(month, events, runs, workouts.associateBy { it.id }, TODAY)

    /** The plan builder's checks on [plan]. */
    fun checks() = checkRows(plan, null, TODAY)

    /** A suggestion that shortens next Sunday's long run, as the rules engine words one. */
    val suggestion: Suggestion by lazy {
        val long = plan.workouts.first { it.kind == WorkoutKind.LONG && it.date > TODAY }
        val before = WorkoutSnapshot(long.name, long.steps, long.description)
        Suggestion(
            ruleId = "R4",
            reason = "Last week's long run was 30% of the week; trimming this one keeps it under a third. Less is more here.",
            citation = "Daniels' Running Formula, long runs",
            targetWorkoutId = workouts[plan.workouts.indexOf(long)].id,
            targetDate = long.date,
            groupId = null,
            writable = true,
            before = before,
            after = WorkoutSnapshot("Long 9 mi", null, "- 9mi Z2 Pace"),
            currentValue = null,
            proposedValue = null,
            fingerprint = "preview",
        )
    }
}
