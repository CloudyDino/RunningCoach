package com.runningcoach.domain

import kotlin.math.min

/**
 * Norwegian Singles time-based weeks, the template shape of `R/scripts/build_feb_singles_plan.py` (no Copeland
 * tables): weekly minutes stepping up from [START_SHARE] of the ceiling to the ceiling in levels held for weeks;
 * sub-threshold sessions rotating 3-, 6- and 10-minute reps with walk-back recoveries; easy runs and the long run
 * share the rest. Every step is timed except the race.
 */
internal object SinglesPlanBuilder : MethodPlanBuilder {
    /** First line of every easy and long run: Copeland's easy days are capped by heart rate, not pace. */
    const val EASY_NOTE = "Easy: keep heart rate at or below 70% HRmax"

    private const val START_SHARE = 0.80

    // Copeland progresses by time and holds each level about 4 weeks.
    private const val HOLD_WEEKS = 4

    // At least this many steps from the start level to the ceiling, so no step rises more than a third of the
    // start-to-ceiling gap (under 10% week over week), however short the plan.
    private const val MIN_STEPS = 3

    // Sub-T rep time across a week's sessions, as a share of the week (about a quarter in Copeland).
    private const val SUB_T_SHARE = 0.25

    // Copeland's short taper cuts easy running by 30-40%; 60% of the last week also keeps AC 70's 70% bound.
    private const val RACE_WEEK_SHARE = 0.6
    private const val WARM_UP_SEC = 600
    private const val MINUTE = SECONDS_PER_MINUTE.toDouble()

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

    override val roundingUnit = MINUTE
    override val easyNote = EASY_NOTE

    /**
     * Levels spread evenly over the training weeks, the top level (the ceiling) ending the block: about
     * [HOLD_WEEKS] weeks a level, but at least [MIN_STEPS] steps up.
     */
    override fun trainingWeeks(plan: PlanContext): List<Week> {
        val trainingWeeks = plan.spec.weeks - 1
        val steps = maxOf(MIN_STEPS, trainingWeeks / HOLD_WEEKS - 1)
        return (0 until trainingWeeks).map { w ->
            val level = w * (steps + 1) / trainingWeeks
            plan.week(w, plan.spec.volumeCeiling * (START_SHARE + (1 - START_SHARE) * level / steps))
        }
    }

    /** The week's sessions in rotation, sharing [SUB_T_SHARE] of [target] as rep time; null when a rep does not fit. */
    override fun sessions(
        plan: PlanContext,
        weekIndex: Int,
        count: Int,
        target: Double,
    ): List<List<StepNode>>? {
        if (count == 0) return emptyList()
        val repBudgetSec = minOf(plan.spec.method.thresholdMaxSecPerSession, (SUB_T_SHARE * target / count).toInt())
        val rotationStart = weekIndex * plan.schedule.qualityDays.size
        val sessions = List(count) { j -> subT(ROTATION[(rotationStart + j) % ROTATION.size], repBudgetSec, plan.bands) }
        return if (sessions.any { it == null }) null else sessions.filterNotNull()
    }

    /** [RACE_WEEK_SHARE] of the last training week, and race week with the race within the ceiling. */
    override fun raceWeekBudget(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double = min(RACE_WEEK_SHARE * lastWeekVolume, plan.spec.volumeCeiling - raceVolume)

    /**
     * Warm-up, as many reps as [repBudgetSec] holds (so within [TrainingMethod.thresholdMaxSecPerSession] of sub-T,
     * AC 65), cool-down; null when not one rep fits.
     */
    private fun subT(
        option: RepOption,
        repBudgetSec: Int,
        bands: MethodBands,
    ): List<StepNode>? {
        val reps = repBudgetSec / option.repSec
        if (reps == 0) return null
        val band = checkNotNull(option.band(bands)) { "Singles bands lack the ${option.repSec} s rep band" }
        val rep = LeafStep(StepLabels.SUB_T, option.repSec, null, null, band, StepIntensity.INTERVAL)
        val walk = LeafStep(StepLabels.WALK_BACK, option.walkSec, null, null, bands.rest, StepIntensity.REST)
        return listOf(
            LeafStep(StepLabels.WARM_UP, WARM_UP_SEC, null, null, bands.e, StepIntensity.WARMUP),
            RepeatBlock(reps, listOf(rep, walk)),
            LeafStep(StepLabels.COOL_DOWN, WARM_UP_SEC, null, null, bands.e, StepIntensity.COOLDOWN),
        )
    }

    override fun easy(
        units: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.EASY, units * SECONDS_PER_MINUTE, null, null, bands.e, StepIntensity.ACTIVE)
}
