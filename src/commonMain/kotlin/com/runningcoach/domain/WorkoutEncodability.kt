package com.runningcoach.domain

internal object WorkoutEncodability {
    fun isFullyEncodable(doc: WorkoutDoc?): Boolean {
        val leaves = doc?.leaves().orEmpty()
        return leaves.isNotEmpty() &&
            leaves.all {
                (it.durationSec != null || (it.distanceM != null && it.distanceUnit != null)) &&
                    (it.pace != null || (it.durationSec != null && mayOmitPace(it)))
            }
    }

    fun mayOmitPace(leaf: LeafStep): Boolean = labelZone(leaf.label.orEmpty()) != null

    fun labelZone(label: String): Zone? =
        when {
            label.contains(StepLabels.STRIDE, ignoreCase = true) -> Zone.STRIDE
            label.contains("hill", ignoreCase = true) -> Zone.HILL
            else -> null
        }
}
