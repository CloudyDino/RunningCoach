package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * The athlete's readiness signals as of today (SPEC AC 153), each null when there is none: current volume by distance
 * ([weeklyDistanceM]) and by time ([weeklyTimeSec]), the longest counted run of the last
 * [Analytics.READINESS_LONGEST_RUN_WEEKS] completed weeks ([longestRunM]), the run pattern's [runsPerWeek], and how many
 * of the last [RaceReadiness.HISTORY_WEEKS] completed weeks hold a counted run ([weeksWithRuns]).
 */
data class ReadinessSignals(
    val weeklyDistanceM: Double?,
    val longestRunM: Double?,
    val runsPerWeek: Int?,
    val weeklyTimeSec: Double?,
    val weeksWithRuns: Int,
)

/** One readiness signal, in the order a note names them. */
enum class ReadinessSignal { WEEKLY_DISTANCE, LONGEST_RUN, RUNS_PER_WEEK, WEEKLY_TIME, HISTORY_WEEKS }

/** A [signal] whose [value] (null: none) is under its [threshold], both in metres, seconds, runs or weeks. */
data class ReadinessFailure(
    val signal: ReadinessSignal,
    val value: Double?,
    val threshold: Double,
)

/** A race the athlete could run instead: the shorter [suggestedM] distance (null: none) or a race on or after [earliestRaceDate]. */
data class RaceAlternative(
    val suggestedM: Double?,
    val earliestRaceDate: LocalDate,
)

/**
 * Whether the athlete can be ready to finish the race: the [weeksNeeded] a finishing plan takes, and [instead] when the
 * plan has fewer; [hasBase] when the athlete already runs every week of that plan, its peak included (QA-10).
 */
data class CompletionCheck(
    val weeksNeeded: Int,
    val instead: RaceAlternative?,
    val hasBase: Boolean = false,
)

/**
 * Whether the athlete has the base to train to improve at the race: the thresholds it misses ([failures]); with none, the
 * [minimumWeeks] a performance plan needs and [instead] when the plan has fewer.
 */
data class PerformanceCheck(
    val failures: List<ReadinessFailure>,
    val minimumWeeks: Int,
    val instead: RaceAlternative?,
)

/** One line of a readiness note: its [text], and whether it is [good] news. */
data class ReadinessLine(
    val text: String,
    val good: Boolean,
)

/**
 * The plan builder's non-blocking readiness note for a [distanceM] race the plan has [fullWeeks] to reach, from the
 * athlete's [weeklyDistanceM] and [longestRunM] (null: none): the [completion] check, always, then the [performance]
 * check when it shows (null: it does not).
 */
