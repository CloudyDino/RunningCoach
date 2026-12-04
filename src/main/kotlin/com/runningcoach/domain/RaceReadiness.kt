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
 * [fullWeeks] to the race (null without a race date), the shorter [suggestedM] distance the athlete could race in those
 * weeks instead (null: none), and, with a race date, the [earliestRaceDate] the books allow.
 */
data class ReadinessNote(
    val distanceM: Double,
    val failures: List<ReadinessFailure>,
    val fullWeeks: Int?,
    val suggestedM: Double?,
    val earliestRaceDate: LocalDate?,
) {
    /**
     * The note: each failing signal with the athlete's figure ([value]) and the threshold ([threshold]); then, with a race
     * date, the weeks to the race, the [suggestedM] distance when there is one, and [earliestRaceDate]. A race distance is
     * named by [raceName].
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
            val instead = listOfNotNull(suggestedM?.let { "a ${raceName(it)}" })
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
 * (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9), each less a 1 mi tolerance; the marathon also needs 4 runs a
 * week (Daniels' Running Formula ch. 16). Singles also needs 4 h a week, and the marathon 7 h with consistent history
 * (Copeland, The Norwegian Singles Method ch. 4, 6). The minimum weeks are Advanced Marathoning ch. 9's 12 for the
 * marathon, Faster Road Racing ch. 9–12's 8 for the 10K to the half, and the shortest plan for shorter races; under the
 * thresholds, 10 more for Faster Road Racing ch. 8's base schedule. App defaults (no book source): the 1 mi tolerance,
 * the 15K taking the half's thresholds, "consistent" as a counted run in each of the last 26 weeks, and the 8-week
 * longest-run window.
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
    private val SHORT_MIN_WEEKS = PlanRequestValidator.PLAN_WEEKS.first

    // The base-building weeks a runner under the thresholds needs first (Faster Road Racing ch. 8).
    private const val BASE_WEEKS = 10

    // The distances a suggestion picks from, longest first (SPEC AC 156).
    private val SUGGESTIONS = listOf(MARATHON_M, HALF_MARATHON_M, TEN_K_M, FIVE_K_M)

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
        val band = DistanceBand.of(distanceM)
        return (entry(band).thresholds + methodThresholds(method, band)).entries.sortedBy { it.key }.mapNotNull { (signal, threshold) ->
            val value = values[signal]
            ReadinessFailure(signal, value, threshold).takeIf { value == null || value < threshold }
        }
    }

    /** The fewest full weeks a [distanceM] race's plan should have (SPEC AC 159). */
    fun minimumWeeks(distanceM: Double): Int = entry(DistanceBand.of(distanceM)).minimumWeeks

    /**
     * The note for a [distanceM] race from [startDate] to [raceDate] (null: not set), or null when none shows (SPEC AC
     * 159, 160): with failing thresholds, unless the plan has at least the minimum weeks plus the base weeks; with
     * passing ones, when it has fewer than the minimum weeks. The earliest race date is the first with [raceDate]'s
     * weekday whose plan has exactly those weeks. The distance it suggests instead is the longest of the [SUGGESTIONS]
     * shorter than [distanceM] whose thresholds [signals] pass and whose minimum weeks the plan has: never a longer race,
     * nor one the weeks to the race do not fit either; none when no such distance is left.
     */
    fun note(
        distanceM: Double,
        signals: ReadinessSignals,
        method: MethodId,
        startDate: LocalDate,
        raceDate: LocalDate?,
    ): ReadinessNote? {
        val failures = failures(distanceM, signals, method)
        val fullWeeks = raceDate?.let { PlanRequestValidator.fullWeeks(startDate, it) }
        val required = minimumWeeks(distanceM) + if (failures.isEmpty()) 0 else BASE_WEEKS
        val shows = if (failures.isEmpty()) fullWeeks != null && fullWeeks < required else fullWeeks == null || fullWeeks < required
        if (!shows) return null
        val folderStart = mondayOnOrBefore(startDate)
        val earliest =
            raceDate?.let {
                folderStart.plusWeeks(leadInWeeks(folderStart, startDate) + required - 1L).with(TemporalAdjusters.nextOrSame(it.dayOfWeek))
            }
        val instead =
            SUGGESTIONS.firstOrNull { d ->
                d < distanceM && failures(d, signals, method).isEmpty() && (fullWeeks == null || minimumWeeks(d) <= fullWeeks)
            }
        return ReadinessNote(distanceM, failures, fullWeeks, instead, earliest)
    }
}
