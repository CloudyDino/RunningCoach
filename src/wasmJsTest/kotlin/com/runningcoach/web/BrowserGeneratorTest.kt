package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.PlanReplacePath
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.AppGeneratorSession
import com.runningcoach.ui.SharedGeneratorHolder
import com.runningcoach.ui.Units
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class BrowserGeneratorTest {
    @Test
    fun createsPreviewedPlanAfterHistoryConfirmation() =
        runHarnessTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserSession(client, reads, store, now)
                    val setup = BrowserGeneratorSetup(session, store, BrowserPlanHistory(session, store))
                    setup.refresh(RUNNER)
                    setup.confirm(RUNNER, MethodId.DANIELS)
                    assertTrue(setup.state.value.ready, "Browser history not ready: ${setup.state.value}")
                    val holder =
                        SharedGeneratorHolder(
                            AppGeneratorSession(session, { "Load failed" }, {}),
                            browserPlanWriting(session, databaseName).writer,
                            scope,
                            Dispatchers.Default,
                        )
                    holder.setUnits(Units.KILOMETRES)
                    holder.load().join()
                    holder.setName("Browser test plan")
                    holder.setRaceDate(LocalDate(2027, 3, 6))
                    holder.setCeilingIn("100000", 1.0).join()
                    withTimeout(10.seconds) { holder.state.first { it.preview != null } }
                    val preview = assertNotNull(holder.state.value.preview)
                    assertEquals(DistanceUnit.KM, preview.spec.distanceUnit)
                    assertTrue(preview.workouts.any { it.description.contains("km") })
                    assertTrue(upstream.writes().isEmpty(), "Preview unexpectedly wrote")
                    holder.createOnly().join()
                    val created = assertIs<CreateResult.Success>(holder.state.value.result)
                    val folder =
                        upstream.state.folders
                            .getValue(COACH)
                            .getValue(created.folderId)
                    val details = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(folder.description, COACH, RUNNER, folder.id))
                    assertEquals("KM", details.record.distanceUnit)
                    assertTrue(upstream.state.workoutsOf(COACH, folder.id).any { it.description.orEmpty().contains("km") })
                    assertTrue(upstream.writes().isNotEmpty(), "Create-only sent no writes")
                    assertTrue(browserPlanWriting(session, databaseName).pending(RUNNER).isEmpty(), "Create-only left a pending write")
                    val previousWrites = upstream.writes().size
                    holder.setName("Browser replacement plan")
                    withTimeout(10.seconds) { holder.state.first { it.preview?.spec?.name == "Browser replacement plan" } }
                    val replacementStart = assertNotNull(holder.state.value.preview).spec.startDate
                    val eligible = PlanReplacePath.replacedEvents(upstream.state, replacementStart).toSet()
                    val kept =
                        upstream.state.eventsOf(RUNNER).filter {
                            it.planFolderId == PLAN_FOLDER &&
                                it.startDateLocal.take(10) >= "$TODAY" &&
                                it.startDateLocal.take(10) < "$replacementStart"
                        }
                    assertEquals(listOf(6_004L, 6_005L), kept.map { it.id })
                    holder.createAndApply().join()
                    assertNotNull(holder.state.value.replacePrompt)
                    assertTrue(upstream.writes().size == previousWrites, "Replacement wrote before confirmation")
                    holder.setName("Changed after review")
                    holder.confirmReplace().join()
                    assertEquals(previousWrites, upstream.writes().size, "A stale review must not write")
                    withTimeout(10.seconds) { holder.state.first { it.preview?.spec?.name == "Changed after review" } }
                    holder.createAndApply().join()
                    assertNotNull(holder.state.value.replacePrompt)
                    holder.confirmReplace().join()
                    assertIs<CreateResult.Success>(holder.state.value.result)
                    assertTrue(upstream.writes().size > previousWrites, "Replacement sent no writes")
                    val deleted =
                        upstream
                            .writes()
                            .drop(
                                previousWrites,
                            ).filter { it.method == "DELETE" }
                            .map { it.path.substringAfterLast('/').toLong() }
                            .toSet()
                    assertEquals(eligible, deleted)
                    assertTrue(kept.all { preserved -> upstream.state.eventsOf(RUNNER).any { it.id == preserved.id } })
                    assertTrue(browserPlanWriting(session, databaseName).pending(RUNNER).isEmpty(), "Replacement left a pending write")

                    holder.setName("Browser recovery plan")
                    withTimeout(10.seconds) { holder.state.first { it.preview?.spec?.name == "Browser recovery plan" } }
                    upstream.script(ANY_WRITE, behavior = Faults.landThenDisconnect())
                    holder.createOnly().join()
                    val failure = assertIs<CreateResult.Failure>(holder.state.value.result)
                    val pendingId = assertNotNull(failure.pendingWriteId)
                    upstream.clearScripts()
                    val recovery = BrowserPlanRecovery(browserPlanWriting(session, databaseName), store, COACH)
                    recovery.refresh(RUNNER)
                    assertEquals(
                        pendingId,
                        recovery.state.value.pending
                            .single()
                            .id,
                    )
                    recovery.check(pendingId, RUNNER)
                    assertIs<CreateResult.Success>(recovery.state.value.result)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertEquals(
                        1,
                        upstream.state.folders
                            .getValue(COACH)
                            .values
                            .count { it.name == "Browser recovery plan" },
                    )
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }
}