data class ReadinessNote(
    val distanceM: Double,
    val weeklyDistanceM: Double?,
    val longestRunM: Double?,
    val fullWeeks: Int,
    val completion: CompletionCheck,
    val performance: PerformanceCheck?,
) {
    /**
     * The note's lines, completion first: the athlete's figures read by [value], the thresholds by [threshold] and a race
     * distance's name by [raceName]. With a plan state (the overload below) the note judges the generated plan too (user decisions
     * 2026-12-08): while its preview is [PlanReadinessState.Pending], a line that would say the athlete is in a good spot
     * reads [CHECKING_LINE] instead and no good performance line shows; a plan that falls short of the race's needs
     * replaces both checks with one line saying so and what would close the gap ([planFitLine]); a plan that meets them
     * leaves the note as it is.
     */
    fun lines(
        value: (ReadinessSignal, Double) -> String,
        threshold: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
    ): List<ReadinessLine> = lines(value, threshold, raceName, plan = null)

    /** [lines], judging the generated plan by its [plan] state as described there. */
    fun lines(
        value: (ReadinessSignal, Double) -> String,
        threshold: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
        plan: PlanReadinessState?,
    ): List<ReadinessLine> {
        val race = raceName(distanceM)
        val completion = completionLine(race, value, raceName)
        val performance = performance?.let { performanceLine(it, race, threshold, raceName) }
        return when (plan) {
            null -> listOfNotNull(completion, performance)
            PlanReadinessState.Pending ->
                listOfNotNull(if (completion.good) ReadinessLine(CHECKING_LINE, false) else completion, performance?.takeUnless { it.good })
            is PlanReadinessState.Assessed -> {
                val fit = plan.readiness.fit
                val judged =
                    if (fit.meets) {
                        listOfNotNull(
                            completion,
                            performance,
                        )
                    } else {
                        listOf(planFitLine(plan.readiness, race, value, threshold))
                    }
                judged + listOfNotNull(waivedCapLine(fit, value))
            }
        }
    }

    /**
     * The line for a plan whose runs go past Daniels' 150 minutes to hold the current volume ([PlanFit.capWaived], user
     * decision 2026-12-09): the runs a week that would keep every run within it.
     */
    private fun waivedCapLine(
        fit: PlanFit,
        value: (ReadinessSignal, Double) -> String,
    ): ReadinessLine? {
        if (!fit.capWaived) return null
        val cap = checkNotNull(fit.paceMaxRun)
        val runs = fit.runsWithinCap?.takeIf { it <= PlanRequestValidator.RUNS_PER_WEEK.last }
        val fix = runs?.let { "With $it runs a week, every run could stay within it." } ?: "More runs a week would bring them within it."
        return ReadinessLine(
            "To keep your current ${value(ReadinessSignal.WEEKLY_DISTANCE, fit.currentVolume)} a week on ${fit.runsPerWeek} runs, " +
                "this plan's runs go past Daniels' ${DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE}-minute cap, " +
                "${value(ReadinessSignal.LONGEST_RUN, cap)} at your easy pace. $fix",
            false,
        )
    }

    /**
     * The line for a generated plan that falls short of its race's needs: how short (a half or 15K long run of at least
     * [WALK_BREAK_LONG_RUN_SHARE] of its need expects walk breaks; a marathon plan may not get the runner to the finish
     * comfortably), the plan's peak week and longest run against the needs, then its fix. When a run cap keeps the long
     * run short ([PlanFit.capLimited]), at any distance, nothing more would help, and the runner may not finish
     * comfortably: walk breaks, a shorter race or this distance later (user decision 2026-12-09). Otherwise one more run a
     * week when that plan meets the needs; else the earliest later race whose plan does, where one does, a shorter race
     * (never for the 5K or the mile) and, where it holds the plan back from a need, a higher typed ceiling; and, when
     * Daniels' 150 minutes at the runner's easy pace is short of the long run the race needs, walk breaks.
     */
    private fun planFitLine(
        readiness: GeneratedPlanReadiness,
        race: String,
        value: (ReadinessSignal, Double) -> String,
        threshold: (ReadinessSignal, Double) -> String,
    ): ReadinessLine {
        val fit = readiness.fit
        val band = DistanceBand.of(distanceM)
        val marathon = band == DistanceBand.MARATHON
        val volume = { v: Double -> if (fit.unit == VolumeUnit.DISTANCE_M) value(ReadinessSignal.LONGEST_RUN, v) else formatMinutes(v) }
        val status =
            when {
                marathon || fit.capLimited -> "You may not be ready to finish a $race comfortably with this plan."
                (band == DistanceBand.HALF_MARATHON || band == DistanceBand.FIFTEEN_K) &&
                    !fit.longRunMet &&
                    fit.longest >= WALK_BREAK_LONG_RUN_SHARE * fit.neededLongRun - fit.tolerance ->
                    "The long run is short of the $race target; expect walk breaks."
                else -> "Not yet in a good spot to finish a $race with this plan."
            }
        val needs = RacePlanFit.needs(distanceM)
        val atPace =
            if (fit.unit ==
                VolumeUnit.TIME_SEC
            ) {
                " (about ${formatMinutes(fit.neededPeak)} and ${formatMinutes(fit.neededLongRun)} at your easy pace)"
            } else {
                ""
            }
        val figures =
            "This plan builds to ${volume(fit.peak)} a week and a ${volume(fit.longest)} long run; a finishing plan peaks at " +
                "${threshold(ReadinessSignal.WEEKLY_DISTANCE, needs.peakWeekM)} a week and reaches a " +
                "${threshold(ReadinessSignal.LONGEST_RUN, needs.longRunM)} long run$atPace."
        val fix =
            when {
                fit.capLimited -> listOf(capLimitedFix(fit, needs, race, value))
                readiness.moreRuns != null -> listOf("With ${readiness.moreRuns} runs a week, this plan would meet those needs.")
                else ->
                    listOfNotNull(
                        readiness.limitingCeiling?.let {
                            "Your weekly ceiling of ${volume(
                                it,
                            )} holds this plan back; raising it, if that's safe for you, lets it build further."
                        },
                        consider(readiness.laterRaceDate),
                        walkBreaks(fit, needs, value),
                    )
            }
        return ReadinessLine((listOf(status, figures) + fix).joinToString(" "), false)
    }

    /**
     * What a runner can do when Daniels' 150 minutes at their easy pace keeps the long run short of the [needs] (user
     * decision 2026-12-09): walk breaks, a shorter race (never short of the 5K or the mile), or this distance later.
     */
    private fun capLimitedFix(
        fit: PlanFit,
        needs: RaceNeeds,
        race: String,
        value: (ReadinessSignal, Double) -> String,
    ): String {
        val options =
            listOfNotNull(
                "plan walk breaks",
                "choose a shorter race".takeIf {
                    distanceM > FIVE_K_M
                },
                "come back to this distance once your easy pace is faster",
            )
        val cap =
            fit.paceMaxRun?.let {
                "Daniels caps a long run at ${DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE} minutes, ${value(
                    ReadinessSignal.LONGEST_RUN,
                    it,
                )} at your easy pace"
            }
                ?: "This plan's runs are capped"
        return "$cap, short of the ${value(ReadinessSignal.LONGEST_RUN, needs.longRunM)} long run a $race needs: " +
            "${options.dropLast(1).joinToString(", ")}, or ${options.last()}."
    }

    /**
     * "Consider a race on or after 3 Jun 2027, or a shorter race.": the later race only where one was found, a shorter
     * race never for the 5K or the mile; null with neither.
     */
    private fun consider(laterRaceDate: LocalDate?): String? {
        val options =
            listOfNotNull(
                laterRaceDate?.let { "a race on or after ${formatEnglishDate(it)}" },
                "a shorter race".takeIf { distanceM > FIVE_K_M },
            )
        if (options.isEmpty()) return null
        return "Consider ${options.joinToString(", or ")}."
    }

    /** Walk breaks when Daniels' 150-minute long run at the runner's easy pace is short of the [needs]' long run; else null. */
    private fun walkBreaks(
        fit: PlanFit,
        needs: RaceNeeds,
        value: (ReadinessSignal, Double) -> String,
    ): String? {
        val cap = fit.paceMaxRun ?: return null
        if (cap >= needs.longRunM - fit.tolerance) return null
        return "Daniels caps a long run at ${DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE} minutes, " +
            "${value(ReadinessSignal.LONGEST_RUN, cap)} at your easy pace, so plan walk breaks in the race."
    }

    private fun completionLine(
        race: String,
        value: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
    ): ReadinessLine {
        val weekly = weeklyDistanceM ?: 0.0
        val longest = longestRunM ?: 0.0
        val from =
            if (weekly <= 0.0 && longest <= 0.0) {
                "with no recent running"
            } else {
                "from ${value(ReadinessSignal.WEEKLY_DISTANCE, weekly)} a week and a longest recent run of " +
                    value(ReadinessSignal.LONGEST_RUN, longest)
            }
        // Past a finishing plan's peak, its weeks are behind the athlete: "takes 1 week" would read oddly (QA-10).
        val plan =
            if (completion.hasBase) {
                "$from, you already have the base a beginner's plan builds."
            } else {
                "$from, a beginner's plan takes ${countOf(completion.weeksNeeded, "week")} and you have $fullWeeks."
            }
        val instead = completion.instead ?: return ReadinessLine("You're in a good spot to finish a $race: $plan", true)
        return ReadinessLine(
            "Not yet in a good spot to finish a $race: $plan Focus on finishing: consider ${consider(instead, raceName)}.",
            false,
        )
    }

    private fun performanceLine(
        check: PerformanceCheck,
        race: String,
        threshold: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
    ): ReadinessLine {
        if (check.failures.isNotEmpty()) {
            // Short of finishing, the base is for later: the completion line's advice comes first.
            if (completion.instead != null) {
                return ReadinessLine(
                    "Focus on finishing this one first; to race a $race for time later, build to ${buildTo(check.failures, threshold)}.",
                    false,
                )
            }
            return baseFirstLine(race, check.failures, threshold)
        }
        val instead = check.instead ?: return ReadinessLine("You're ready to train to improve your $race time.", true)
        return ReadinessLine(
            "You have the base to race a $race for time, but ${countOf(fullWeeks, "week")} is short of the " +
                "${check.minimumWeeks} a performance plan needs: consider ${consider(instead, raceName)}.",
            false,
        )
    }

    /** The thresholds of [failures] to build to: "25 mi/week, a long run of 11 mi and 4 runs/week". */
    private fun buildTo(
        failures: List<ReadinessFailure>,
        threshold: (ReadinessSignal, Double) -> String,
    ): String =
        phrases(
            failures.map { f ->
                val shown = threshold(f.signal, f.threshold)
                when (f.signal) {
                    ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.WEEKLY_TIME -> "$shown/week"
                    ReadinessSignal.LONGEST_RUN -> "a long run of $shown"
                    ReadinessSignal.RUNS_PER_WEEK -> "$shown runs/week"
                    ReadinessSignal.HISTORY_WEEKS -> "a run every week for $shown weeks"
                }
            },
        )

    /** [instead] as the races to consider: "a 10K, or a race on or after 3 Jun 2027". */
    private fun consider(
        instead: RaceAlternative,
        raceName: (Double) -> String,
    ): String {
        val shorter = listOfNotNull(instead.suggestedM?.let { "a ${raceName(it)}" })
        return (shorter + "a race on or after ${formatEnglishDate(instead.earliestRaceDate)}").joinToString(", or ")
    }
}

