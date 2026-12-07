package com.runningcoach.ui

import com.runningcoach.app.DtoMapping
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.ZonePoint
import com.runningcoach.ui.GeneratorTestbed.Companion.EASY_SEC_PER_MILE
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A Race plan for a runner with no race or hard effort, its paces estimated from the easy runs (QA-1). */
class EstimatedAnchorTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    @Test
    fun `QA-1 with no race or hard effort a Race plan builds from paces estimated from the easy runs, marked as such`() =
        runTest {
            // 8 weeks of 5 mi easy runs at 9:00/mi, no race.
            bed.athlete(OWNER, race = false)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val state = holder.state.value
            val anchor = assertNotNull(state.selectedAnchor)
            assertEquals(AnchorSource.EASY_RUNS, anchor.source)
            assertEquals(EASY_SEC_PER_MILE, assertNotNull(state.typicalEasyPace), 1.0)
            val checklist = previewChecklist(state) { "5K" }.single { it.label == "Fitness anchor" }
            assertEquals("estimated from your easy runs", checklist.value)
            val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertTrue(plan.spec.anchorEstimated)
            // The runner's own easy pace opens the plan's easy band.
            assertEquals(EASY_SEC_PER_MILE, plan.bands.e.fastSecPerMi, 1.0)
            assertEquals("", state.goalTime, "no time to race for from an estimate")
            assertTrue(DtoMapping.planRecord(plan, 1L, OWNER, OWNER).pacesEstimated)
            session.close()
        }

    @Test
    fun `QA-1 a race result entered replaces the estimate`() =
        runTest {
            bed.athlete(OWNER, race = false)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val estimate = assertNotNull(holder.state.value.selectedAnchor)

            holder.addManualRace(bed.today.minusDays(3).toKotlinLocalDate(), FIVE_K_M, Vdot.raceTimeSec(45.0, FIVE_K_M)).join()

            val anchor = assertNotNull(holder.state.value.selectedAnchor)
            assertEquals(AnchorSource.MANUAL, anchor.source)
            assertTrue(AnchorSelector.anchorVdot(anchor) > AnchorSelector.anchorVdot(estimate))
            assertEquals(EASY_SEC_PER_MILE, Vdot.paceSecPerMi(AnchorSelector.anchorVdot(estimate), ZonePoint.E_FAST), 1.0)
            session.close()
        }
}
