package com.runningcoach.ui

import com.runningcoach.domain.MISSING
import com.runningcoach.domain.MetricReading
import com.runningcoach.domain.NormalRange
import com.runningcoach.domain.RangePosition
import com.runningcoach.domain.Readiness
import com.runningcoach.domain.ReadinessVerdict
import com.runningcoach.domain.WellnessMetric
import com.runningcoach.domain.WellnessReadiness
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import kotlinx.datetime.toKotlinLocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One row of the Readiness card: the field's [title], its recent [value] ([MISSING] without one), its range bar's
 * normal band from [bandStart] to [bandEnd] and [marker] for the value, as shares of the bar (no band and no marker
 * without them), and whether the value is [worse] than the normal range.
 */
data class ReadinessRow(
    val title: String,
    val value: String,
    val bandStart: Float,
    val bandEnd: Float,
    val marker: Float?,
    val worse: Boolean,
)

/** The Readiness card: its [verdict], [title] and [detail] lines and one row per field. */
data class ReadinessView(
    val verdict: ReadinessVerdict,
    val title: String,
    val detail: String,
    val rows: List<ReadinessRow>,
)

/** The Readiness card for [DashboardState.wellness] on its today, aware of today's planned workout. */
val DashboardState.readiness: ReadinessView?
    get() {
        val day = today ?: return null
        val zone =
            todaysWorkouts.firstOrNull()?.let {
                WorkoutClassifier.mainZone(
                    it.workout
                        ?.doc
                        ?.steps
                        .orEmpty(),
                )
            }
        return readinessView(WellnessReadiness.assess(wellness, day.toKotlinLocalDate()), zone)
    }

/**
 * The Readiness card for [readiness]: [todayZone] is the main zone of today's planned workout, null with none planned,
 * which the ready verdict names.
 */
fun readinessView(
    readiness: Readiness,
    todayZone: Zone?,
): ReadinessView =
    ReadinessView(
        readiness.verdict,
        readinessTitle(readiness.verdict, todayZone),
        readinessDetail(readiness),
        readiness.readings.map(::readinessRow),
    )

/** The verdict line: ready for today's session or run, or to train; take it easier; or not enough data. */
fun readinessTitle(
    verdict: ReadinessVerdict,
    todayZone: Zone?,
): String =
    when (verdict) {
        ReadinessVerdict.EASIER -> "Take it easier today"
        ReadinessVerdict.UNKNOWN -> "Not enough wellness data"
        ReadinessVerdict.READY ->
            when {
                todayZone == null -> "Ready to train"
                SESSION_NAMES[todayZone] != null -> "Ready for today's ${SESSION_NAMES.getValue(todayZone)} session"
                else -> "Ready for today's run"
            }
    }

/** The names of the sessions the ready verdict names; any other workout is a run. */
private val SESSION_NAMES =
    mapOf(Zone.M to "marathon-pace", Zone.SUB_T to "sub-threshold", Zone.T to "threshold", Zone.I to "interval", Zone.R to "repetition")

/**
 * The line under the verdict: which fields are outside the normal range and which way, the rest within it, then any
 * field with no recent data and any with too little history for a normal range; for no verdict, what readiness needs.
 */