/** The completion line while the preview a plan-fit judgement needs is being built. */
const val CHECKING_LINE = "Checking whether this plan builds to the race's needs."

// App default (Humphrey, Hansons Half-Marathon Method ch. 4, Table 4.4's 8 mi long runs, the research's floor): a half or
// 15K plan whose long run reaches 80% of the 10 mi need, 8 mi, is short with walk breaks rather than not ready.
private const val WALK_BREAK_LONG_RUN_SHARE = 0.8

/**
 * Before a race date is set, the performance check's base advice for a [distanceM] race: the thresholds the athlete
 * misses ([failures]). The completion check needs the date.
 */
data class BaseReadinessNote(
    val distanceM: Double,
    val failures: List<ReadinessFailure>,
) {
    /** The note's line: the thresholds read by [threshold] and the race distance's name by [raceName]. */
    fun line(
        threshold: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
    ): ReadinessLine = baseFirstLine(raceName(distanceM), failures, threshold)
}

/** The performance line under the tier: build the base to [failures]' thresholds before improving at the [race]. */
private fun baseFirstLine(
    race: String,
    failures: List<ReadinessFailure>,
    threshold: (ReadinessSignal, Double) -> String,
) = ReadinessLine(
    "To race a $race for time, build your base first: ${targets(failures, threshold)} before focusing on improving this distance.",
    false,
)

