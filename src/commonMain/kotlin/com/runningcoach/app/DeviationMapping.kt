package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AcceptedDeviation
import kotlinx.datetime.LocalDate

/** Maps stored acknowledgements; legacy malformed entries are excluded, never partially applied. */
internal object DeviationMapping {
    fun acceptedDeviations(record: PlanRecord): List<AcceptedDeviation> =
        record.acceptedDeviations.mapNotNull { r ->
            val date = runCatching { LocalDate.parse(r.date) }.getOrNull() ?: return@mapNotNull null
            val monday = r.weekMonday?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: return@mapNotNull null }
            val targets =
                r.targets.mapValues { (_, d) ->
                    runCatching { LocalDate.parse(d) }.getOrNull()
                        ?: return@mapNotNull null
                }
            AcceptedDeviation(r.workoutId, date, r.label, monday, r.reason, targets)
        }

    fun acceptedDeviationRecord(deviation: AcceptedDeviation): AcceptedDeviationRecord =
        AcceptedDeviationRecord(
            deviation.workoutId,
            deviation.date.toString(),
            deviation.label,
            deviation.weekMonday?.toString(),
            deviation.reason,
            deviation.targets.mapValues { it.value.toString() },
        )
}
