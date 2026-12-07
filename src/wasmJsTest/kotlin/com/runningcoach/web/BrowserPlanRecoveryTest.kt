package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.PlanReplacePath
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserPlanRecoveryTest {
    @Test
    fun recoveryKeepsPanelVisibleAndReportsTimeZoneFailure() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val path = PlanReplacePath()
                path.seed(this)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val writing = browserPlanWriting(BrowserCalendarSession(client, reads, store, now), databaseName)
                    val recovery = BrowserPlanRecovery(writing, store, COACH)
                    upstream.script(ANY_WRITE, behavior = Faults.landThenFail())
                    val failure =
                        assertIs<CreateResult.Failure>(
                            writing.writer.write(PlanReplacePath.folder(), CreateMode.CREATE_AND_APPLY, RUNNER, path.review(tab("A"))),
                        )
                    val id = assertNotNull(failure.pendingWriteId)
                    upstream.clearScripts()
                    upstream.edit { state -> state.withAthlete(state.athletes.getValue(RUNNER).copy(timezone = null)) }
                    recovery.refresh(COACH)
                    recovery.check(id, RUNNER)
                    assertEquals(COACH, recovery.state.value.athleteId)
                    assertEquals(
                        id,
                        recovery.state.value.pending
                            .single()
                            .id,
                    )
                    assertEquals("Set your time zone in intervals.icu before editing.", recovery.state.value.message)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun emptyStorageListsNoPendingWrites() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store)
                    val recovery = BrowserPlanRecovery(browserPlanWriting(session, databaseName), store, COACH)
                    recovery.refresh(RUNNER)
                    assertEquals(RUNNER, recovery.state.value.athleteId)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertEquals(null, recovery.state.value.message)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun pendingPlanCanBeCheckedAndAbandonedWithoutResending() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val path = PlanReplacePath()
                path.seed(this)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val writing = browserPlanWriting(BrowserCalendarSession(client, reads, store, now), databaseName)
                    val recovery = BrowserPlanRecovery(writing, store, COACH)
                    upstream.script(ANY_WRITE, behavior = Faults.serverError(500))
                    val failure =
                        assertIs<CreateResult.Failure>(
                            writing.writer.write(PlanReplacePath.folder(), CreateMode.CREATE_AND_APPLY, RUNNER, path.review(tab("A"))),
                        )
                    val id = assertNotNull(failure.pendingWriteId)
                    val sent = upstream.writes().size

                    recovery.refresh(COACH)
                    assertEquals(
                        id,
                        recovery.state.value.pending
                            .single()
                            .id,
                    )
                    recovery.check(id, COACH, retry = true)
                    assertEquals(sent, upstream.writes().size)
                    assertEquals(
                        id,
                        recovery.state.value.pending
                            .single()
                            .id,
                    )
                    recovery.refresh(RUNNER)
                    assertEquals(
                        id,
                        recovery.state.value.pending
                            .single()
                            .id,
                    )
                    recovery.check(id, RUNNER)
                    assertIs<CreateResult.Failure>(recovery.state.value.result)
                    assertEquals(sent, upstream.writes().size)
                    recovery.abandon(id, RUNNER)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertEquals(sent, upstream.writes().size)
                    assertNotNull(recovery.state.value.message)
                } finally {
                    client.close()
                }

                @Test
                fun explicitRetryOnlyResumesTheSelectedAthletesPendingWrite() =
                    runHarnessTest {
                        initializeTimeZones()
                        withWriteHarness {
                            val path = PlanReplacePath()
                            path.seed(this)
                            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                            try {
                                val now = { Instant.parse("2026-12-07T18:00:00Z") }
                                val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                                reads.select(RUNNER)
                                val store = BrowserPreferencesStore(databaseName)
                                val writing = browserPlanWriting(BrowserCalendarSession(client, reads, store, now), databaseName)
                                val recovery = BrowserPlanRecovery(writing, store, COACH)
                                upstream.script(ANY_WRITE, behavior = Faults.serverError(500))
                                val failure =
                                    assertIs<CreateResult.Failure>(
                                        writing.writer.write(
                                            PlanReplacePath.folder(),
                                            CreateMode.CREATE_AND_APPLY,
                                            RUNNER,
                                            path.review(tab("A")),
                                        ),
                                    )
                                val id = assertNotNull(failure.pendingWriteId)
                                upstream.clearScripts()
                                val sent = upstream.writes().size
                                recovery.check(id, COACH, retry = true)
                                assertEquals(sent, upstream.writes().size)
                                assertEquals(COACH, recovery.state.value.athleteId)
                                assertTrue(
                                    recovery.state.value.pending
                                        .isEmpty(),
                                )

                                recovery.refresh(RUNNER)
                                assertEquals(
                                    id,
                                    recovery.state.value.pending
                                        .single()
                                        .id,
                                )
                                recovery.check(id, RUNNER, retry = true)
                                assertIs<CreateResult.Success>(recovery.state.value.result)
                                assertTrue(
                                    recovery.state.value.pending
                                        .isEmpty(),
                                )
                                assertTrue(upstream.writes().size > sent)
                            } finally {
                                client.close()
                            }
                        }
                    }
            }
        }
}