/** What reaching each of [failures]' thresholds takes: the volumes to raise first, then the habits. */
private fun targets(
    failures: List<ReadinessFailure>,
    threshold: (ReadinessSignal, Double) -> String,
): String {
    val (raised, habits) = failures.partition { it.signal in RAISED }
    val raises =
        raised.mapIndexed { i, f ->
            val shown = threshold(f.signal, f.threshold)
            val target =
                when (f.signal) {
                    ReadinessSignal.WEEKLY_DISTANCE -> "your weekly mileage to $shown"
                    ReadinessSignal.LONGEST_RUN -> "your long run to $shown"
                    else -> "your weekly running to $shown"
                }
            if (i == 0) "raise $target" else target
        }
    val runs =
        habits.map { f ->
            val shown = threshold(f.signal, f.threshold)
            if (f.signal == ReadinessSignal.RUNS_PER_WEEK) "run $shown times a week" else "run every week for $shown weeks"
        }
    return phrases(raises + runs)
}

/** [parts] as one phrase: "a", "a and b", "a, b and c". */
private fun phrases(parts: List<String>): String =
    if (parts.size == 1) parts.single() else "${parts.dropLast(1).joinToString(", ")} and ${parts.last()}"

// The signals a base is built by raising; the rest are habits.
private val RAISED = setOf(ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN, ReadinessSignal.WEEKLY_TIME)

