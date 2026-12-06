package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.math.sqrt

/**
 * A wellness field readiness reads: its key in the intervals.icu wellness record, whether a lower value is better, and
 * [minSpread], the least half-width of its normal range in the field's unit (ms, bpm, seconds), about the noise of a
 * day's reading, so a steady baseline never narrows the range to a point. app default (no book source)
 */
enum class WellnessMetric(
    val key: String,
    val lowerIsBetter: Boolean,
    val minSpread: Double,
) {
    HRV("hrv", lowerIsBetter = false, minSpread = 3.0),
    RESTING_HR("restingHR", lowerIsBetter = true, minSpread = 2.0),
    SLEEP("sleepSecs", lowerIsBetter = false, minSpread = 20 * 60.0),
}

/** One wellness field's values by date, oldest first. */
data class WellnessSeries(
    val field: String,
    val points: List<Pair<LocalDate, Double>>,
)

/**
 * The athlete's normal range of a wellness field: its baseline [mean] less and plus one standard deviation, or the
 * field's [WellnessMetric.minSpread] when that is wider.
 */
data class NormalRange(
    val mean: Double,
    val low: Double,
    val high: Double,
)

/** Where a recent value sits against its [NormalRange]. */
enum class RangePosition { BELOW, WITHIN, ABOVE }

/**
 * One field's reading: the mean of its [recent] values, its normal [range], each null without enough values, and
 * where the first sits in the second ([position], null unless both are known).
 */
data class MetricReading(
    val metric: WellnessMetric,
    val recent: Double?,
    val range: NormalRange?,
) {
    val position: RangePosition?
        get() {
            val value = recent ?: return null
            val r = range ?: return null
            return when {
                value < r.low -> RangePosition.BELOW
                value > r.high -> RangePosition.ABOVE
                else -> RangePosition.WITHIN
            }
        }

    /** Whether the reading is outside its normal range on the worse side: HRV or sleep below it, resting HR above it. */
    val worse: Boolean
        get() = position == if (metric.lowerIsBetter) RangePosition.ABOVE else RangePosition.BELOW
}

/** The readiness verdict: ready to train as planned, take it easier, or not enough data to say. */
enum class ReadinessVerdict { READY, EASIER, UNKNOWN }

/** The [verdict] and the [readings] it is read from, one per [WellnessMetric], in its order. */
data class Readiness(
    val verdict: ReadinessVerdict,
    val readings: List<MetricReading>,
)

/**
 * Readiness to train from HRV, resting heart rate and sleep (DOMAIN.md, Wellness readiness). Each field's recent value
 * is the mean of the last [RECENT_DAYS] days, today included; its normal range is the mean of the [BASELINE_DAYS] days
 * before them, less and plus one sample standard deviation, at least the field's [WellnessMetric.minSpread]. app default
 * (no book source)
 */
object WellnessReadiness {
    /** Days, today included, whose mean is a field's recent value. */
    const val RECENT_DAYS = 7L

    /** Days before the recent ones whose mean and spread are a field's normal range. */
    const val BASELINE_DAYS = 28L

    /** Values a field needs in the recent days and in the baseline days to be judged. */
    const val MIN_RECENT_VALUES = 3
    const val MIN_BASELINE_VALUES = 14

    /** Fields that must be judged, none worse, for a READY verdict. */
    const val MIN_JUDGED = 2

    /**
     * Readiness on [today] from [series], intervals.icu's wellness fields by date: EASIER when any judged field is
     * outside its normal range on the worse side, else READY when at least [MIN_JUDGED] fields are judged, else UNKNOWN.
     * Values after [today] are ignored.
     */
    fun assess(
        series: List<WellnessSeries>,
        today: LocalDate,
    ): Readiness {
        val readings =
            WellnessMetric.entries.map { metric ->
                reading(metric, series.firstOrNull { it.field == metric.key }?.points.orEmpty(), today)
            }
        val judged = readings.filter { it.position != null }
        val verdict =
            when {
                judged.any { it.worse } -> ReadinessVerdict.EASIER
                judged.size >= MIN_JUDGED -> ReadinessVerdict.READY
                else -> ReadinessVerdict.UNKNOWN
            }
        return Readiness(verdict, readings)
    }

    /** [metric]'s reading on [today] from its dated [points]: each half null without its minimum number of values. */
    fun reading(
        metric: WellnessMetric,
        points: List<Pair<LocalDate, Double>>,
        today: LocalDate,
    ): MetricReading {
        val recentFrom = today.minus(RECENT_DAYS - 1, DateTimeUnit.DAY)
        val baselineFrom = recentFrom.minus(BASELINE_DAYS, DateTimeUnit.DAY)
        val recent = points.filter { (d, _) -> d in recentFrom..today }.map { it.second }
        val baseline = points.filter { (d, _) -> d >= baselineFrom && d < recentFrom }.map { it.second }
        return MetricReading(
            metric,
            recent.takeIf { it.size >= MIN_RECENT_VALUES }?.average(),
            baseline.takeIf { it.size >= MIN_BASELINE_VALUES }?.let { normalRange(it, metric.minSpread) },
        )
    }

    /** The mean of [values] less and plus their sample standard deviation, at least [minSpread]; [values] has at least two. */
    private fun normalRange(
        values: List<Double>,
        minSpread: Double,
    ): NormalRange {
        val mean = values.average()
        val sd = sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
        val spread = maxOf(sd, minSpread)
        return NormalRange(mean, mean - spread, mean + spread)
    }
}
