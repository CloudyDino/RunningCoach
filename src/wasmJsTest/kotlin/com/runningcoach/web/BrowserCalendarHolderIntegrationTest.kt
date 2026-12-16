package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.EDITED_EVENT
import com.runningcoach.testing.MOVE_DESTINATION
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.AppCalendarSession
import com.runningcoach.ui.CalendarHolder
import com.runningcoach.ui.CalendarServices
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.EntryState
import com.runningcoach.ui.LockSource
import com.runningcoach.ui.LockState
import com.runningcoach.ui.shownLooseMove
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserCalendarHolderIntegrationTest {
    @Test
    fun selectingACompletedChipDoesNotLeaveTheWebGateLocked() =
        runHarnessTest {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = client()
                try {
                    val fixture = fixture(client, scope)
                    val lock = LockState(listOf(LockSource(fixture.gate.status, locks = { it.loading })))
                    fixture.holder.withLock(lock)

                    fixture.holder.select(fixture.entry(EDITED_EVENT).copy(state = EntryState.COMPLETED))
                    assertTrue(eventually { !fixture.gate.status.value.loading })

                    assertFalse(lock.isLocked())
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }

    @Test
    fun noPlanRequiresHistoryThenOffersLooseMoveThroughSharedHolder() =
        runHarnessTest {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            initializeTimeZones()
            withWriteHarness {
                val source = LocalDate(2027, 1, 12)
                val destination = LocalDate(2027, 1, 14)
                upstream.edit {
                    it
                        .withAppliedPlan(RUNNER, null)
                        .withEvent(RUNNER, EventDto(8801, "WORKOUT", "${source}T07:15:00", name = "Easy", type = "Run"))
                }
                val client = client()
                try {
                    val fixture = fixture(client, scope)
                    fixture.holder.showMonth(YearMonth(2027, 1)).join()
                    val entry = fixture.entry(8801)
                    fixture.holder.select(entry)
                    assertTrue(eventually { !fixture.gate.status.value.loading }, "gate preparation")
                    assertTrue(fixture.gate.status.value.needsHistory, "history question")
                    fixture.holder.drop(entry, destination)
                    assertNotNull(fixture.holder.startGateHistory(), "history job").join()
                    assertTrue(
                        eventually {
                            fixture.holder.state.value.loose
                                ?.preview != null
                        },
                        "loose preview after history",
                    )
                    assertEquals(
                        listOf(destination),
                        shownLooseMove(fixture.holder.state.value.loose, fixture.holder.state.value.weeks) {
                            fixture.holder.draggable(it)
                        }.map { it.to },
                    )
                    assertNotNull(fixture.holder.saveLoose(), "loose save job").join()
                    assertEquals("${destination}T07:15:00", upstream.state.event(RUNNER, 8801).startDateLocal)
                    assertEquals(1, upstream.writes().size)
                    assertEquals(
                        listOf(destination),
                        fixture.holder.state.value.loose
                            ?.landing
                            .orEmpty()
                            .map { it.to },
                    )
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }

    @Test
    fun lostMoveResponseReconcilesWithoutResendingThroughSharedHolder() =
        runHarnessTest {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = client()
                try {
                    val fixture = fixture(client, scope)
                    val entry = fixture.entry(EDITED_EVENT)
                    fixture.holder.select(entry)
                    assertTrue(eventually { fixture.holder.state.value.move != null })
                    assertNotNull(fixture.holder.chooseMoveDate(MOVE_DESTINATION)).join()
                    fixture.holder.setDeviationAccepted(true)
                    fixture.holder.setDeviationReason("Synthetic test")
                    upstream.script(
                        ANY_WRITE,
                        skip = 1,
                        behavior =
                            UpstreamBehavior {
                                proceed()
                                upstream.script("GET", times = Int.MAX_VALUE, behavior = Faults.serverError(503))
                                FakeIntervalsUpstream.error(502)
                            },
                    )
                    assertNotNull(fixture.holder.saveMove()).join()
                    upstream.clearScripts()
                    val writes = upstream.writes().size
                    fixture.recovery.refresh()
                    assertTrue(
                        fixture.recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertEquals(writes, upstream.writes().size)
                    assertEquals(
                        "$MOVE_DESTINATION",
                        storedPreferences()
                            ?.plans
                            ?.values
                            ?.single()
                            ?.movedWorkouts
                            ?.values
                            ?.single(),
                    )
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }

    @Test
    fun sharedHolderMovesAndDeletesWithBrowserServices() =
        runHarnessTest {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = client()
                try {
                    val fixture = fixture(client, scope)
                    val entry = fixture.entry(EDITED_EVENT)
                    fixture.holder.drop(entry, MOVE_DESTINATION)
                    assertTrue(
                        eventually {
                            fixture.holder.state.value.move
                                ?.preview != null
                        },
                    )
                    fixture.holder.setDeviationAccepted(true)
                    fixture.holder.setDeviationReason("Synthetic test")
                    val landing =
                        checkNotNull(
                            fixture.holder.state.value.move
                                ?.preview,
                        ).check.changes
                    assertNotNull(fixture.holder.saveMove()).join()
                    assertTrue(
                        fixture.holder.state.value.move
                            ?.verified == true,
                    )
                    assertEquals(
                        landing,
                        fixture.holder.state.value.move
                            ?.landing,
                    )
                    fixture.holder.refresh().join()
                    assertTrue(
                        fixture.holder.state.value.move
                            ?.landing
                            .orEmpty()
                            .isEmpty(),
                    )

                    val moved = fixture.entries().first { it.workout?.id == entry.workout?.id }
                    fixture.holder.select(moved)
                    assertTrue(eventually { fixture.holder.state.value.delete != null })
                    assertNotNull(fixture.holder.openDeleteCheck()).join()
                    assertNotNull(fixture.holder.confirmDelete()).join()
                    assertTrue(
                        fixture.holder.state.value.delete
                            ?.verified == true,
                    )
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }

    @Test
    fun pendingBrowserWriteDuringSaveUsesThePendingMessageWithoutSignallingAMove() =
        runHarnessTest {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = client()
                try {
                    val fixture =
                        fixture(client, scope) { base ->
                            ThrowingMoveCalendarServices(base)
                        }
                    fixture.holder.select(fixture.entry(EDITED_EVENT))
                    assertTrue(eventually { fixture.holder.state.value.move != null })
                    assertNotNull(fixture.holder.chooseMoveDate(MOVE_DESTINATION)).join()
                    fixture.holder.setDeviationAccepted(true)
                    fixture.holder.setDeviationReason("Synthetic test")

                    assertNotNull(fixture.holder.saveMove()).join()

                    assertEquals(
                        PENDING_CALENDAR_EDIT,
                        fixture.holder.state.value.move
                            ?.error,
                    )
                    assertEquals(0, fixture.moved)
                } finally {
                    scope.cancel()
                    client.close()
                }
            }
        }

    private fun com.runningcoach.testing.WriteHarness.client(): IntervalsClient =
        IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})

    private suspend fun com.runningcoach.testing.WriteHarness.fixture(
        client: IntervalsClient,
        scope: CoroutineScope,
        services: (CalendarServices) -> CalendarServices = { it },
    ): Fixture {
        val now = { Instant.parse("2026-12-07T18:00:00Z") }
        val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
        reads.select(RUNNER)
        val store = BrowserPreferencesStore(databaseName)
        val session = BrowserSession(client, reads, store, now)
        val journal = BrowserWriteJournal(databaseName, COACH)
        val edits = BrowserCalendarEdits(session, journal)
        val recovery = BrowserCalendarRecovery(COACH, store, edits, session)
        val timeOff =
            BrowserTimeOffSession(
                session,
                reads,
                store,
                journal,
                BrowserRecordPresence(databaseName, COACH),
                { it.message.orEmpty() },
            )
        val gate = BrowserCalendarEditGate(session, store, BrowserPlanHistory(session, store), scope)
        var moved = 0
        val holder =
            CalendarHolder(
                AppCalendarSession(session),
                scope,
                services(browserCalendarServices(edits)),
                timeOff,
                gate,
                recovery,
                onMoved = { moved++ },
            )
        holder.refresh().join()
        return Fixture(holder, gate, recovery) { moved }
    }

    private class Fixture(
        val holder: CalendarHolder,
        val gate: BrowserCalendarEditGate,
        val recovery: BrowserCalendarRecovery,
        private val movedCount: () -> Int,
    ) {
        val moved: Int get() = movedCount()

        fun entries(): List<DayEntry> =
            holder.state.value.weeks
                .flatMap { it.days }
                .flatMap { it.entries }

        fun entry(eventId: Long): DayEntry = entries().first { it.event?.id == eventId }
    }

    private class ThrowingMoveCalendarServices(
        private val base: CalendarServices,
    ) : CalendarServices {
        override suspend fun moveStatus(
            folderId: Long,
            workoutId: Long,
        ) = base.moveStatus(folderId, workoutId)

        override suspend fun movePreview(
            folderId: Long,
            workoutId: Long,
            date: LocalDate,
        ) = base.movePreview(folderId, workoutId, date)

        override suspend fun moveSave(
            preview: com.runningcoach.app.MovePreview,
            accepted: Boolean,
            reason: String,
            athleteId: String,
        ): com.runningcoach.app.MoveSaveResult = throw BrowserPendingWriteException()

        override suspend fun deleteStatus(
            folderId: Long,
            workoutId: Long,
        ) = base.deleteStatus(folderId, workoutId)

        override suspend fun deleteCheck(
            folderId: Long,
            workoutId: Long,
        ) = base.deleteCheck(folderId, workoutId)

        override suspend fun deleteConfirm(
            preview: com.runningcoach.app.DeletePreview,
            athleteId: String,
        ) = base.deleteConfirm(preview, athleteId)

        override suspend fun deleteRetry(
            folderId: Long,
            workoutId: Long,
            athleteId: String,
        ) = base.deleteRetry(folderId, workoutId, athleteId)

        override suspend fun settleDeletes(athleteId: String) = base.settleDeletes(athleteId)

        override suspend fun looseStatus(
            eventId: Long,
            date: LocalDate,
        ) = base.looseStatus(eventId, date)

        override suspend fun loosePreview(
            eventId: Long,
            date: LocalDate,
            destination: LocalDate?,
        ) = base.loosePreview(eventId, date, destination)

        override suspend fun looseSave(
            preview: com.runningcoach.app.LoosePreview,
            athleteId: String,
        ) = base.looseSave(preview, athleteId)
    }
}

private fun browserCalendarServices(edits: BrowserCalendarEdits): CalendarServices =
    object : CalendarServices {
        override suspend fun moveStatus(
            folderId: Long,
            workoutId: Long,
        ) = edits.moves.entryStatus(folderId, workoutId)

        override suspend fun movePreview(
            folderId: Long,
            workoutId: Long,
            date: LocalDate,
        ) = edits.moves.preview(folderId, workoutId, date)

        override suspend fun moveSave(
            preview: com.runningcoach.app.MovePreview,
            accepted: Boolean,
            reason: String,
            athleteId: String,
        ) = edits.moves.save(preview, accepted, reason)

        override suspend fun deleteStatus(
            folderId: Long,
            workoutId: Long,
        ) = edits.deletes.entryStatus(folderId, workoutId)

        override suspend fun deleteCheck(
            folderId: Long,
            workoutId: Long,
        ) = edits.deletes.check(folderId, workoutId)

        override suspend fun deleteConfirm(
            preview: com.runningcoach.app.DeletePreview,
            athleteId: String,
        ) = edits.deletes.confirm(preview, athleteId)

        override suspend fun deleteRetry(
            folderId: Long,
            workoutId: Long,
            athleteId: String,
        ) = edits.deletes.retry(folderId, workoutId, athleteId)

        override suspend fun settleDeletes(athleteId: String) = edits.deletes.reconcile(athleteId)

        override suspend fun looseStatus(
            eventId: Long,
            date: LocalDate,
        ) = edits.loose.entryStatus(eventId, date)

        override suspend fun loosePreview(
            eventId: Long,
            date: LocalDate,
            destination: LocalDate?,
        ) = edits.loose.preview(eventId, date, destination)

        override suspend fun looseSave(
            preview: com.runningcoach.app.LoosePreview,
            athleteId: String,
        ) = edits.loose.save(preview)
    }
