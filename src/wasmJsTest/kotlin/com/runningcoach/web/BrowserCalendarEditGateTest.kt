package com.runningcoach.web

import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MoveService
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.CalendarEditPreparation
import com.runningcoach.ui.CalendarState
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.EntryState
import com.runningcoach.web.initializeTimeZones
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The browser's edit gate on the synthetic upstream: what it answers before an edit may run — the plan record, the
 * browser's plan history and the method question — and what it refuses with, once the shared holder owns the edits.
 */
class BrowserCalendarEditGateTest {
    private val today = LocalDate(2026, 12, 7)

    /** The gate over a fresh session on the harness, with the entry and calendar its answers are asked about. */
    private class Fixture(
        val session: com.runningcoach.web.BrowserSession,
        val store: com.runningcoach.data.BrowserPreferencesStore,
        val gate: BrowserCalendarEditGate,
        val applied: CalendarState,
        val plannedEntry: DayEntry,
        val pickedEntry: DayEntry,
    )

    private fun fixture(
        client: IntervalsClient,
        store: com.runningcoach.data.BrowserPreferencesStore,
        scope: kotlinx.coroutines.CoroutineScope,
    ): Fixture {
        val now = { Instant.parse("2026-12-07T18:00:00Z") }
        val reads = com.runningcoach.app.AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
        reads.select(RUNNER)
        val session = com.runningcoach.web.BrowserSession(client, reads, store, now)
        val gate = BrowserCalendarEditGate(session, store, com.runningcoach.web.BrowserPlanHistory(session, store), scope)
        val workout = PlanWorkout(81L, PLAN_FOLDER, 4, "Easy 5 mi", "- 5mi easy", null)
        val event =
            CalendarEvent(
                id = 601L,
                category = CalendarEvent.WORKOUT,
                date = LocalDate(2026, 12, 10),
                name = "Easy 5 mi",
                planFolderId = PLAN_FOLDER,
                planWorkoutId = 81L,
            )
        val planned =
            DayEntry(
                date = LocalDate(2026, 12, 10),
                title = "Easy 5 mi",
                state = EntryState.PLANNED,
                zone = null,
                race = false,
                plannedDistanceM = 8047.0,
                plannedTimeSec = null,
                event = event,
                workout = workout,
                activity = null,
            )
        val picked = planned.copy(notApplied = true, fromAppliedPlan = true)
        val applied =
            CalendarState(
                appliedPlanId = PLAN_FOLDER,
                selectedFolderId = PLAN_FOLDER,
                today = today,
            )
        return Fixture(session, store, gate, applied, planned, picked)
    }

    @Test
    fun aPickedPlanWithNoBrowserRecordLetsTheMoveShowItsDisabledReason() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)

                    val answer = f.gate.prepare(f.pickedEntry, f.applied.copy(selectedFolderId = PLAN_FOLDER))

                    assertIs<CalendarEditPreparation.Ready>(answer)
                    assertEquals(null, f.gate.status.value.error)
                    val moves = BrowserCalendarEdits(f.session, BrowserWriteJournal(databaseName, COACH)).moves
                    val workout = f.session.folderWorkouts(PLAN_FOLDER).first()
                    assertEquals(
                        MoveEntryStatus.Disabled(MoveService.NO_RECORD),
                        moves.entryStatus(PLAN_FOLDER, workout.id),
                    )
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun aPickedPlanWithABrowserRecordIsReady() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)

                    val answer = f.gate.prepare(f.pickedEntry, f.applied.copy(selectedFolderId = PLAN_FOLDER))

                    assertIs<CalendarEditPreparation.Ready>(answer)
                    assertFalse(f.gate.status.value.loading)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun theAppliedPlanWithoutBrowserHistoryAsksForConfirmationFirst() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        PLAN_FOLDER,
                        COACH,
                        RUNNER,
                        MethodId.DANIELS.name,
                        raceDate = "2027-03-01",
                        raceDistanceMeters = 10000.0,
                        requestedStartDate = "2026-12-07",
                        runsPerWeek = 4,
                        basis = ProgressionBasisRecord(currentVolume = 20.0),
                        walksCounted = false,
                    )
                upstream.edit { state ->
                    val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                    state.withFolder(COACH, folder.copy(description = PlanDetailsBlock.descriptionFor(record, null)))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)

                    val answer = f.gate.prepare(f.plannedEntry, f.applied)

                    assertIs<CalendarEditPreparation.Refused>(answer)
                    assertTrue(f.gate.status.value.needsHistory, "the browser keeps its own record, which it must confirm")
                    assertFalse(f.gate.status.value.loading)
                    assertNull(f.gate.status.value.error)
                    assertNull(store.load(COACH), "nothing is kept before the confirmation")
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun afterTheHistoryStartsTheEditIsReady() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        PLAN_FOLDER,
                        COACH,
                        RUNNER,
                        MethodId.DANIELS.name,
                        raceDate = "2027-03-01",
                        raceDistanceMeters = 10000.0,
                        requestedStartDate = "2026-12-07",
                        runsPerWeek = 4,
                        basis = ProgressionBasisRecord(currentVolume = 20.0),
                        walksCounted = false,
                    )
                upstream.edit { state ->
                    val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                    state.withFolder(COACH, folder.copy(description = PlanDetailsBlock.descriptionFor(record, null)))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)

                    assertIs<CalendarEditPreparation.Refused>(f.gate.prepare(f.plannedEntry, f.applied))
                    assertFalse(f.gate.status.value.loading)
                    assertNotNull(f.gate.startHistory())!!.join()

                    val answer = f.gate.prepare(f.plannedEntry, f.applied)
                    assertIs<CalendarEditPreparation.Ready>(answer)
                    assertEquals(
                        "2026-12-07",
                        store
                            .load(COACH)
                            ?.preferences
                            ?.plans
                            ?.get("$PLAN_FOLDER")
                            ?.browserHistoryStartedOn,
                    )
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun anExternalPlanAsksTheMethodQuestionAndChecksItAsAnOutsidePlan() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)
                    assertEquals(false, f.gate.status.value.loading, "the status starts quiet")

                    val answer = f.gate.prepare(f.plannedEntry, f.applied)

                    assertIs<CalendarEditPreparation.Refused>(answer)
                    assertTrue(f.gate.status.value.needsMethod)
                    assertTrue(f.gate.status.value.external)
                    assertFalse(f.gate.status.value.loading)
                    f.gate.chooseMethod(MethodId.DANIELS)
                    assertTrue(f.gate.status.value.needsHistory)
                    assertTrue(f.gate.status.value.external)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun aPastUnlinkedPlannedChipHasNoWebOnlyError() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = com.runningcoach.data.BrowserPreferencesStore(databaseName)
                    val f = fixture(client, store, scope)
                    val unlinked =
                        f.plannedEntry.copy(
                            date = LocalDate(2026, 12, 6),
                            workout = null,
                            event = f.plannedEntry.event?.copy(planFolderId = null, planWorkoutId = null),
                        )

                    val answer = f.gate.prepare(unlinked, f.applied)

                    assertIs<CalendarEditPreparation.Refused>(answer)
                    assertFalse(f.gate.status.value.loading)
                    assertNull(f.gate.status.value.error)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }
}
