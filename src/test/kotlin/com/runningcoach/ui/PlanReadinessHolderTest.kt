package com.runningcoach.ui

import com.runningcoach.domain.CHECKING_LINE
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatDecimal
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The readiness note while the plan builder's preview is coming, built, or kept from building by an invalid form. */
class PlanReadinessHolderTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    private fun lines(state: GeneratorState): List<String> =
        assertNotNull(state.readinessNote)
            .lines({ _, v -> formatDecimal(v) }, { _, v -> formatDecimal(v) }, { "race" }, state.planReadiness)
            .map { it.text }

    @Test
    fun `the note checks only while a preview is coming, judges the plan once built, and never checks an invalid form`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            bed.fillRace(holder, TEN_K_M)
            assertEquals(PlanReadinessState.Pending, holder.state.value.planReadiness)
            assertEquals(CHECKING_LINE, lines(holder.state.value).first())

            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)
            assertTrue(CHECKING_LINE !in lines(holder.state.value))

            // A ceiling that does not read: no preview is coming, so the note does not wait for one.
            holder.setCeilingIn("fast", 1.0)
            assertNull(holder.state.value.planReadiness)
            waitForPreview()
            assertNull(holder.state.value.planReadiness)
            assertTrue(CHECKING_LINE !in lines(holder.state.value))

            holder.setCeilingIn("60", 1609.344)
            assertEquals(PlanReadinessState.Pending, holder.state.value.planReadiness)
            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)
            session.close()
        }
}
