package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.NewTerritory
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.fingerprint
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.weekIndexFrom
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate

/**
 * The automatic Realign card (SPEC AC 133, 147, 235; too-hard SPEC AC 5–27): the applied plan built here realigned as
 * of today, when the plan is above the athlete's recent running ([tooHard]), or after rule 0's layoff while its return
 * window reaches today, unless it was already realigned around that layoff or built after it. Both give one card, with
 * the too-hard reason.
 */
internal object RealignRule {
    // Upcoming plan weeks the progression check reads (coordinator ruling R1): app default (no book source).
    private const val PROGRESSION_WEEKS = 4

    // A completed plan week run at or under this share of its planned volume is under-completed (Daniels ch. 9's first
    // return level after a break).
    private const val UNDER_COMPLETED_SHARE = 0.5

    // Consecutive under-completed plan weeks that make a plan too hard: app default (no book source).
    private const val UNDER_COMPLETED_WEEKS = 2

    // An athlete who ran this share of the plan's recent weeks is only a little behind it (coordinator ruling R1): app
    // default (no book source).
    private const val KEPT_UP_SHARE = 0.85

    // The too-hard card's fingerprint compares this and the plan's folder, so a rejected card stays away for that plan.
    private const val TOO_HARD = "too hard"

    private const val TOO_HARD_CITATION =
        "Daniels' Running Formula ch. 13 (raise weekly mileage by about a mile per weekly run, after holding each level) and " +
            "ch. 9 (half of prior volume is the first step back); Hudson & Fitzgerald, Run Faster from the 5K to the Marathon " +
            "(a new peak at most half above the last cycle's)"

