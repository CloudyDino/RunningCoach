package com.runningcoach.domain

internal const val NEW_TERRITORY_CAP_FACTOR = 1.5

internal fun newTerritoryCap(
    peakWeek: Double,
    currentVolume: Double,
): Double = maxOf(peakWeek * NEW_TERRITORY_CAP_FACTOR, currentVolume)

/** The first full week that rises before an above-peak level has been held long enough. */
internal fun shortNewTerritoryHoldWeek(
    levels: List<Double>,
    buildWeeks: Int,
    ceiling: Double,
    peakWeek: Double,
    tolerance: Double,
): Int? {
    val targets = levels.take(buildWeeks).map { minOf(it, ceiling) }
    var held = 1
    for (w in 1 until targets.size) {
        if (targets[w] <= targets[w - 1] + tolerance) {
            held++
            continue
        }
        if (targets[w - 1] > peakWeek && held < ProgressionRule.BUILD_HOLD_WEEKS) return w + 1
        held = 1
    }
    return null
}
