package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.Availability
import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrowserAvailabilityServiceTest {
    private val fields =
        SpanFields(
            AvailabilityCategory.HOLIDAY,
            LocalDate(2027, 1, 15),
            LocalDate(2027, 1, 17),
            Availability.UNAVAILABLE,
            null,
            "Synthetic holiday",
            null,
        )

    @Test
    fun updateResponseForAnotherEventDoesNotClearRecovery() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                val journal = BrowserWriteJournal(databaseName, COACH)
                val changes = BrowserSpanChangeRecovery(journal)
                val service = AvailabilityService(session(client), BrowserSpanCreateRecovery(journal), changes)
                try {
                    val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0, "intent-1"))
                    upstream.script(
                        method = "PUT",
                        behavior = Faults.rewriteJson { JsonObject(it.jsonObject + ("id" to JsonPrimitive(saved.span.eventId + 1))) },
                    )
                    assertIs<SpanWriteResult.Unconfirmed>(service.update(saved.span, fields.copy(note = "Changed"), RUNNER, 0))
                    assertEquals(saved.span, changes.pending(RUNNER).single().shown)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun createReadsBackAndDoesNotDuplicateAnExistingEntry() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val session = session(client)
                    val service = AvailabilityService(session, null)
                    val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0))
                    assertEquals(fields.first, saved.span.first)
                    assertEquals(fields.last, saved.span.last)
                    assertEquals(SpanWriteResult.AlreadyThere, service.create(fields, RUNNER, 0))
                    assertEquals(1, upstream.landedWrites().size)
                    assertEquals(listOf("GET", "POST", "GET", "GET"), upstream.requests.map { it.method })
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun staleSelectionAndAnotherTabsLockPreventWrites() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val session = session(client)
                    val service = AvailabilityService(session, null)
                    assertIs<SpanWriteResult.NotWritable>(service.create(fields, RUNNER, 1))
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val anotherTab = BrowserWriteCoordinator(COACH)
                    val held =
                        async {
                            anotherTab.runOrBusy(RUNNER, false) {
                                entered.complete(Unit)
                                release.await()
                                true
                            }
                        }
                    try {
                        entered.await()
                        assertEquals(SpanWriteResult.Busy, service.create(fields, RUNNER, 0))
                    } finally {
                        release.complete(Unit)
                        assertTrue(held.await())
                    }
                    assertTrue(upstream.requests.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun rejectedResponseAfterACommittedCreateIsUnconfirmed() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.script(method = "POST", route = "/athlete/$RUNNER/events", behavior = Faults.landThenFail(422))
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val result =
                        assertIs<SpanWriteResult.Unconfirmed>(AvailabilityService(session(client), null).create(fields, RUNNER, 0))
                    assertTrue(result.message.contains("uncertain outcome"))
                    assertEquals(1, upstream.landedWrites().size)
                    assertEquals(listOf("GET", "POST"), upstream.requests.map { it.method })
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun browserServiceFailsClosedWithoutRecoveryConfiguration() =
        runHarnessTest {
            installFakeLocksIfNeeded()
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val result = AvailabilityService(session(client)).create(fields, RUNNER, 0, "intent-1")
                    assertIs<SpanWriteResult.NotWritable>(result)
                    assertTrue(upstream.requests.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun browserEditsAndDeletesFailClosedUntilTheirRecoveryIsWired() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val service = AvailabilityService(session(client), BrowserSpanCreateRecovery(BrowserWriteJournal(databaseName, COACH)))
                    try {
                        val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0, "intent-1"))
                        val before = upstream.requests.size
                        assertIs<SpanWriteResult.NotWritable>(service.update(saved.span, fields.copy(note = "Changed"), RUNNER, 0))
                        assertIs<SpanWriteResult.NotWritable>(service.remove(saved.span, RUNNER, 0))
                        assertEquals(before, upstream.requests.size)
                    } finally {
                        client.close()
                    }
                }
            }
        }

    @Test
    fun ambiguousUpdateAndDeleteResponsesAreNotReportedAsDefiniteFailures() =
        runHarnessTest {
            for (method in listOf("PUT", "DELETE")) {
                val upstream = SyntheticIntervals.upstream()
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val service = AvailabilityService(session(client), null, null)
                    try {
                        val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0))
                        upstream.script(method = method, behavior = Faults.landThenFail(422))
                        val result =
                            if (method == "PUT") {
                                service.update(saved.span, fields.copy(note = "Changed"), RUNNER, 0)
                            } else {
                                service.remove(saved.span, RUNNER, 0)
                            }
                        assertIs<SpanWriteResult.Unconfirmed>(result)
                        assertEquals(1, upstream.requests.count { it.method == method })
                    } finally {
                        client.close()
                    }
                }
            }
        }

    @Test
    fun cancelledEditsAndDeletesBlockOnlyTheirTargetUntilExplicitReconciliation() =
        runHarnessTest {
            for (method in listOf("PUT", "DELETE")) {
                withWriteHarness {
                    seedPreferences(AppPreferences(ownerAthleteId = COACH))
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    upstream.serveFetchWithClientEngine { engine ->
                        val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                        val journal = BrowserWriteJournal(databaseName, COACH)
                        val creates = BrowserSpanCreateRecovery(journal)
                        val changes = BrowserSpanChangeRecovery(journal)
                        val service = AvailabilityService(session(client), creates, changes)
                        try {
                            val saved = assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0, "intent-1"))
                            val changed = fields.copy(note = "Changed synthetic note")
                            upstream.script(method = method, behavior = Faults.pause(entered, release))
                            val request =
                                async {
                                    if (method == "PUT") {
                                        service.update(saved.span, changed, RUNNER, 0)
                                    } else {
                                        service.remove(saved.span, RUNNER, 0)
                                    }
                                }
                            entered.await()
                            request.cancel()
                            assertFailsWith<CancellationException> { request.await() }
                            val afterReload = BrowserSpanChangeRecovery(BrowserWriteJournal(databaseName, COACH))
                            assertEquals(saved.span, afterReload.pending(RUNNER).single().shown)

                            var retry: SpanWriteResult = SpanWriteResult.Busy
                            assertTrue(
                                eventually {
                                    retry = service.remove(saved.span, RUNNER, 0)
                                    retry != SpanWriteResult.Busy
                                },
                            )
                            assertIs<SpanWriteResult.Unconfirmed>(retry)
                            assertEquals(1, upstream.requests.count { it.method == method })
                            val writesBefore = upstream.writes().size
                            assertIs<SpanWriteResult.NotWritable>(
                                service.create(fields.copy(name = "Different synthetic entry"), RUNNER, 0, "intent-3"),
                            )
                            assertEquals(writesBefore, upstream.writes().size)
                            val other = fields.copy(first = LocalDate(2027, 2, 1), last = LocalDate(2027, 2, 2))
                            assertIs<SpanWriteResult.Saved>(service.create(other, RUNNER, 0, "intent-2"))

                            release.complete(Unit)
                            assertTrue(eventually { upstream.landedWrites().size == 3 })
                            assertEquals(1, changes.pending(RUNNER).size)
                            val reconciled = service.confirmCheckedChange(RUNNER, saved.span.eventId, 0)
                            if (method == "PUT") {
                                assertIs<SpanWriteResult.Saved>(reconciled)
                            } else {
                                assertEquals(SpanWriteResult.Removed, reconciled)
                            }
                            assertTrue(changes.pending(RUNNER).isEmpty())
                            assertEquals(1, upstream.requests.count { it.method == method })
                        } finally {
                            release.complete(Unit)
                            client.close()
                        }
                    }
                }
            }
        }

    @Test
    fun selectionChangingWhileTheIntentIsPersistedStopsTheWrite() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val creates = BrowserSpanCreateRecovery(journal)
                    val changes = BrowserSpanChangeRecovery(journal)
                    val selected = MutableStateFlow(RUNNER)
                    var epoch = 0L
                    val session =
                        object : SelectedAthleteSession {
                            override val client = client
                            override val selectedAthleteId = selected
                            override val selectionEpoch: Long get() = epoch
                            override val writes: WriteAccess = BrowserWriteCoordinator(COACH)
                        }
                    try {
                        val baselineService = AvailabilityService(session, creates, changes)
                        val baseline = assertIs<SpanWriteResult.Saved>(baselineService.create(fields, RUNNER, 0, "first"))
                        val switchOnCreate =
                            object : SpanCreateRecovery by creates {
                                override suspend fun begin(
                                    athleteId: String,
                                    intentId: String,
                                    fields: SpanFields,
                                ): PendingSpanCreate? =
                                    creates.begin(athleteId, intentId, fields).also {
                                        selected.value = COACH
                                        epoch++
                                    }
                            }
                        val other = fields.copy(first = LocalDate(2027, 2, 1), last = LocalDate(2027, 2, 2))
                        assertIs<SpanWriteResult.NotWritable>(
                            AvailabilityService(session, switchOnCreate, changes).create(other, RUNNER, 0, "second"),
                        )
                        assertEquals(1, upstream.writes().size)
                        assertTrue(journal.pending().isEmpty())

                        selected.value = RUNNER
                        epoch++
                        val switchOnChange =
                            object : SpanChangeRecovery by changes {
                                override suspend fun begin(
                                    athleteId: String,
                                    shown: com.runningcoach.domain.CalendarSpan,
                                    fields: SpanFields?,
                                ): PendingSpanChange? =
                                    changes.begin(athleteId, shown, fields).also {
                                        selected.value = COACH
                                        epoch++
                                    }
                            }
                        assertIs<SpanWriteResult.NotWritable>(
                            AvailabilityService(session, creates, switchOnChange).update(baseline.span, fields, RUNNER, epoch),
                        )
                        assertEquals(1, upstream.writes().size)
                        assertTrue(journal.pending().isEmpty())
                    } finally {
                        client.close()
                    }
                }
            }
        }

    @Test
    fun cancelledCreateBlocksItsTargetButNotAnUnrelatedWriteAndReconcilesByIdentity() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(method = "POST", route = "/athlete/$RUNNER/events", behavior = Faults.pause(entered, release))
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val recovery = BrowserSpanCreateRecovery(BrowserWriteJournal(databaseName, COACH))
                    val service = AvailabilityService(session(client), recovery)
                    try {
                        val request = async { service.create(fields, RUNNER, 0, "intent-1") }
                        entered.await()
                        request.cancel()
                        assertFailsWith<CancellationException> { request.await() }
                        val afterReload = BrowserSpanCreateRecovery(BrowserWriteJournal(databaseName, COACH))
                        assertEquals(fields, afterReload.pending(RUNNER).single().fields)
                        assertEquals("intent-1", afterReload.pending(RUNNER).single().intentId)
                        assertTrue(afterReload.pending(COACH).isEmpty())

                        var retry: SpanWriteResult = SpanWriteResult.Busy
                        assertTrue(
                            eventually {
                                retry = service.create(fields.copy(note = "Changed synthetic note"), RUNNER, 0, "intent-1")
                                retry != SpanWriteResult.Busy
                            },
                        )
                        assertIs<SpanWriteResult.Unconfirmed>(retry)
                        assertEquals(1, upstream.writes().size)
                        val changedDates = fields.copy(first = LocalDate(2027, 3, 1), last = LocalDate(2027, 3, 2))
                        assertIs<SpanWriteResult.Unconfirmed>(service.create(changedDates, RUNNER, 0, "intent-1"))
                        assertIs<SpanWriteResult.Unconfirmed>(service.recheck(fields, RUNNER, 0, "intent-1"))
                        assertEquals(1, upstream.writes().size)

                        val journal = BrowserWriteJournal(databaseName, COACH)
                        val preferenceIntent =
                            BrowserScopedWriteIntent("prefs-1", "update-display", listOf(BrowserPreferenceResources.DISPLAY), "theme")
                        assertTrue(journal.begin(preferenceIntent))
                        val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                        withContext(BrowserPendingWriteContext(preferenceIntent)) {
                            assertEquals("DARK", preferences.update { it.copy(display = DisplayPrefs(theme = "DARK")) }.display.theme)
                        }
                        assertTrue(journal.finish(preferenceIntent))
                        assertEquals(1, journal.pending().size)

                        val other = fields.copy(first = LocalDate(2027, 2, 1), last = LocalDate(2027, 2, 2))
                        assertIs<SpanWriteResult.Saved>(service.create(other, RUNNER, 0, "intent-2"))
                        assertEquals(2, upstream.writes().size)
                        release.complete(Unit)
                        assertTrue(eventually { upstream.landedWrites().size == 2 })
                        assertIs<SpanWriteResult.Saved>(service.recheck(fields, RUNNER, 0, "intent-1"))
                        assertTrue(BrowserWriteJournal(databaseName, COACH).pending().isEmpty())
                        assertEquals(2, upstream.writes().size)
                    } finally {
                        release.complete(Unit)
                        client.close()
                    }
                }
            }
        }

    @Test
    fun lookalikeEventDoesNotReconcileAnUncertainCreate() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.script(method = "POST", route = "/athlete/$RUNNER/events", behavior = Faults.landThenFail(422))
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = AvailabilityService(session(client), BrowserSpanCreateRecovery(journal))
                    try {
                        assertIs<SpanWriteResult.Unconfirmed>(service.create(fields, RUNNER, 0, "intent-1"))
                        val event = upstream.state.eventsOf(RUNNER).single { it.externalId != null }
                        upstream.edit { it.withEvent(RUNNER, event.copy(externalId = "different-intent")) }
                        assertIs<SpanWriteResult.Unconfirmed>(service.recheck(fields, RUNNER, 0, "intent-1"))
                        assertIs<SpanWriteResult.Unconfirmed>(service.create(fields, RUNNER, 0, "intent-1"))
                        assertEquals(1, upstream.writes().size)
                        assertEquals(1, journal.pending().size)
                        upstream.edit { it.withEvent(RUNNER, event) }
                        assertIs<SpanWriteResult.Saved>(service.recheck(fields, RUNNER, 0, "intent-1"))
                        assertTrue(journal.pending().isEmpty())
                    } finally {
                        client.close()
                    }
                }
            }
        }

    @Test
    fun missingCreateRemainsBlockedUntilExplicitlyAcknowledged() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.script(method = "POST", route = "/athlete/$RUNNER/events", behavior = Faults.status(422))
                upstream.serveFetchWithClientEngine { engine ->
                    val client = IntervalsClient(engine(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    val recovery = BrowserSpanCreateRecovery(BrowserWriteJournal(databaseName, COACH))
                    val service = AvailabilityService(session(client), recovery)
                    try {
                        assertIs<SpanWriteResult.Unconfirmed>(service.create(fields, RUNNER, 0, "intent-1"))
                        assertIs<SpanWriteResult.Unconfirmed>(service.recheck(fields, RUNNER, 0, "intent-1"))
                        assertIs<SpanWriteResult.Unconfirmed>(service.create(fields, RUNNER, 0, "intent-1"))
                        assertEquals(1, upstream.writes().size)
                        assertEquals(SpanWriteResult.NotThere, service.confirmCheckedMissingCreate(fields, RUNNER, 0, "intent-1"))
                        assertEquals(1, upstream.writes().size)
                        assertIs<SpanWriteResult.Saved>(service.create(fields, RUNNER, 0, "intent-1"))
                        assertEquals(2, upstream.writes().size)
                    } finally {
                        client.close()
                    }
                }
            }
        }

    private fun session(client: IntervalsClient): SelectedAthleteSession =
        object : SelectedAthleteSession {
            override val client = client
            override val selectedAthleteId = MutableStateFlow(RUNNER)
            override val selectionEpoch = 0L
            override val writes: WriteAccess = BrowserWriteCoordinator(COACH)
        }
}
