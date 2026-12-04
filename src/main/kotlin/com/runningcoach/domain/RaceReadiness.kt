package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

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

/**
 * The plan builder's non-blocking readiness note for a [distanceM] race (SPEC AC 159, 160): its [failures], the plan's
 * [fullWeeks] to the race (null without a race date), the [suggestedM] distance and, with a race date, the
 * [earliestRaceDate] the books allow.
 */
data class ReadinessNote(
    val distanceM: Double,
    val failures: List<ReadinessFailure>,
    val fullWeeks: Int?,
    val suggestedM: Double,
    val earliestRaceDate: LocalDate?,
) {
    /**
     * The note: each failing signal with the athlete's figure ([value]) and the threshold ([threshold]); then, with a race
     * date, the weeks to the race, the [suggestedM] distance unless it is the chosen one, and [earliestRaceDate]. A race
     * distance is named by [raceName].
     */
    fun message(
        value: (ReadinessSignal, Double) -> String,
        threshold: (ReadinessSignal, Double) -> String,
        raceName: (Double) -> String,
    ): String {
        val race = raceName(distanceM)
        val sentences = mutableListOf<String>()
        if (failures.isNotEmpty()) {
            val athlete = phrases(failures.map { has(it, value) }).replaceFirstChar(Char::uppercase)
            sentences += "$athlete; a $race needs ${phrases(failures.map { needs(it, threshold) })}."
        }
        val earliest = earliestRaceDate
        if (fullWeeks != null && earliest != null) {
            val what = if (failures.isEmpty()) "a $race" else "that"
            sentences += "In $fullWeeks weeks $what needs a faster build than the books allow."
            val instead = listOfNotNull(suggestedM.takeIf { it != distanceM }?.let { "a ${raceName(it)}" })
            sentences += "Consider ${(instead + "a race on or after ${earliest.format(DAY_MONTH_YEAR)}").joinToString(", or ")}."
        }
        return sentences.joinToString(" ")
    }

    private fun has(
        failure: ReadinessFailure,
        value: (ReadinessSignal, Double) -> String,
    ): String {
        val shown = failure.value?.let { value(failure.signal, it) }
        return when (failure.signal) {
            ReadinessSignal.WEEKLY_DISTANCE -> shown?.let { "you run $it a week" } ?: "you have no recent weekly running"
            ReadinessSignal.LONGEST_RUN -> shown?.let { "your longest recent run is $it" } ?: "you have no recent long run"
            ReadinessSignal.RUNS_PER_WEEK -> shown?.let { "you run $it times a week" } ?: "you have no regular weekly runs"
            ReadinessSignal.WEEKLY_TIME -> shown?.let { "you train $it a week" } ?: "you have no recent weekly training time"
            ReadinessSignal.HISTORY_WEEKS -> "you ran in ${shown ?: "none"} of the last ${RaceReadiness.HISTORY_WEEKS} weeks"
        }
    }

    private fun needs(
        failure: ReadinessFailure,
        threshold: (ReadinessSignal, Double) -> String,
    ): String {
        val shown = threshold(failure.signal, failure.threshold)
        return when (failure.signal) {
            ReadinessSignal.WEEKLY_DISTANCE -> "$shown a week"
            ReadinessSignal.LONGEST_RUN -> "a long run of $shown"
            ReadinessSignal.RUNS_PER_WEEK -> "$shown runs a week"
            ReadinessSignal.WEEKLY_TIME -> "$shown of running a week"
            ReadinessSignal.HISTORY_WEEKS -> "a run in each of the last $shown weeks"
        }
    }

    /** [parts] as one phrase: "a", "a and b", "a, b and c". */
    private fun phrases(parts: List<String>): String =
        if (parts.size == 1) parts.single() else "${parts.dropLast(1).joinToString(", ")} and ${parts.last()}"
}

/**
 * Whether the athlete is ready to train for a race distance (SPEC AC 153–160). The distance thresholds are
 * Pfitzinger's lowest tier, 25 mi a week with week-1 long runs of 9, 10 and 12 mi for the 10K, half and marathon
 * (Faster Road Racing ch. 8–12; Advanced Marathoning ch. 9), each less a 1 mi tolerance; the marathon also needs 4 runs a
 * week (Daniels' Running Formula ch. 16). Singles also needs 4 h a week, and the marathon 7 h with consistent history
 * (Copeland, The Norwegian Singles Method ch. 4, 6). The minimum weeks are Advanced Marathoning ch. 9's 12 for the
 * marathon and Faster Road Racing's 8 for the 10K to the half; under the thresholds, 10 more for ch. 8's base schedule.
 * App defaults (no book source): the 1 mi tolerance, the 15K taking the half's thresholds, "consistent" as a counted run
 * in each of the last 26 weeks, and the 8-week longest-run window.
 */
object RaceReadiness {
    /** The completed weeks of history a Singles marathon needs a counted run in each of (SPEC AC 155). */
    const val HISTORY_WEEKS = 26