/**
 * Whether the athlete is ready for a race distance, in two tiers.
 *
 * Completion: the weeks a book's finishing plan takes from where the athlete is, joining it at the last week whose
 * volume and long run, and every earlier week's, the athlete already runs: Humphrey's Hansons Half-Marathon Method ch. 4
 * Just Finish plan for the half and the 15K, and Hudson's Run Faster ch. 12 level-1 plans for the other distances; or,
 * where fewer, the weeks Daniels' Running Formula ch. 16's novice plan takes from run-walking (a steady 10K in its 9th
 * week, which a 5K or mile takes too; the marathon in 18). It reads distance whatever the method.
 *
 * Performance: Pfitzinger's lowest tier, 25 mi a week with week-1 long runs of 9, 10 and 12 mi for the 10K, half and
 * marathon (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9), each less a 1 mi tolerance; the marathon also needs
 * 4 runs a week (Daniels' Running Formula ch. 16). Singles also needs 4 h a week, and the marathon 7 h with consistent
 * history (Copeland, The Norwegian Singles Method ch. 4, 6). The minimum weeks are Advanced Marathoning ch. 9's 12 for
 * the marathon, Faster Road Racing ch. 9–12's 8 for the 10K to the half, and the shortest plan for shorter races.
 *
 * The default distance is the longest whose performance tier the athlete meets, else the longest whose finishing plan fits
 * 12 weeks.
 *
 * App defaults (no book source): the 1 mi tolerance, the 15K taking the half's rows, "consistent" as a counted run in
 * each of the last 26 weeks, the 8-week longest-run window and the suggestion's order and 12-week horizon.
 */
object RaceReadiness {
    /** The completed weeks of history a Singles marathon needs a counted run in each of (SPEC AC 155). */
    const val HISTORY_WEEKS = 26

    // Pfitzinger's lowest weekly tier (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9).
    private const val WEEKLY_MILES = 25

    // The books' week-1 long runs (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9).
    private const val TEN_K_BOOK_LONGEST_MILES = 9
    private const val HALF_BOOK_LONGEST_MILES = 10
    private const val MARATHON_BOOK_LONGEST_MILES = 12

    // App default (no book source): how far under the books' week-1 long run a recent long run may be.
    private const val LONGEST_RUN_TOLERANCE_MILES = 1

    // Daniels' Running Formula ch. 16: 4–5 days a week for the marathon.
    private const val MARATHON_RUNS = 4

    // Copeland, The Norwegian Singles Method ch. 4 and ch. 6.
    private const val SINGLES_WEEKLY_HOURS = 4
    private const val SINGLES_MARATHON_WEEKLY_HOURS = 7

    // Advanced Marathoning ch. 9; Faster Road Racing ch. 9–12; the shortest plan the builder makes.
    private const val MARATHON_MIN_WEEKS = 12
    private const val MIDDLE_MIN_WEEKS = 8
    private val SHORT_MIN_WEEKS = PLAN_WEEKS.first

    // App default (no book source): the plan a suggestion, made before a race date is set, must fit, the length of
    // Faster Road Racing ch. 9–12's schedules.
    private const val SUGGESTION_WEEKS = 12

    // Daniels' Running Formula ch. 16, Table 16.2: from run-walking, a steady 10K in the novice plan's 9th week and the
    // marathon after its 18.
    private const val NOVICE_TEN_K_WEEKS = 9
    private const val NOVICE_MARATHON_WEEKS = 18

    // The distances a suggestion picks from, longest first (SPEC AC 156).
    private val SUGGESTIONS = listOf(MARATHON_M, HALF_MARATHON_M, TEN_K_M, FIVE_K_M)

    /**
     * A book's finishing plan: each week's volume and long run in miles, in plan order, and the [fromScratchWeeks] a plan
     * taking a runner with no base to the distance has.
     */
    private class FinishingPlan(
        val weeks: List<Pair<Int, Int>>,
        val fromScratchWeeks: Int,
    )

