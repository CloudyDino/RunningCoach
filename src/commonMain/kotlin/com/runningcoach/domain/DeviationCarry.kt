package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * Accepted deviations carried to a replacement folder, or dropped, with the index of each unchanged session.
 */
data class DeviationCarry(
    val carried: List<IndexedValue<AcceptedDeviation>>,
    val dropped: List<AcceptedDeviation>,
    val heldAt: Map<Long, Int> = emptyMap(),
)

/** Match live accepted deviations to unchanged sessions, claiming each replacement session at most once. */
internal fun carryDeviations(
    deviations: List<AcceptedDeviation>,
    sessions: Map<Long, Pair<PlanWorkout, LocalDate>>,
    revised: List<FolderWorkout>,
    keepsPlanCheck: (String) -> Boolean,
): DeviationCarry {
    val live = AcceptedDeviations.live(deviations, sessions.mapValues { it.value.second })
    val claimed = mutableMapOf<Long, Int?>()
    val taken = mutableSetOf<Int>()
    val held = { workoutId: Long ->
        claimed.getOrPut(workoutId) {
            val (workout, date) = sessions.getValue(workoutId)
            revised.indices
                .firstOrNull { i ->
                    val w = revised[i]
                    i !in taken &&
                        w.date == date &&
                        w.name == workout.name &&
                        w.description == workout.description.orEmpty()
                }?.also { taken += it }
        }
    }
    val carried = mutableListOf<IndexedValue<AcceptedDeviation>>()
    val dropped = mutableListOf<AcceptedDeviation>()
    val heldAt = mutableMapOf<Long, Int>()
    for (d in live) {
        if (Rule.namesPeakCheck(d.label) && !keepsPlanCheck(d.label)) {
            dropped += d
            continue
        }
        val indexes = d.involved.keys.associateWith(held)
        val index = indexes[d.workoutId]
        if (index == null || indexes.values.any { it == null }) {
            dropped += d
        } else {
            carried += IndexedValue(index, d)
            indexes.forEach { (id, i) -> heldAt[id] = checkNotNull(i) }
        }
    }
    return DeviationCarry(carried, dropped, heldAt)
}