    private const val WEEKLY_MILES = 25
    private const val TEN_K_LONGEST_MILES = 8
    private const val HALF_LONGEST_MILES = 9
    private const val MARATHON_LONGEST_MILES = 11
    private const val MARATHON_RUNS = 4
    private const val SINGLES_WEEKLY_SEC = 14_400
    private const val SINGLES_MARATHON_WEEKLY_SEC = 25_200

    private const val MARATHON_MIN_WEEKS = 12
    private const val MIDDLE_MIN_WEEKS = 8
    private const val SHORT_MIN_WEEKS = 6

    // The base-building weeks a runner under the thresholds needs first (Faster Road Racing ch. 8).
    private const val BASE_WEEKS = 10

    // The distances a suggestion picks from, longest first (SPEC AC 156).
    private val SUGGESTIONS = listOf(MARATHON_M, HALF_MARATHON_M, TEN_K_M, FIVE_K_M)

    /** The longest of the marathon, half, 10K and 5K whose thresholds [signals] pass; the 5K when none does (AC 156, 157). */
    fun suggest(
        signals: ReadinessSignals,
        method: MethodId,
    ): Double = SUGGESTIONS.firstOrNull { failures(it, signals, method).isEmpty() } ?: FIVE_K_M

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
        return thresholds(distanceM, method).mapNotNull { (signal, threshold) ->
            val value = values[signal]
            ReadinessFailure(signal, value, threshold).takeIf { value == null || value < threshold }
        }
    }

    /** The fewest full weeks a [distanceM] race's plan should have (SPEC AC 159). */
    fun minimumWeeks(distanceM: Double): Int =
        when {
            distanceM <= FIVE_K_M -> SHORT_MIN_WEEKS
            distanceM < MARATHON_M -> MIDDLE_MIN_WEEKS
            else -> MARATHON_MIN_WEEKS
        }

    /**
     * The note for a [distanceM] race from [startDate] to [raceDate] (null: not set), or null when none shows (SPEC AC
     * 159, 160): with failing thresholds, unless the plan has at least the minimum weeks plus the base weeks; with
     * passing ones, when it has fewer than the minimum weeks. The earliest race date is the first with [raceDate]'s
     * weekday whose plan has exactly those weeks.
     */
    fun note(
        distanceM: Double,
        signals: ReadinessSignals,
        method: MethodId,
        startDate: LocalDate,
        raceDate: LocalDate?,
    ): ReadinessNote? {
        val failures = failures(distanceM, signals, method)
        val folderStart = mondayOnOrBefore(startDate)
        val leadIn = if (startDate == folderStart) 0 else 1
        val fullWeeks = raceDate?.let { PlanRequestValidator.planWeeks(startDate, it) - leadIn }
        val required = minimumWeeks(distanceM) + if (failures.isEmpty()) 0 else BASE_WEEKS
        val shows = if (failures.isEmpty()) fullWeeks != null && fullWeeks < required else fullWeeks == null || fullWeeks < required
        if (!shows) return null
        val earliest =
            raceDate?.let {
                folderStart.plusWeeks(leadIn + required - 1L).with(TemporalAdjusters.nextOrSame(it.dayOfWeek))
            }
        return ReadinessNote(distanceM, failures, fullWeeks, suggest(signals, method), earliest)
    }

    /** Each signal a [distanceM] race needs under [method], with its threshold (SPEC AC 154, 155). */
    private fun thresholds(
        distanceM: Double,
        method: MethodId,
    ): List<Pair<ReadinessSignal, Double>> {
        val weekly = ReadinessSignal.WEEKLY_DISTANCE to WEEKLY_MILES * METERS_PER_MILE
        val longest = { miles: Int -> ReadinessSignal.LONGEST_RUN to miles * METERS_PER_MILE }
        val marathon = distanceM >= MARATHON_M
        val byDistance =
            when {
                distanceM <= FIVE_K_M -> emptyList()
                distanceM <= TEN_K_M -> listOf(weekly, longest(TEN_K_LONGEST_MILES))
                !marathon -> listOf(weekly, longest(HALF_LONGEST_MILES))
                else -> listOf(weekly, longest(MARATHON_LONGEST_MILES), ReadinessSignal.RUNS_PER_WEEK to MARATHON_RUNS.toDouble())
            }
        val byTime =
            when {
                method != MethodId.SINGLES -> emptyList()
                !marathon -> listOf(ReadinessSignal.WEEKLY_TIME to SINGLES_WEEKLY_SEC.toDouble())
                else ->
                    listOf(
                        ReadinessSignal.WEEKLY_TIME to SINGLES_MARATHON_WEEKLY_SEC.toDouble(),
                        ReadinessSignal.HISTORY_WEEKS to HISTORY_WEEKS.toDouble(),
                    )
            }
        return byDistance + byTime
    }
}
