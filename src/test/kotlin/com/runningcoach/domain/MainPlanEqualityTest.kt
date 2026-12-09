package com.runningcoach.domain

import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every plan of [PlanGrid] against the plan main (b131b522) generated for it, pinned in [PlanGrid.FINGERPRINTS] before
 * any change on this branch: only the race-readiness and Daniels-band decisions may change a plan. Every Singles plan is
 * main's. A Daniels plan may differ only when main's peaked in or near the Upper band (40+ mi), held a T session the
 * Starter band drops, or fell short of its race's needs and now holds its levels 3 weeks; every other Daniels plan,
 * those that already met their race's needs under 40 mi included, is byte-for-byte main's. Set
 * REGENERATE_MAIN_FINGERPRINTS=1 only on main's code to write the file again.
 */
class MainPlanEqualityTest {
    private val nearUpper = DanielsBands.UPPER_FROM_M - ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

    @Test
    fun `only the listed decisions change a grid plan`() {
        if (System.getenv("REGENERATE_MAIN_FINGERPRINTS") == "1") {
            val lines = PlanGrid.cases.map { PlanGrid.pinnedLine(it, PlanGrid.outcome(it)) }
            RepoFiles.file(PlanGrid.FINGERPRINTS).writeText(
                "# Generated from b131b522: key|fingerprint|peak|longest run|sub-minimum Starter T session\n" +
                    lines.joinToString("\n") + "\n",
            )
            return
        }
        val pinned = PlanGrid.readPinned()
        assertEquals(PlanGrid.cases.map { it.key }.toSet(), pinned.keys, "grid and pinned keys")
        val unexplained = mutableListOf<String>()
        var mustEqual = 0
        val metAndEqual = mutableMapOf<Pair<MethodId, Double>, Int>()
        PlanGrid.cases.forEach { case ->
            val main = pinned.getValue(case.key)
            val outcome = PlanGrid.outcome(case)
            val same = PlanGrid.fingerprint(outcome) == main.fingerprint
            val plan = (outcome as? PlanGrid.Outcome.Plan)?.plan
            val needs = RacePlanFit.needs(case.distanceM)
            // A time plan's needs at the middle of its E band, as RacePlanFit converts them.
            val perMetre =
                if (case.method.volumeUnit ==
                    VolumeUnit.TIME_SEC
                ) {
                    case.method
                        .bands(case.vdot)
                        .e.midSecPerMi / METERS_PER_MILE
                } else {
                    1.0
                }
            val metOnMain =
                main.peak != null &&
                    main.longest != null &&
                    main.peak >= needs.peakWeekM * perMetre &&
                    main.longest >= needs.longRunM * perMetre
            val reasons =
                if (case.method.id == MethodId.SINGLES) {
                    emptyList()
                } else {
                    listOfNotNull(
                        "upper".takeIf { (main.peak ?: 0.0) >= nearUpper },
                        "starter".takeIf { main.subMinimumT },
                        "hold".takeIf { !metOnMain && plan?.spec?.buildHoldWeeks == ProgressionRule.SHORT_BUILD_HOLD_WEEKS },
                    )
                }
            if (reasons.isEmpty()) {
                mustEqual++
                if (!same) unexplained += case.key
                if (same && metOnMain) {
                    metAndEqual.merge(case.method.id to case.distanceM, 1, Int::plus)
                }
            }
        }
        assertEquals(emptyList(), unexplained, "plans that differ from main with no listed decision to change them")
        // The plans held equal include ones that already met their needs, for every distance of each method; a Daniels
        // marathon plan that meets its 40 mi peak is in the Upper band, which may change it.
        listOf(MethodId.DANIELS, MethodId.SINGLES).forEach { method ->
            val distances = PlanGrid.cases.map { it.distanceM }.distinct()
            distances.filterNot { method == MethodId.DANIELS && it == MARATHON_M }.forEach { distance ->
                assertTrue((metAndEqual[method to distance] ?: 0) >= 5, "$method ${distance}m: ${metAndEqual[method to distance]}")
            }
        }
        assertTrue(mustEqual > PlanGrid.cases.size / 2, "plans held equal: $mustEqual of ${PlanGrid.cases.size}")
    }
}
