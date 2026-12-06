package com.runningcoach.domain

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * A completed activity as the domain sees it. [elapsedTimeSec] includes stopped time and is the anchor's time
 * base, because recovery intervals only carry elapsed time; [movingTimeSec] excludes stops and is what volume uses.
 */
data class RunActivity(
    val id: String,
    val startDateLocal: LocalDateTime,
    val type: String?,
    val distanceM: Double?,
    val movingTimeSec: Int?,
    val elapsedTimeSec: Int?,
    val race: Boolean,
    val pairedEventId: Long?,
    val intervals: List<ActivityInterval> = emptyList(),
    val name: String? = null,
    val averageHeartrate: Double? = null,
)

/** The run's average moving pace in seconds per mile, or null without a positive distance and a moving time. */
val RunActivity.paceSecPerMi: Double?
    get() {
        val distance = distanceM?.takeIf { it > 0 } ?: return null
        val time = movingTimeSec ?: return null
        return time / (distance / METERS_PER_MILE)
    }

/** One interval intervals.icu detected inside an activity; [type] is e.g. `WORK` or `RECOVERY`; [elapsedTimeSec] includes stops. */
data class ActivityInterval(
    val type: String,
    val elapsedTimeSec: Int,
    val distanceM: Double,
)

/** A race result the user entered by hand. */
data class ManualRaceResult(
    val date: LocalDate,
    val distanceM: Double,
    val timeSec: Double,
)

/** One day of wellness data; [values] holds only the numeric fields present that day. */
data class WellnessRecord(
    val date: LocalDate,
    val values: Map<String, Double>,
)
