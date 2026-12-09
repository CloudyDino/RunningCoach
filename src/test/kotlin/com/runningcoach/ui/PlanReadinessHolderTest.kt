package com.runningcoach.ui

import com.runningcoach.domain.CHECKING_LINE
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatDecimal
import com.runningcoach.testing.respondJson
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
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

    @Test
    fun `a load an edit starts keeps the note checking, never on the plan before it, until its preview is judged`() =
        runTest {
            // The first calendar read answers at once; the read again an edit starts waits until the test releases it.
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                if (request.url.parameters["category"] == null && reads++ > 0) {
                    reading.complete(Unit)
                    release.await()
                }
                respondJson("[]")
            }
            bed.athlete(OWNER, skipEvents = true)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder, TEN_K_M)
            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)

            // A race past the calendar the load read reads it again (SPEC AC 24): the load starts with the edit.
            holder.setStartDate(bed.start.plusWeeks(3).toKotlinLocalDate())
            holder.setRaceDate(
                bed.start
                    .plusWeeks(31)
                    .plusDays(5)
                    .toKotlinLocalDate(),
            )
            reading.await()
            assertTrue(holder.state.value.loading, "the read again is in flight")
            assertEquals(PlanReadinessState.Pending, holder.state.value.planReadiness)
            assertEquals(CHECKING_LINE, lines(holder.state.value).first())

            // An edit while the load reads keeps checking: the load schedules the preview.
            holder.setCeilingIn("50", 1609.344)
            assertEquals(PlanReadinessState.Pending, holder.state.value.planReadiness)
            assertEquals(CHECKING_LINE, lines(holder.state.value).first())

            release.complete(Unit)
            holder.state.first { !it.loading }
            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)
            session.close()
        }

    @Test
    fun `an athlete switch shows no line of the previous athlete's plan while the new one loads`() =
        runTest {
            bed.athlete(OWNER)
            bed.athlete(COACHED)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder, TEN_K_M)
            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)

            val held = bed.holdEvents(COACHED, "[]")
            session.select(COACHED)
            held.reading.await()
            assertNull(holder.state.value.readinessNote)
            assertTrue(holder.state.value.planReadiness !is PlanReadinessState.Assessed)

            held.release.complete(Unit)
            holder.state.first { !it.loading }
            bed.fillRace(holder, TEN_K_M)
            assertEquals(PlanReadinessState.Pending, holder.state.value.planReadiness)
            waitForPreview()
            assertIs<PlanReadinessState.Assessed>(holder.state.value.planReadiness)
            session.close()
        }
}
