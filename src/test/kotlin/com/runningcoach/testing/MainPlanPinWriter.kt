package com.runningcoach.testing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Writes [PlanGrid.FINGERPRINTS], the pins MainPlanEqualityTest compares this branch's plans with. Run only by
 * `scripts/pin-main-plans.sh`, which copies this file and [PlanGrid] into a checkout of main (b131b522) and runs it
 * there with RC_WRITE_MAIN_PINS=1, so the pins always come from main's code, never this branch's.
 */
class MainPlanPinWriter {
    @Test
    @EnabledIfEnvironmentVariable(named = "RC_WRITE_MAIN_PINS", matches = "1")
    fun `write main's plan pins`() {
        val lines = PlanGrid.cases.map { PlanGrid.pinnedLine(it, PlanGrid.outcome(it)) }
        RepoFiles.file(PlanGrid.FINGERPRINTS).writeText(
            "# Generated from b131b522 by scripts/pin-main-plans.sh: key|fingerprint|peak|longest run|sub-minimum Starter T|" +
                "longest run of any kind|T days|shape|rest|each T day|each week|each T session\n" +
                lines.joinToString("\n") + "\n",
        )
    }
}
