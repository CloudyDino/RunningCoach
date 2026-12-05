package com.runningcoach.domain

/**
 * Norwegian Singles time-based weeks, the template shape of `R/scripts/build_feb_singles_plan.py` (no Copeland
 * tables): weekly minutes rising along the progression rule to a peak before the race distance's taper, then tapering;
 * sub-threshold sessions rotating 3-, 6- and 10-minute reps with walk recoveries; easy runs and the long run
 * share the rest. Every step is timed except the race.
 */
internal object SinglesPlanBuilder : MethodPlanBuilder {
    /** First line of every easy and long run: Copeland's easy days are capped by heart rate, not pace. */
    const val EASY_NOTE = "Easy: keep heart rate at or below 70% HRmax"

    // Sub-T rep time across a week's sessions, as a share of the week (about a quarter in Copeland).
    private const val SUB_T_SHARE = 0.25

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

    /**
     * A Copeland race week ([RaceWeekShape.easyCuts]: Tables 3.3 and 3.5, the 5K's normal week of ch. 4) is the normal
     * week with the race in the long run's place, so it is not held to the peak with its race; a marathon's race week is
     * (AC 54).
     */
    override fun raceWeekBound(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double = if (plan.taper.raceWeek.easyCuts != null) peakVolume else peakVolume - raceVolume

    /**
     * A Copeland race week's budget is the normal training week, the [peak], less its cuts to the last easy runs before
     * the race, each a share of the normal easy run ([PlanContext.normalEasyUnits]); its race, in the long run's place, is
     * not counted. A marathon's race week takes its share of the peak less the race, as Daniels' does.
     */
    override fun raceWeekBudget(
        plan: PlanContext,
        peak: Week,
        raceVolume: Double,
    ): Double {
        val cuts = plan.taper.raceWeek.easyCuts ?: return super.raceWeekBudget(plan, peak, raceVolume)
        return peak.volume - cuts.sum() * plan.normalEasyUnits(peak) * plan.unit
    }

    /**
     * Copeland's sharpener (Tables 3.3, 3.5): warm-up, [sharpener]'s reps at the sub-T band of its rep distance's race
     * pace, the last of them at [goalBand], the goal race's pace, each with its walk, then cool-down. Every rep is
     * labelled sub-T, the method's quality work, so the week counts it among its sessions.
     */
    override fun sharpener(
        plan: PlanContext,
        sharpener: Sharpener,
        goalBand: PaceBand,
    ): List<StepNode> {
        val bands = plan.bands
        val subT = listOf(bands.subT3, bands.subT6, bands.subT10)
        val repBand =
            checkNotNull(
                subT[
                    plan.spec.method.bandRaceDistancesM
                        .indexOf(sharpener.repPaceDistanceM),
                ],
            ) { "No sub-T band" }
        val walk = LeafStep(StepLabels.WALK, sharpener.walkSec, null, null, bands.rest, StepIntensity.REST)
        val rep = { band: PaceBand -> LeafStep(StepLabels.SUB_T, sharpener.repSec, null, null, band, StepIntensity.INTERVAL) }
        return listOf(
            LeafStep(StepLabels.WARM_UP, WARM_UP_SEC, null, null, bands.e, StepIntensity.WARMUP),
            RepeatBlock(sharpener.reps - sharpener.goalPaceReps, listOf(rep(repBand), walk)),
            RepeatBlock(sharpener.goalPaceReps, listOf(rep(goalBand), walk)),
            LeafStep(StepLabels.COOL_DOWN, WARM_UP_SEC, null, null, bands.e, StepIntensity.COOLDOWN),
        )
    }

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
        val walk = LeafStep(StepLabels.WALK, option.walkSec, null, null, bands.rest, StepIntensity.REST)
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