    fun drafts(input: AnalysisInput): List<RuleDraft> {
        if (input.realignInput == null) return emptyList()
        // A rejected too-hard card stays away, but leaves a layoff its own card (COR-4).
        val plan = input.plan
        // Why the plan is too hard, when it is and its card was not rejected (QA-12).
        val why =
            plan?.let { tooHard(input, it) }?.takeIf {
                fingerprint(RuleIds.REALIGN, null, "", tooHardValues(plan)) !in input.rejectedFingerprints
            }
        val tooHard = plan?.takeIf { why != null }
        val layoff = LayoffRule.layoff(input)?.takeUnless { input.planIntent.realignedAround(it) }
        if (tooHard == null && layoff == null) return emptyList()
        val proposal = Realigner.propose(input, tooHard = tooHard != null, tooHardReason = why)
        val from = if (input.firstChangeableDay == input.today) "today" else "tomorrow"
        val (reason, compared) =
            if (tooHard != null) {
                "This plan is above your recent running: ${why?.replaceFirstChar(Char::lowercase)} Rebuild from $from." to
                    tooHardValues(tooHard)
            } else {
                val missed = checkNotNull(layoff)
                val days = "${missed.days} missed days (${formatShortDate(
                    missed.first.toJavaLocalDate(),
                )} to ${formatShortDate(missed.last.toJavaLocalDate())})"
                val rebuilt =
                    if (proposal.shifted != null) {
                        "its workouts move later by whole weeks"
                    } else {
                        "it is rebuilt from $from from your current fitness"
                    }
                "Realign the plan after $days: $rebuilt, returning first with easy running." to Realigner.comparedValues(missed)
            }
        return listOf(
            RuleDraft(
                ruleId = RuleIds.REALIGN,
                reason = reason,
                citation = if (tooHard != null) TOO_HARD_CITATION else LayoffRule.CITATION,
                target = null,
                afterSteps = null,
                currentValue = null,
                proposedValue = null,
                groupKey = null,
                comparedValues = compared,
                // The card shows the proposal's diff and notes itself.
                action = SuggestionAction.Realign(proposal),
            ),
        )
    }

    /** What the too-hard card for [plan] compares: its marker and the plan's folder, so a rejection holds for that plan. */
    private fun tooHardValues(plan: AnalysedPlan): List<String> = listOf(TOO_HARD, plan.folder.id.toString())

    /**
     * Why [plan] is above the athlete's recent running, as the card says it (QA-12), or null when it is not (too-hard
     * SPEC AC 10–16, rulings R1, R2): the latest weeks run short of the plan first, as the plainest reason, then a plan
     * rising faster than the athlete's running, then a peak past the new-territory cap. It is judged only once it
     * has a completed full week and weeks still to run: one of the next [PROGRESSION_WEEKS] weeks passes its [safeLevels]
     * from current volume by more than one build rise while the athlete has not kept up with the plan, its highest
     * remaining week passes the new-territory cap, both beyond the rounding tolerance and races left out, or the latest
     * [UNDER_COMPLETED_WEEKS] completed weeks each ran at most [UNDER_COMPLETED_SHARE] of their planned volume. A week
     * holding limited, away or return-window days, one current volume leaves out or the plan was built around, is left out
     * of both the kept-up share and the under-completed weeks, which must then still be consecutive (COR-3).
     */
    private fun tooHard(
        input: AnalysisInput,
        plan: AnalysedPlan,
    ): String? {
        val start = plan.folder.startDate?.toJavaLocalDate() ?: return null
        // Full plan weeks before today's week: a lead-in is part pre-plan, and pre-plan weeks were not run to this plan.
        val completed = plan.leadInWeeks until minOf(weekIndexFrom(start, input.today.toJavaLocalDate()), plan.weekCount)
        val upcoming =
            (weekIndexFrom(start, input.firstChangeableDay.toJavaLocalDate()) until plan.weekCount).map { i ->
                plan.week(i).filter { it.kind != WorkoutKind.RACE }.sumOf { it.volume }
            }
        if (completed.isEmpty() || upcoming.isEmpty()) return null
        val unit = plan.method.volumeUnit
        // The completed plan weeks current volume reads, each planned and as run, counted runs only, but for those under
        // limited or away days or a return window: such a week says nothing of how the plan fits (COR-3).
        val recent = completed.toList().takeLast(Analytics.CURRENT_VOLUME_WEEKS.toInt())
        val ran =
            Analytics.weeklyVolumes(
                input.activities,
                start.plusWeeks(recent.first().toLong()).toKotlinLocalDate(),
                start.plusWeeks(recent.last().toLong()).toKotlinLocalDate(),
            )
        val held = input.planIntent.heldWeekIndexes(start.toKotlinLocalDate(), plan.requestedStartDate)
        val eligible =
            recent.zip(ran).filterNot { (i, week) ->
                i in held ||
                    Analytics.leftOutOfCurrentVolume(week, unit, input.calendarSpans, input.injuryReports, input.today)
            }
        val weeks = eligible.map { (i, week) -> plan.weekVolume(i) to week.volume(unit) }
        val basis = input.athleteBasis
        val current = basis.currentVolume
        val tolerance = ProgressionRule.roundingTolerance(unit) + VOLUME_EPSILON
        val step = ProgressionRule.perSessionStep(unit, plan.paces[Zone.E]?.fastSecPerMi)
        val rise = ProgressionRule.buildRise(input.runsPerWeek, step)
        // Current volume trails a plan that has just risen, so the progression check skips an athlete keeping up (R1).
        val keptUp = weeks.sumOf { it.second } + VOLUME_EPSILON >= KEPT_UP_SHARE * weeks.sumOf { it.first }
        val aboveProgression =
            current != null &&
                !keptUp &&
                safeLevels(current, basis.regainVolume, input.runsPerWeek, step).zip(upcoming).any { (safe, volume) ->
                    volume > safe + rise + tolerance
                }
        // The plan's default target was held to the peak it was built under, which today's 52 weeks may have dropped since
        // (COR-1); a record from before that peak was stored is not held to one at all.
        val peak =
            input.realignInput
                ?.buildPeakWeek
                ?.let { maxOf(it, basis.peakWeek ?: 0.0) }
                ?.takeIf { it > 0.0 }
        val abovePeak = peak != null && upcoming.max() > NewTerritory.cap(peak, current ?: 0.0) + tolerance
        val latest = eligible.takeLast(UNDER_COMPLETED_WEEKS).map { it.first }
        val lastWeeks = weeks.takeLast(UNDER_COMPLETED_WEEKS)
        val underCompleted =
            latest.size == UNDER_COMPLETED_WEEKS &&
                latest.zipWithNext().all { (earlier, later) -> later == earlier + 1 } &&
                // A week the plan leaves empty asks nothing of the athlete.
                lastWeeks.all { (plannedWeek, ranWeek) ->
                    plannedWeek > 0.0 && ranWeek <= plannedWeek * UNDER_COMPLETED_SHARE + VOLUME_EPSILON
                }
        return when {
            underCompleted -> {
                val share = lastWeeks.sumOf { it.second } / lastWeeks.sumOf { it.first }
                "You ran about ${wholePercent(share)}% of the last two weeks' plan."
            }
            aboveProgression -> "The plan rises faster than your recent running."
            abovePeak -> "The plan's peak is more than 1.5 times your biggest week of the past year."
            else -> null
        }
    }

    /**
     * The most each of the next [PROGRESSION_WEEKS] weeks may safely hold from [current] volume: walked as rule 1 walks an
     * external plan, [current] already held so the first week may rise, through the regain tiers below [established]
     * and then the build rises and holds. A tier just above [current] never holds a week below one build rise from it,
     * so an athlete a little under their established volume is not held back further than one who never reached it.
     */
    private fun safeLevels(
        current: Double,
        established: Double?,
        runsPerWeek: Int,
        step: Double,
    ): List<Double> {
        val walk = { regain: Double? ->
            val first = ProgressionRule.allowedAfter(current, ProgressionRule.holdWeeks(current, regain), regain, runsPerWeek, step)
            ProgressionRule.levels(first, regain, runsPerWeek, step, PROGRESSION_WEEKS)
        }
        return walk(established).zip(walk(null), ::maxOf)
    }
}