fun readinessDetail(readiness: Readiness): String {
    val metrics = WellnessMetric.entries
    if (readiness.verdict == ReadinessVerdict.UNKNOWN) {
        return "Readiness needs ${WellnessReadiness.MIN_RECENT_VALUES} of the last ${WellnessReadiness.RECENT_DAYS} days and " +
            "${WellnessReadiness.MIN_BASELINE_VALUES} of the ${WellnessReadiness.BASELINE_DAYS} before them, for " +
            "${numberWord(WellnessReadiness.MIN_JUDGED)} of ${joinAnd(metrics.map { metricName(it, false) })}."
    }
    val judged = readiness.readings.filter { it.position != null }
    val noRecent = readiness.readings.filter { it.recent == null }.map { it.metric }
    val noRange = readiness.readings.filter { it.recent != null && it.range == null }.map { it.metric }
    val outside = judged.filter { it.position != RangePosition.WITHIN }
    val within = judged.filter { it.position == RangePosition.WITHIN }.map { it.metric }
    val main =
        when {
            readiness.verdict == ReadinessVerdict.EASIER ->
                "${joinAnd(judged.filter { it.worse }.mapIndexed { i, r -> outsidePhrase(r, i == 0) })} your normal range."
            outside.isEmpty() && within.size == metrics.size ->
                "All ${numberWord(metrics.size)} are within your normal range."
            outside.isEmpty() -> "${joinAnd(within.mapIndexed { i, m -> metricName(m, i == 0) })} are within your normal range."
            else ->
                "${joinAnd(outside.mapIndexed { i, r -> outsidePhrase(r, i == 0) })} your normal range" +
                    within.takeIf { it.isNotEmpty() }?.let { w -> ", ${joinAnd(w.map { metricName(it, false) })} within it" }.orEmpty() +
                    "."
        }
    return listOfNotNull(
        main,
        noRecent.takeIf { it.isNotEmpty() }?.let { "No recent ${joinAnd(it.map { m -> metricName(m, false) })} data." },
        noRange.takeIf { it.isNotEmpty() }?.let {
            "Not enough history for a normal range of ${joinAnd(
                it.map { m ->
                    metricName(m, false)
                },
            )}."
        },
    ).joinToString(" ")
}

/** [n] as a word, as the readiness line counts its fields: "two", "three". */
private fun numberWord(n: Int): String = NUMBER_WORDS.getOrNull(n) ?: "$n"

private val NUMBER_WORDS = listOf("no", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

/** "HRV is below", "resting HR is above": [r] against its range, its name capitalised when [first]. */
private fun outsidePhrase(
    r: MetricReading,
    first: Boolean,
): String = "${metricName(r.metric, first)} is ${if (r.position == RangePosition.ABOVE) "above" else "below"}"

/** The field's name in a sentence, capitalised when [first]: HRV, resting HR, sleep. */
private fun metricName(
    metric: WellnessMetric,
    first: Boolean,
): String {
    val name =
        when (metric) {
            WellnessMetric.HRV -> "HRV"
            WellnessMetric.RESTING_HR -> "resting HR"
            WellnessMetric.SLEEP -> "sleep"
        }
    return if (first) name.replaceFirstChar { it.uppercase() } else name
}

/** "a", "a and b", "a, b and c". */
private fun joinAnd(parts: List<String>): String =
    if (parts.size <= 1) parts.joinToString() else "${parts.dropLast(1).joinToString(", ")} and ${parts.last()}"

/** [r] as the card's row: its title, its value as the wellness tiles write it, and its range bar. */
fun readinessRow(r: MetricReading): ReadinessRow {
    val field = r.metric.field
    val title = if (r.metric == WellnessMetric.RESTING_HR) "Resting HR" else field.title
    val (start, end, marker) = rangeShares(r.range, r.recent)
    return ReadinessRow(title, r.recent?.let(field::format) ?: MISSING, start, end, marker, r.worse)
}

/** Room either side of a range bar's band and value, as a share of the distance between them. */
private const val RANGE_PAD = 0.6

/**
 * Where [range] and [value] sit on a range bar, as shares of it: the band's start and end and the value's marker. The bar
 * spans the band and the value with [RANGE_PAD] of their extent either side; no band and no marker without a range.
 */
fun rangeShares(
    range: NormalRange?,
    value: Double?,
): Triple<Float, Float, Float?> {
    if (range == null) return Triple(0f, 0f, null)
    val lo = min(range.low, value ?: range.low)
    val hi = max(range.high, value ?: range.high)
    val pad = (hi - lo).takeIf { it > 0 }?.let { it * RANGE_PAD } ?: max(abs(range.mean) * RANGE_PAD, 1.0)
    val from = lo - pad
    val span = hi + pad - from

    fun share(v: Double) = ((v - from) / span).toFloat()
    return Triple(share(range.low), share(range.high), value?.let(::share))
}
