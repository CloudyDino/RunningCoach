package com.runningcoach.domain

import kotlin.math.abs

/** Classifies workout steps by their labels, intensity or pace without platform dependencies. */
internal object WorkoutZones {
    const val INJURY_CUT_LABEL = "injury cut"

    private val mainZoneOrder = listOf(Zone.I, Zone.R, Zone.T, Zone.SUB_T, Zone.M)
    private val labelledZones =
        mapOf(
            StepLabels.EASY to Zone.E,
            StepLabels.LONG to Zone.E,
            StepLabels.WARM_UP to Zone.E,
            StepLabels.COOL_DOWN to Zone.E,
            StepLabels.JOG to Zone.E,
            StepLabels.WALK to Zone.E,
            StepLabels.WALK_BACK to Zone.E,
            StepLabels.T to Zone.T,
            StepLabels.I to Zone.I,
            StepLabels.R to Zone.R,
            StepLabels.SUB_T to Zone.SUB_T,
        )

    fun isRaceLeaf(leaf: LeafStep): Boolean = leaf.label.orEmpty().contains(StepLabels.RACE, ignoreCase = true)

    fun isLabelled(leaf: LeafStep): Boolean = isRaceLeaf(leaf) || (fixedZone(leaf) ?: labelledZone(leaf)) != null

    fun isFullyLabelled(workouts: List<PlanWorkout>): Boolean =
        workouts.all { workout ->
            val leaves = workout.doc?.leaves().orEmpty()
            leaves.isNotEmpty() && leaves.all { isLabelled(it) && (it.durationSec != null || it.distanceM != null) }
        }

    fun labelledPaces(workouts: List<PlanWorkout>): Map<Zone, PaceBand> =
        workouts
            .flatMap { it.doc?.leaves().orEmpty() }
            .filter { fixedZone(it) == null }
            .mapNotNull { leaf -> leaf.pace?.let { pace -> labelledZone(leaf)?.let { it to pace } } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, paces) ->
                paces
                    .groupingBy { it }
                    .eachCount()
                    .maxBy { it.value }
                    .key
            }

    fun statedZone(leaf: LeafStep): Zone? = fixedZone(leaf) ?: labelledZone(leaf)

    fun leafZone(leaf: LeafStep): Zone = statedZone(leaf) ?: Zone.E

    fun mainZoneOf(zones: Set<Zone>): Zone = mainZoneOrder.firstOrNull { it in zones } ?: Zone.E

    fun leafZone(
        leaf: LeafStep,
        bands: MethodBands?,
    ): Zone {
        fixedZone(leaf)?.let { return it }
        val pace = leaf.pace
        if (bands == null || pace == null) return Zone.E
        return bands.byZone().minBy { (_, band) -> abs(band.midSecPerMi - pace.midSecPerMi) }.first
    }

    private fun labelledZone(leaf: LeafStep): Zone? =
        labelledZones.entries.firstOrNull { leaf.hasLabel(it.key) }?.value
            ?: Zone.E.takeIf {
                leaf.label
                    .orEmpty()
                    .trim()
                    .startsWith(INJURY_CUT_LABEL, ignoreCase = true)
            }

    private fun fixedZone(leaf: LeafStep): Zone? =
        if (leaf.intensity == StepIntensity.REST) Zone.REST else WorkoutEncodability.labelZone(leaf.label.orEmpty())
}