    // Each week as volume to long run: the Sunday run, else race week's longest before the race, whose volume leaves the
    // race out. Hudson's printed first and peak volumes are used as given; his other weeks sum the day cells, a timed
    // stretch at 10 min a mile, rounded half up.

    // Hudson, Run Faster ch. 12, 5K level 1.
    private val FINISH_5K =
        FinishingPlan(
            listOf(12 to 4, 15 to 5, 16 to 6, 17 to 6, 18 to 6, 19 to 6, 17 to 6, 20 to 6, 21 to 6, 26 to 6, 21 to 6, 17 to 6),
            NOVICE_TEN_K_WEEKS,
        )

    // Hudson, Run Faster ch. 12, 10K level 1.
    private val FINISH_10K =
        FinishingPlan(
            listOf(
                16 to 4,
                18 to 5,
                20 to 6,
                20 to 6,
                22 to 7,
                23 to 7,
                24 to 7,
                27 to 7,
                23 to 4,
                29 to 8,
                28 to 8,
                29 to 8,
                27 to 7,
                21 to 7,
            ),
            NOVICE_TEN_K_WEEKS,
        )

    // Humphrey, Hansons Half-Marathon Method ch. 4, Table 4.4 (Just Finish): a plan for the absolute novice, so one with
    // no base starts at its week 1.
    private val FINISH_HALF =
        listOf(
            7 to 3,
            9 to 3,
            13 to 4,
            16 to 5,
            18 to 6,
            20 to 6,
            23 to 7,
            25 to 8,
            26 to 6,
            28 to 8,
            28 to 6,
            32 to 10,
            31 to 8,
            32 to 10,
            31 to 8,
            32 to 10,
            24 to 6,
            16 to 4,
        ).let { FinishingPlan(it, it.size) }

    // Hudson, Run Faster ch. 12, marathon level 1.
    private val FINISH_MARATHON =
        FinishingPlan(
            listOf(
                15 to 3,
                18 to 4,
                20 to 5,
                23 to 6,
                27 to 7,
                35 to 7,
                35 to 8,
                38 to 9,
                45 to 10,
                42 to 11,
                42 to 12,
                44 to 14,
                42 to 16,
                43 to 14,
                45 to 18,
                41 to 14,
                50 to 22,
                50 to 23,
                46 to 18,
                25 to 10,
            ),
            NOVICE_MARATHON_WEEKS,
        )

    /** [band]'s finishing plan; the 15K takes the half's. */
    private fun finishingPlan(band: DistanceBand): FinishingPlan =
        when (band) {
            DistanceBand.UP_TO_5K -> FINISH_5K
            DistanceBand.TEN_K -> FINISH_10K
            DistanceBand.FIFTEEN_K, DistanceBand.HALF_MARATHON -> FINISH_HALF
            DistanceBand.MARATHON -> FINISH_MARATHON
        }

    /** The last week of [plan] the athlete joins at: every week to it within [signals]' volume and longest run; 0 for none. */
    private fun joinWeek(
        plan: FinishingPlan,
        signals: ReadinessSignals,
    ): Int {
        val volume = signals.weeklyDistanceM ?: 0.0
        val longest = signals.longestRunM ?: 0.0
        return plan.weeks
            .runningReduce { reached, week -> maxOf(reached.first, week.first) to maxOf(reached.second, week.second) }
            .takeWhile { (miles, longMiles) -> miles * METERS_PER_MILE <= volume && longMiles * METERS_PER_MILE <= longest }
            .size
    }

    /** The full weeks, race week included, a finishing plan for a [distanceM] race takes from where [signals] are. */
    fun completionWeeks(
        distanceM: Double,
        signals: ReadinessSignals,
    ): Int {
        val plan = finishingPlan(DistanceBand.of(distanceM))
        val joined = joinWeek(plan, signals)
        return if (joined == 0) plan.fromScratchWeeks else minOf(plan.fromScratchWeeks, plan.weeks.size - joined + 1)
    }

    /** A distance band's fewest full weeks (SPEC AC 159) and the signals it needs at their thresholds, whatever the method (AC 154). */
    private class Entry(
        val minimumWeeks: Int,
        val thresholds: Map<ReadinessSignal, Double>,
    )

