package com.runningcoach.domain

import kotlin.math.min

/**
 * Norwegian Singles time-based weeks, the template shape of `R/scripts/build_feb_singles_plan.py` (no Copeland
 * tables): weekly minutes rising along the progression rule to a peak 3 weeks before race week, then tapering;
 * sub-threshold sessions rotating 3-, 6- and 10-minute reps with walk-back recoveries; easy runs and the long run
 * share the rest. Every step is timed except the race.
 */
internal object SinglesPlanBuilder : MethodPlanBuilder {
    /** First line of every easy and long run: Copeland's easy days are capped by heart rate, not pace. */
    const val EASY_NOTE = "Easy: keep heart rate at or below 70% HRmax"

    // Sub-T rep time across a week's sessions, as a share of the week (about a quarter in Copeland).
    private const val SUB_T_SHARE = 0.25

    // Copeland's short taper cuts easy running by 30-40%.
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

    override val roundingUnit: Double = ProgressionRule.roundingUnit(VolumeUnit.TIME_SEC)
    override val easyNote = EASY_NOTE

    /**
     * The week's [count] sessions in rotation, sharing [SUB_T_SHARE] of [target] as rep time; null when a rep does not
     * fit. A Base plan holds them only in its quality weeks (SPEC AC 116; [PlanType.sessionsPerWeek] makes that one); a
     * Maintenance plan as many as a race plan's build week (AC 121); a Post-race plan none (AC 126).
     */
    override fun sessions(
        plan: PlanContext,
        fullWeek: Int,
        count: Int,
        target: Double,
    ): List<List<StepNode>>? {
        val sessionWeek =
            when (plan.spec.goal.type) {
                PlanType.RACE, PlanType.MAINTENANCE -> true
                PlanType.BASE -> plan.baseQualityWeek(fullWeek)
                PlanType.POST_RACE -> false
            }
        if (!sessionWeek) return emptyList()
        val repBudgetSec = minOf(plan.spec.method.thresholdMaxSecPerSession, (SUB_T_SHARE * target / count).toInt())
        val rotationStart = (fullWeek - 1) * plan.schedule.qualityDays.size
        val sessions = List(count) { j -> subT(ROTATION[(rotationStart + j) % ROTATION.size], repBudgetSec, plan.bands) }
        return if (sessions.any { it == null }) null else sessions.filterNotNull()
    }

    /** [RACE_WEEK_SHARE] of the peak week (SPEC AC 55), and race week with the race no higher than the peak (AC 54). */
    override fun raceWeekBudget(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double = min(RACE_WEEK_SHARE * peakVolume, peakVolume - raceVolume)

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
