package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** One day of wellness data; [values] holds only the numeric fields present that day. */
data class WellnessRecord(
    val date: LocalDate,
    val values: Map<String, Double>,
)

/** One wellness field's values by date, oldest first. */
data class WellnessSeries(
    val field: String,
    val points: List<Pair<LocalDate, Double>>,
)

/** One series per field present in any of [records], sorted by field name (AC 3). */
fun wellnessSeries(records: List<WellnessRecord>): List<WellnessSeries> {
    val sorted = records.sortedBy { it.date }
    return sorted
        .flatMap { it.values.keys }
        .distinct()
        .sorted()
        .map { field -> WellnessSeries(field, sorted.mapNotNull { r -> r.values[field]?.let { r.date to it } }) }
}