    private val WEEKLY = ReadinessSignal.WEEKLY_DISTANCE to WEEKLY_MILES * METERS_PER_MILE

    private fun longest(bookMiles: Int) = ReadinessSignal.LONGEST_RUN to (bookMiles - LONGEST_RUN_TOLERANCE_MILES) * METERS_PER_MILE

    private val UP_TO_5K = Entry(SHORT_MIN_WEEKS, emptyMap())
    private val TEN_K = Entry(MIDDLE_MIN_WEEKS, mapOf(WEEKLY, longest(TEN_K_BOOK_LONGEST_MILES)))
    private val HALF = Entry(MIDDLE_MIN_WEEKS, mapOf(WEEKLY, longest(HALF_BOOK_LONGEST_MILES)))
    private val MARATHON =
        Entry(
            MARATHON_MIN_WEEKS,
            mapOf(WEEKLY, longest(MARATHON_BOOK_LONGEST_MILES), ReadinessSignal.RUNS_PER_WEEK to MARATHON_RUNS.toDouble()),
        )

    private val SINGLES = mapOf(ReadinessSignal.WEEKLY_TIME to SINGLES_WEEKLY_HOURS * SECONDS_PER_HOUR.toDouble())
    private val SINGLES_MARATHON =
        mapOf(
            ReadinessSignal.WEEKLY_TIME to SINGLES_MARATHON_WEEKLY_HOURS * SECONDS_PER_HOUR.toDouble(),
            ReadinessSignal.HISTORY_WEEKS to HISTORY_WEEKS.toDouble(),
        )

    /** [band]'s row; the 15K takes the half's thresholds (SPEC AC 154). */
    private fun entry(band: DistanceBand): Entry =
        when (band) {
            DistanceBand.UP_TO_5K -> UP_TO_5K
            DistanceBand.TEN_K -> TEN_K
            DistanceBand.FIFTEEN_K, DistanceBand.HALF_MARATHON -> HALF
            DistanceBand.MARATHON -> MARATHON
        }

    /** What [method] needs of a [band] race beyond the distance thresholds (SPEC AC 155); every method answers. */
    private fun methodThresholds(
        method: MethodId,
        band: DistanceBand,
    ): Map<ReadinessSignal, Double> =
        when (method) {
            MethodId.DANIELS -> emptyMap()
            MethodId.SINGLES -> if (band == DistanceBand.MARATHON) SINGLES_MARATHON else SINGLES
        }

    /**
     * The longest of the marathon, half and 10K whose performance tier [signals] already meet for [method], Daniels unless
     * given (the [failures] are none); else the longest of the marathon, half, 10K and 5K whose finishing plan they already join and whose
     * [completionWeeks] fit [SUGGESTION_WEEKS]; the 5K when none does, as with no recent running (AC 156–158).
     */
    fun suggest(
        signals: ReadinessSignals,
        method: MethodId = MethodId.DANIELS,
    ): Double =
        SUGGESTIONS.firstOrNull { it > FIVE_K_M && failures(it, signals, method).isEmpty() }
            ?: SUGGESTIONS.firstOrNull {
                joinWeek(finishingPlan(DistanceBand.of(it)), signals) > 0 && completionWeeks(it, signals) <= SUGGESTION_WEEKS
            } ?: FIVE_K_M

    /** Each threshold of a [distanceM] race that [signals] miss, in signal order; a signal with no value misses (AC 154, 155). */
    fun failures(
        distanceM: Double,
        signals: ReadinessSignals,
        method: MethodId,
    ): List<ReadinessFailure> {
        val values =
            mapOf(
                ReadinessSignal.WEEKLY_DISTANCE to signals.weeklyDistanceM,
                ReadinessSignal.LONGEST_RUN to signals.longestRunM,
                ReadinessSignal.RUNS_PER_WEEK to signals.runsPerWeek?.toDouble(),
                ReadinessSignal.WEEKLY_TIME to signals.weeklyTimeSec,
                ReadinessSignal.HISTORY_WEEKS to signals.weeksWithRuns.toDouble(),
            )
        val band = DistanceBand.of(distanceM)
        return (entry(band).thresholds + methodThresholds(method, band)).entries.sortedBy { it.key }.mapNotNull { (signal, threshold) ->
            val value = values[signal]
            ReadinessFailure(signal, value, threshold).takeIf { value == null || value < threshold }
        }
    }

