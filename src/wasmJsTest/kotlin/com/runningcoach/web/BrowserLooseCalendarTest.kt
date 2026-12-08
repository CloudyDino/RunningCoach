package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserLooseEditRecovery
import com.runningcoach.app.CalendarWorkoutEditService
import com.runningcoach.app.LooseEditRecovery
import com.runningcoach.app.LoosePreviewResult
import com.runningcoach.app.LooseSaveResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.app.PendingLooseEdit
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.ReadOnlyViews
import com.runningcoach.ui.shownLooseMove
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserLooseCalendarTest {
    private val source = LocalDate(2027, 1, 12)
    private val destination = LocalDate(2027, 1, 14)
    private val now = { Instant.parse("2026-12-07T18:00:00Z") }

    @Test
    fun reservationsConflictInBothDirectionsAndUnsentRecoveryReleases() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val journal = BrowserWriteJournal(databaseName, COACH)
                val loose = BrowserLooseEditRecovery(journal)
                val resources =
                    listOf(
                        WriteReservations.linkedCalendarEvent(RUNNER, 8801, COACH, PLAN_FOLDER, 23),
                        WriteReservations.libraryWorkout(COACH, PLAN_FOLDER, 23),
                        WriteReservations.availabilitySpan(RUNNER, destination, destination),
                    )
                resources.forEachIndexed { index, resource ->
                    val other = BrowserScopedWriteIntent("other-$index", "synthetic-other-edit", listOf(resource), "test")
                    assertTrue(journal.begin(other))
                    assertNull(loose.begin(RUNNER, COACH, PLAN_FOLDER, 8801, source, destination, listOf(8801), source))
                    assertTrue(journal.finish(other))
                    val pending = assertNotNull(loose.begin(RUNNER, COACH, PLAN_FOLDER, 8801, source, destination, listOf(8801), source))
                    assertTrue(!journal.begin(other))
                    assertTrue(loose.finish(pending))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, journal).loose
                    assertNotNull(loose.begin(RUNNER, COACH, null, 8801, source, destination, listOf(8801), source))
                    assertIs<PendingEditResult.Released>(edits.reconcileLooseEdits().single())
                    assertTrue(journal.pending().isEmpty())
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun missingAppliedPlanHistoryAndChangedSelectionRefuseWrites() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it.withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)).loose
                    assertIs<MoveEntryStatus.Failure>(edits.entryStatus(8801, source))
                    val missing = assertIs<LoosePreviewResult.Failure>(edits.preview(8801, source, destination))
                    assertTrue(missing.message.contains("history"))
                    upstream.edit { it.withAppliedPlan(RUNNER, null) }
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    reads.select(COACH)
                    reads.select(RUNNER)
                    assertIs<LooseSaveResult.NotWritable>(edits.save(preview))
                    assertTrue(assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.isEmpty())
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun failedMoveAndDeleteStayUnresolvedUntilExplicitlyChecked() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)).loose
                    for (target in listOf(destination, null)) {
                        val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, target)).preview
                        upstream.script(
                            if (target ==
                                null
                            ) {
                                "DELETE"
                            } else {
                                "PUT"
                            },
                            "/athlete/$RUNNER/events/8801",
                            behavior = Faults.transportFailure(),
                        )
                        assertIs<LooseSaveResult.Failure>(edits.save(preview))
                        upstream.clearScripts()
                        val pending =
                            assertIs<PendingEdits.Listed<com.runningcoach.app.PendingLooseEdit>>(
                                edits.pendingLooseEdits(),
                            ).pending.single()
                        assertIs<PendingEditResult.Unresolved>(edits.reconcileLooseEdits().single())
                        assertIs<PendingEditResult.Checked>(edits.confirmCheckedLooseEdit(pending.id))
                        assertEquals("${source}T07:15:00", upstream.state.event(RUNNER, 8801).startDateLocal)
                    }
                    assertEquals(listOf("PUT", "DELETE"), upstream.writes().map { it.method })
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun competingEventReservationRefusesSaveBeforeSending() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }

                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val edits =
                        BrowserCalendarEdits(
                            BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now),
                            journal,
                        ).loose
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    val other = BrowserScopedWriteIntent("other", "move", listOf(WriteReservations.calendarEvent(RUNNER, 8801)), "test")
                    assertTrue(journal.begin(other))
                    assertEquals(PENDING_CALENDAR_EDIT, assertIs<LooseSaveResult.NotWritable>(edits.save(preview)).reason)
                    assertTrue(upstream.writes().isEmpty())
                    assertTrue(journal.finish(other))
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun selectionChangeAfterReservationOrExpansionReleasesWithoutSending() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val base = BrowserLooseEditRecovery(journal)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    for (switchAfterBegin in listOf(true, false)) {
                        val recovery =
                            object : LooseEditRecovery by base {
                                override suspend fun begin(
                                    athleteId: String,
                                    ownerId: String,
                                    planId: Long?,
                                    eventId: Long,
                                    date: LocalDate,
                                    destination: LocalDate?,
                                    eventIds: List<Long>,
                                    today: LocalDate,
                                ): PendingLooseEdit? {
                                    val result = base.begin(athleteId, ownerId, planId, eventId, date, destination, eventIds, today)
                                    if (switchAfterBegin && result != null) reads.select(COACH)
                                    return result
                                }

                                override suspend fun expand(
                                    previous: PendingLooseEdit,
                                    next: PendingLooseEdit,
                                ): Boolean {
                                    val result = base.expand(previous, next)
                                    if (!switchAfterBegin && result) reads.select(COACH)
                                    return result
                                }
                            }
                        val edits = CalendarWorkoutEditService(session, recovery = recovery)
                        val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                        assertIs<LooseSaveResult.NotWritable>(edits.save(preview))
                        assertTrue(journal.pending().isEmpty())
                        assertTrue(upstream.writes().isEmpty())
                        reads.select(RUNNER)
                    }
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun moveAndDeleteReadBackWithoutTouchingPlan() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)).loose
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    assertTrue(preview.check.hardBlocks.isEmpty())
                    assertIs<LooseSaveResult.Success>(edits.save(preview))
                    assertEquals("${destination}T07:15:00", upstream.state.event(RUNNER, 8801).startDateLocal)
                    val delete = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, destination, null)).preview
                    assertIs<LooseSaveResult.Success>(edits.save(delete))
                    assertTrue(upstream.state.events[RUNNER]?.containsKey(8801) == false)
                    assertEquals(listOf("PUT", "DELETE"), upstream.writes().map { it.method })
                    assertTrue(assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun lostResponseStaysReservedUntilReadBackOrExplicitRelease() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val calendarEdits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val edits = calendarEdits.loose
                    val recovery = BrowserCalendarRecovery(COACH, store, calendarEdits, session)
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    upstream.script("PUT", "/athlete/$RUNNER/events/8801", behavior = Faults.landThenDisconnect())
                    assertIs<LooseSaveResult.Failure>(edits.save(preview))
                    assertEquals(1, upstream.writes().size)
                    assertEquals(1, assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.size)
                    upstream.edit { it.editEvent(RUNNER, 8801) { event -> event.copy(startDateLocal = "${source}T07:15:00") } }
                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    recovery.confirmChecked(pending)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("could still arrive"),
                    )
                    assertEquals(1, upstream.writes().size)
                    assertTrue(assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun partialSwapNeverResendsOrRestoresAndRequiresExplicitRelease() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                        .withEvent(RUNNER, EventDto(8802, "WORKOUT", "${destination}T08:30:00", name = "Tempo", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val calendarEdits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val edits = calendarEdits.loose
                    val recovery = BrowserCalendarRecovery(COACH, store, calendarEdits, session)
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    assertEquals(2, preview.changes.size)
                    upstream.script("PUT", "/athlete/$RUNNER/events/8802", behavior = Faults.transportFailure())
                    assertIs<LooseSaveResult.Failure>(edits.save(preview))
                    assertEquals(listOf("PUT", "PUT"), upstream.writes().map { it.method })
                    assertEquals("${destination}T07:15:00", upstream.state.event(RUNNER, 8801).startDateLocal)
                    assertEquals("${destination}T08:30:00", upstream.state.event(RUNNER, 8802).startDateLocal)
                    assertIs<PendingEditResult.Unresolved>(edits.reconcileLooseEdits().single())
                    val otherTab =
                        BrowserCalendarEdits(
                            BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now),
                            BrowserWriteJournal(databaseName, COACH),
                        ).loose
                    assertIs<LoosePreviewResult.Failure>(otherTab.preview(8802, destination, source))
                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    assertTrue(pending.loose)
                    assertEquals(RUNNER, pending.athleteId)
                    assertTrue(pending.label.contains("$source"))
                    assertTrue(pending.label.contains("$destination"))
                    recovery.confirmChecked(pending)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("could still arrive"),
                    )
                    assertEquals(2, upstream.writes().size)
                    assertTrue(assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun changedPreviewSendsNothingAndMissingTimeZoneRefusesEditing() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)).loose
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, destination)).preview
                    upstream.edit { it.editEvent(RUNNER, 8801) { event -> event.copy(name = "Changed elsewhere") } }
                    assertIs<LooseSaveResult.Stale>(edits.save(preview))
                    assertTrue(upstream.writes().isEmpty())
                    upstream.edit { it.withAthlete(it.athletes.getValue(RUNNER).copy(timezone = null)) }
                    assertIs<MoveEntryStatus.Disabled>(edits.entryStatus(8801, source))
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun lostDeleteResponseIsSettledWithoutResending() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val session = BrowserCalendarSession(client, reads, BrowserPreferencesStore(databaseName), now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)).loose
                    val preview = assertIs<LoosePreviewResult.Ready>(edits.preview(8801, source, null)).preview
                    upstream.script("DELETE", "/athlete/$RUNNER/events/8801", behavior = Faults.landThenDisconnect())
                    assertIs<LooseSaveResult.Failure>(edits.save(preview))
                    assertIs<PendingEditResult.Settled>(edits.reconcileLooseEdits().single())
                    assertEquals(listOf("DELETE"), upstream.writes().map { it.method })
                    assertTrue(assertIs<PendingEdits.Listed<*>>(edits.pendingLooseEdits()).pending.isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun noPlanRequiresHistoryThenOffersLooseMove() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness {
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar =
                        ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)
                            .calendar(RUNNER, kotlinx.datetime.YearMonth(2027, 1))
                            .second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == 8801L }
                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading })
                    assertTrue(actions.editStatus.value.needsHistory)
                    assertTrue(actions.draggable(entry, calendar))
                    actions.drop(entry, destination, calendar)
                    assertNotNull(actions.startHistory()).join()
                    assertTrue(
                        eventually {
                            actions.state.value.loose
                                ?.preview != null
                        },
                    )
                    assertEquals(
                        listOf(destination),
                        shownLooseMove(actions.state.value.loose, calendar.weeks) {
                            actions.draggable(it, calendar)
                        }.map { it.to },
                    )
                    assertNotNull(actions.saveLoose()).join()
                    assertEquals("${destination}T07:15:00", upstream.state.event(RUNNER, 8801).startDateLocal)
                    assertEquals(
                        listOf(destination),
                        actions.state.value.loose
                            ?.landing
                            ?.map { it.to },
                    )
                    val refreshed =
                        ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)
                            .calendar(RUNNER, kotlinx.datetime.YearMonth(2027, 1))
                            .second
                    actions.calendarLoaded(refreshed)
                    assertTrue(
                        actions.state.value.loose
                            ?.landing
                            .orEmpty()
                            .isEmpty(),
                    )
                } finally {
                    client.close()
                }
            }
        }
}
