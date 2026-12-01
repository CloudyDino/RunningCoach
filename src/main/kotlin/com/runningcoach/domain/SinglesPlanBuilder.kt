package com.runningcoach.domain

import java.time.DayOfWeek
import kotlin.math.min

/**
 * Norwegian Singles time-based weeks, the template shape of `R/scripts/build_feb_singles_plan.py` (no Copeland
 * tables): weekly minutes stepping up from 80% of the ceiling to the ceiling, each level held for weeks; sub-threshold
 * sessions rotating 3-, 6- and 10-minute reps with walk-back recoveries; a 30% long run; easy runs share the rest.
 * Every step is timed except the race.
 */
internal object SinglesPlanBuilder : MethodPlanBuilder {
    /** First line of every easy and long run: Copeland's easy days are capped by heart rate, not pace. */
    const val EASY_NOTE = "Easy: keep heart rate at or below 70% HRmax"

    private const val START_SHARE = 0.80

    // Copeland progresses by time and holds each level at least 4 weeks.
    private const val HOLD_WEEKS = 4
    private const val LONG_RUN_SHARE = 0.30

    // Sub-T rep time across a week's sessions, as a share of the week (about a quarter in Copeland).
    private const val SUB_T_SHARE = 0.25

    // Copeland's short taper cuts easy running by 30-40%; 60% of the last week also keeps AC 70's 70% bound.
    private const val RACE_WEEK_SHARE = 0.6
    private const val WARM_UP_SEC = 600
    private const val MINUTE = SECONDS_PER_MINUTE.toDouble()

    // A week's floored easy runs fall short of its target by under a minute; two leave float headroom.
    private const val ROUNDING_LOSS = 2 * MINUTE

    private class RepOption(
        val repSec: Int,
        val walkSec: Int,
        val band: (MethodBands) -> PaceBand?,
    )

    // 3-, 6- and 10-minute reps with 60, 90 and 120 s walks, rotated session by session.
    private val ROTATION =
        listOf(
            RepOption(repSec = 180, walkSec = 60) { it.subT3 },
            RepOption(repSec = 360, walkSec = 90) { it.subT6 },
            RepOption(repSec = 600, walkSec = 120) { it.subT10 },
        )

    override fun build(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): List<PlannedWorkout> {
        val trainingWeeks = spec.weeks - 1
        val lastLevel = (trainingWeeks - 1) / HOLD_WEEKS
        val weeks =
            (0 until trainingWeeks).map { w ->
                val share = START_SHARE + (1 - START_SHARE) * (w / HOLD_WEEKS) / lastLevel
                week(spec, bands, schedule, w, spec.volumeCeiling * share)
            }
        val race = raceWorkout(spec, bands)
        val budget = min(RACE_WEEK_SHARE * weeks.last().sumOf { it.volume }, spec.volumeCeiling - race.volume)
        val easyMinutes = raceWeekEasyUnits(budget, MINUTE, schedule.raceWeekEasyDays.size, weeks.last(), VolumeUnit.TIME_SEC)
        val raceWeekEasy =
            schedule.raceWeekEasyDays.zip(easyMinutes) { day, minutes ->
                plannedWorkout(
                    spec,
                    dateIn(spec, trainingWeeks, day),
                    WorkoutKind.EASY,
                    Phase.RACE,
                    listOf(easy(minutes, bands)),
                    EASY_NOTE,
                )
            }
        return weeks.flatten() + raceWeekEasy + race
    }

    /**
     * Each week's easy runs must keep the 20-minute minimum even in the lowest week with every session at its
     * largest; race week needs room for its easy runs at the minimum within both the taper share and the ceiling.
     */
    override fun minimumCeiling(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): Double {
        val easyFloor = spec.method.easyRunMinimum + MINUTE
        val sessions = schedule.qualityDays.size
        val easyRuns = schedule.runDays.size - 1 - sessions
        val walkShare = ROTATION.maxOf { it.walkSec.toDouble() / it.repSec }
        val freeShare = 1 - LONG_RUN_SHARE - SUB_T_SHARE * (1 + walkShare)
        val training = (easyRuns * easyFloor + sessions * 2 * WARM_UP_SEC) / (freeShare * START_SHARE)
        val raceWeekRuns = schedule.raceWeekEasyDays.size
        val taper = raceWeekRuns * easyFloor / RACE_WEEK_SHARE + ROUNDING_LOSS
        val raceWeek = raceWorkout(spec, bands).volume + raceWeekRuns * easyFloor
        return maxOf(training, taper, raceWeek)
    }

    /** A training week of about [target] seconds: 30% long run, the week's sub-T sessions, easy runs share the rest. */
    private fun week(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
        weekIndex: Int,
        target: Double,
    ): List<PlannedWorkout> {
        fun workout(
            day: DayOfWeek,
            kind: WorkoutKind,
            steps: List<StepNode>,
            note: String? = null,
        ) = plannedWorkout(spec, dateIn(spec, weekIndex, day), kind, Phase.SUB_T, steps, note)

        val sessionCount = schedule.qualityDays.size
        val repBudgetSec = minOf(spec.method.thresholdMaxSecPerSession, (SUB_T_SHARE * target / sessionCount).toInt())
        val long = listOf(easy(floorUnits(LONG_RUN_SHARE * target, MINUTE), bands).copy(label = StepLabels.LONG))
        val sessions =
            schedule.qualityDays.mapIndexed { j, day ->
                day to subT(ROTATION[(weekIndex * sessionCount + j) % ROTATION.size], repBudgetSec, bands)
            }
        val easyDays = schedule.runDays - spec.longRunDay - schedule.qualityDays
        val fixed = (sessions.map { it.second } + listOf(long)).sumOf { volumeOf(it, VolumeUnit.TIME_SEC) }
        val easyMinutes = distribute(floorUnits(target - fixed, MINUTE), easyDays.size)
        return listOf(workout(spec.longRunDay, WorkoutKind.LONG, long, EASY_NOTE)) +
            sessions.map { (day, steps) -> workout(day, WorkoutKind.QUALITY, steps) } +
            easyDays.zip(easyMinutes) { day, minutes -> workout(day, WorkoutKind.EASY, listOf(easy(minutes, bands)), EASY_NOTE) }
    }

    /** Warm-up, as many reps as [repBudgetSec] holds (so at most 30 minutes of sub-T, AC 65), cool-down. */
    private fun subT(
        option: RepOption,
        repBudgetSec: Int,
        bands: MethodBands,
    ): List<StepNode> {
        val band = checkNotNull(option.band(bands)) { "Singles bands lack the ${option.repSec} s rep band" }
        val rep = LeafStep(StepLabels.SUB_T, option.repSec, null, null, band, StepIntensity.INTERVAL)
        val walk = LeafStep(StepLabels.WALK_BACK, option.walkSec, null, null, bands.rest, StepIntensity.REST)
        return listOf(
            LeafStep(StepLabels.WARM_UP, WARM_UP_SEC, null, null, bands.e, StepIntensity.WARMUP),
            RepeatBlock(repBudgetSec / option.repSec, listOf(rep, walk)),
            LeafStep(StepLabels.COOL_DOWN, WARM_UP_SEC, null, null, bands.e, StepIntensity.COOLDOWN),
        )
    }

    private fun easy(
        minutes: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.EASY, minutes * SECONDS_PER_MINUTE, null, null, bands.e, StepIntensity.ACTIVE)
}
