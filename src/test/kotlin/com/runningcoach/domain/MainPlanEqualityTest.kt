package com.runningcoach.domain

import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Every plan of [PlanGrid] against the plan main (b131b522) generated for it, pinned in [PlanGrid.FINGERPRINTS] before
 * any change on this branch. Set REGENERATE_MAIN_FINGERPRINTS=1 only on main's code to write the file again.
 */
class MainPlanEqualityTest {
    @Test
    fun `every grid plan is the plan main generated`() {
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
        val changed =
            PlanGrid.cases.mapNotNull { case ->
                val fp = PlanGrid.fingerprint(PlanGrid.outcome(case))
                case.key.takeIf { fp != pinned.getValue(case.key).fingerprint }
            }
        assertEquals(emptyList(), changed, "plans that differ from main")
    }
}