    /** The fewest full weeks a [distanceM] race's plan should have (SPEC AC 159). */
    fun minimumWeeks(distanceM: Double): Int = entry(DistanceBand.of(distanceM)).minimumWeeks

    /**
     * The note for a [distanceM] race from [startDate] to [raceDate]. The completion check always shows: the plan's full
     * weeks against [completionWeeks], with, when they fall short, the longest of the [SUGGESTIONS] shorter than
     * [distanceM] whose finishing plan they fit. With no [failures] the performance check shows once completion passes:
     * the plan's weeks against [minimumWeeks], with, when they fall short, the longest shorter distance whose thresholds
     * pass and whose minimum weeks fit; a base already there adds nothing to a completion line that falls short, and an
     * athlete who joins no week of the finishing plan, as with no recent running, has no base to improve from (QA-11). With
     * failures it shows only when [goalSet], a goal the user typed (user feedback 2026-12-05): the base to build first,
     * or, short of completion, later. A shorter race is offered only when the plan has the shortest plan's weeks. Either
     * check's earliest race date is the first with [raceDate]'s weekday whose plan has the weeks it needs, and never
     * fewer than the shortest plan.
     */
    fun note(
        distanceM: Double,
        signals: ReadinessSignals,
        method: MethodId,
        startDate: LocalDate,
        raceDate: LocalDate,
        goalSet: Boolean,
    ): ReadinessNote {
        val fullWeeks = planWeeks(startDate, raceDate) - leadInWeeks(mondayOnOrBefore(startDate), startDate)

        fun instead(
            weeks: Int,
            fits: (Double) -> Boolean,
        ): RaceAlternative? {
            if (fullWeeks >= weeks) return null
            val folderStart = mondayOnOrBefore(startDate)
            val planWeeks = maxOf(weeks, PLAN_WEEKS.first)
            val earliest =
                folderStart
                    .plus(leadInWeeks(folderStart, startDate) + planWeeks - 1, DateTimeUnit.WEEK)
                    .plus(raceDate.dayOfWeek.ordinal, DateTimeUnit.DAY)
            // No plan is shorter than the shortest, so fewer weeks fit no shorter race either.
            val shorter = SUGGESTIONS.firstOrNull { it < distanceM && fullWeeks >= SHORT_MIN_WEEKS && fits(it) }
            return RaceAlternative(shorter, earliest)
        }

        val needed = completionWeeks(distanceM, signals)
        val finishingPlan = finishingPlan(DistanceBand.of(distanceM))
        val joined = joinWeek(finishingPlan, signals)
        val completion =
            CompletionCheck(needed, instead(needed) { completionWeeks(it, signals) <= fullWeeks }, joined == finishingPlan.weeks.size)
        val finishing = completion.instead == null
        val failures = failures(distanceM, signals, method)
        // A distance with no tier (the 5K, the mile) still needs a base from real running, at least the finishing plan's
        // first week, before the athlete is ready to improve at it: never beside "with no recent running" (QA-11).
        val shows = if (failures.isEmpty()) finishing && joined > 0 else goalSet
        val performance =
            if (shows) {
                val minimum = minimumWeeks(distanceM)
                val short =
                    if (failures.isEmpty()) {
                        instead(minimum) { failures(it, signals, method).isEmpty() && minimumWeeks(it) <= fullWeeks }
                    } else {
                        null
                    }
                PerformanceCheck(failures, minimum, short)
            } else {
                null
            }
        return ReadinessNote(distanceM, signals.weeklyDistanceM, signals.longestRunM, fullWeeks, completion, performance)
    }

    /** The note for a [distanceM] race before a race date is set: the performance check's base advice, null when [failures] are none. */
    fun baseNote(
        distanceM: Double,
        signals: ReadinessSignals,
        method: MethodId,
    ): BaseReadinessNote? = failures(distanceM, signals, method).takeIf { it.isNotEmpty() }?.let { BaseReadinessNote(distanceM, it) }
}
