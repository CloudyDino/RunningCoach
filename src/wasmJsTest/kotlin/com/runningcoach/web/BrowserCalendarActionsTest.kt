package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MoveService
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.MethodId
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
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.ReadOnlyViews
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserCalendarActionsTest {
    @Test
    fun anotherPlanIsShownNotAppliedAndItsMoveWritesOnlyTheFolderWorkout() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state
                        .withFolder(COACH, FolderDto(OTHER_PLAN, "Other plan", "PLAN", "2026-12-07T00:00:00", COACH))
                        .withWorkout(COACH, WorkoutDto(OTHER_WORKOUT, OTHER_PLAN, 3, "Other easy", "- 6km Z2 Pace", "Run"))
                }
                val preferences = calendarEditPreferences()
                val otherRecord =
                    PlanRecord(
                        OTHER_PLAN,
                        COACH,
                        RUNNER,
                        MethodId.DANIELS.name,
                        requestedStartDate = "2026-12-07",
                    )
                seedPreferences(preferences.copy(plans = preferences.plans + ("$OTHER_PLAN" to otherRecord)))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val views = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)
                    val applied = views.calendar(RUNNER, null).second
                    assertEquals(PLAN_FOLDER, applied.selectedFolderId)
                    assertTrue(applied.folders.any { it.id == OTHER_PLAN })
                    val calendar = views.calendar(RUNNER, null, OTHER_PLAN).second
                    assertEquals(OTHER_PLAN, calendar.selectedFolderId)
                    assertEquals(PLAN_FOLDER, calendar.appliedPlanId)
                    assertTrue(calendar.unfinishedDeletes.isEmpty())
                    val entries = calendar.weeks.flatMap { it.days }.flatMap { it.entries }
                    // The applied plan's workout events give way to the other plan's workouts, not applied.
                    assertTrue(entries.none { it.event?.planFolderId == PLAN_FOLDER && it.state == com.runningcoach.ui.EntryState.PLANNED })
                    val other = entries.single { it.workout?.id == OTHER_WORKOUT }
                    assertTrue(other.notApplied)
                    assertEquals(LocalDate(2026, 12, 10), other.date)

                    actions.calendarLoaded(calendar)
                    actions.select(other, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading && actions.state.value.move != null })
                    assertEquals(null, actions.state.value.delete)
                    assertTrue(actions.draggable(other, calendar))
                    assertEquals(null, actions.editStatus.value.notice)
                    assertNotNull(actions.chooseMoveDate(LocalDate(2026, 12, 9))).join()
                    assertNotNull(
                        actions.state.value.move
                            ?.preview,
                        actions.state.value.move
                            ?.error,
                    )
                    actions.setDeviationAccepted(true)
                    actions.setDeviationReason("Synthetic test")
                    assertTrue(
                        actions.state.value.move
                            ?.canSave == true,
                    )
                    assertNotNull(actions.saveMove()).join()
                    assertTrue(
                        actions.state.value.move
                            ?.verified == true,
                        actions.state.value.move
                            ?.error,
                    )
                    assertEquals(
                        listOf("/athlete/$COACH/workouts/$OTHER_WORKOUT"),
                        upstream.writes().map { it.route },
                    )
                    assertEquals(null, actions.retryDelete(OTHER_WORKOUT))
                    // A folder that no longer exists shows the applied plan.
                    assertEquals(PLAN_FOLDER, views.calendar(RUNNER, null, 9_999L).second.selectedFolderId)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun aPickedPlanWithoutABrowserRecordShowsTheDesktopRefusalNotAnError() = pickedPlanWithoutItsRecord(seedOthers = true)

    @Test
    fun aPickedPlanInABrowserWithNoRecordAtAllShowsTheDesktopRefusalNotAnError() = pickedPlanWithoutItsRecord(seedOthers = false)

    private fun pickedPlanWithoutItsRecord(seedOthers: Boolean) =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state
                        .withFolder(COACH, FolderDto(OTHER_PLAN, "Other plan", "PLAN", "2026-12-07T00:00:00", COACH))
                        .withWorkout(COACH, WorkoutDto(OTHER_WORKOUT, OTHER_PLAN, 3, "Other easy", "- 6km Z2 Pace", "Run"))
                }
                if (seedOthers) seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar =
                        ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)
                            .calendar(RUNNER, null, OTHER_PLAN)
                            .second
                    val other =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .single { it.workout?.id == OTHER_WORKOUT }
                    assertTrue(other.notApplied)

                    actions.calendarLoaded(calendar)
                    actions.select(other, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading && actions.state.value.move != null })
                    // As on desktop: the detail with its move refused for want of the plan's record, and no deletion.
                    assertEquals(null, actions.editStatus.value.error)
                    assertEquals(
                        MoveEntryStatus.Disabled(MoveService.NO_RECORD),
                        actions.state.value.move
                            ?.status,
                    )
                    assertEquals(null, actions.state.value.delete)
                    actions.openMovePicker()
                    assertEquals(
                        false,
                        actions.state.value.move
                            ?.picking,
                    )
                    assertTrue(upstream.writes().isEmpty())
                    assertEquals(
                        if (seedOthers) setOf("$PLAN_FOLDER") else null,
                        store
                            .load(COACH)
                            ?.preferences
                            ?.plans
                            ?.keys,
                    )
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun missingDetailsUsesExplicitExternalMethodAndAllowsPreview() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now).calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }

                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading })
                    assertTrue(actions.editStatus.value.needsMethod)
                    assertEquals(null, actions.startHistory())
                    actions.chooseMethod(MethodId.DANIELS)
                    assertTrue(actions.editStatus.value.needsHistory)
                    actions.calendarLoaded(calendar.copy(appliedPlanId = null))
                    assertEquals(null, actions.startHistory())
                    assertTrue(!actions.editStatus.value.loading)
                    assertTrue(actions.editStatus.value.needsHistory)
                    actions.calendarLoaded(calendar)
                    assertNotNull(actions.startHistory()).join()
                    assertTrue(actions.editStatus.value.external)
                    assertEquals(
                        PlanOrigin.EXTERNAL,
                        requireNotNull(store.load(COACH))
                            .preferences.plans
                            .getValue("$PLAN_FOLDER")
                            .origin,
                    )
                    assertNotNull(actions.chooseMoveDate(LocalDate(2026, 12, 6))).join()
                    assertTrue(
                        actions.state.value.move
                            ?.preview
                            ?.check
                            ?.hardBlocks
                            ?.isNotEmpty() == true,
                    )
                    assertNotNull(actions.chooseMoveDate(MOVE_DESTINATION)).join()
                    assertNotNull(
                        actions.state.value.move
                            ?.preview,
                        actions.state.value.move
                            ?.error,
                    )
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun foreignFolderCannotSupplyBrowserHistory() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        PLAN_FOLDER,
                        COACH,
                        RUNNER,
                        "DANIELS",
                        raceDate = "2027-03-01",
                        raceDistanceMeters = 10000.0,
                        requestedStartDate = "2026-12-07",
                        runsPerWeek = 4,
                        basis = ProgressionBasisRecord(currentVolume = 20.0),
                        walksCounted = false,
                    )
                upstream.edit { state ->
                    val folder = requireNotNull(state.folders[COACH]?.get(PLAN_FOLDER))
                    state.withFolder(COACH, folder.copy(athleteId = "foreign", description = PlanDetailsBlock.descriptionFor(record, null)))
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val result = BrowserPlanHistory(BrowserCalendarSession(client, reads, store, now), store).start(RUNNER, PLAN_FOLDER)
                    assertTrue(result is BrowserPlanHistoryResult.Refused)
                    assertEquals(null, store.load(COACH))
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun unlinkedEventWithNoBrowserHistoryIsNotGuessed() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                upstream.edit { state ->
                    state.editEvent(RUNNER, EDITED_EVENT) { it.copy(planFolderId = null, planWorkoutId = null) }
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now).calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }
                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading })
                    assertEquals(
                        "This workout isn't linked to this plan, or was changed outside RunningCoach on the web.",
                        actions.editStatus.value.error,
                    )
                    assertEquals(null, actions.state.value.move)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun firstEditStartsBrowserHistoryOnlyAfterConfirmation() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val record =
                    PlanRecord(
                        PLAN_FOLDER,
                        COACH,
                        RUNNER,
                        "DANIELS",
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
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now).calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }
                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading })
                    assertTrue(actions.editStatus.value.needsHistory)
                    assertEquals(null, store.load(COACH))
                    assertNotNull(actions.startHistory()).join()
                    assertEquals(
                        "2026-12-07",
                        store
                            .load(COACH)
                            ?.preferences
                            ?.plans
                            ?.get("$PLAN_FOLDER")
                            ?.browserHistoryStartedOn,
                    )
                    assertNotNull(actions.state.value.move, actions.editStatus.value.error)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun dropFromAnUnacceptedSelectionDoesNotQueueADestinationForTheSelectedWorkout() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val calendar = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now).calendar(RUNNER, null).second
                    val entries = calendar.weeks.flatMap { it.days }.flatMap { it.entries }
                    val selected =
                        entries
                            .first { it.event?.id == EDITED_EVENT }
                    val rejected =
                        entries.first {
                            it.workout?.id != null &&
                                it.workout.id != selected.workout?.id &&
                                actions.draggable(it, calendar)
                        }

                    actions.select(selected, calendar)
                    assertTrue(eventually { actions.editStatus.value.needsMethod })
                    actions.chooseMethod(MethodId.DANIELS)
                    actions.drop(rejected, MOVE_DESTINATION, calendar)
                    assertNotNull(actions.startHistory()).join()
                    assertTrue(eventually { actions.state.value.move != null })
                    assertEquals(
                        selected.date,
                        actions.state.value.move
                            ?.date,
                    )
                    assertEquals(
                        null,
                        actions.state.value.move
                            ?.preview,
                    )
                    assertEquals(
                        null,
                        actions.state.value.move
                            ?.to,
                    )
                    assertEquals(
                        false,
                        actions.state.value.move
                            ?.checking,
                    )
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun lostMoveResponseIsReconciledWithoutResending() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val recovery = BrowserCalendarRecovery(COACH, store, edits, session)
                    val calendar = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now).calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }
                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading })
                    assertNotNull(actions.chooseMoveDate(MOVE_DESTINATION)).join()
                    assertNotNull(
                        actions.state.value.move
                            ?.preview,
                    )
                    actions.setDeviationAccepted(true)
                    actions.setDeviationReason("Synthetic test")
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
                    assertNotNull(actions.saveMove()).join()
                    upstream.clearScripts()
                    val writes = upstream.writes().size
                    recovery.refresh()
                    assertTrue(
                        recovery.state.value.pending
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
                    client.close()
                }
            }
        }

    @Test
    fun movesAndDeletesThroughTheCalendarController() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val views = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)

                    suspend fun selectEvent() {
                        val calendar = views.calendar(RUNNER, null).second
                        val entry =
                            calendar.weeks
                                .flatMap { it.days }
                                .flatMap { it.entries }
                                .first { it.event?.id == EDITED_EVENT }
                        actions.select(entry, calendar)
                        assertTrue(eventually { !actions.editStatus.value.loading })
                        assertNotNull(actions.state.value.move, actions.editStatus.value.error)
                    }
                    val calendar = views.calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }
                    actions.select(entry, calendar)
                    assertTrue(actions.draggable(entry, calendar))
                    actions.drop(entry, MOVE_DESTINATION, calendar)
                    assertTrue(
                        eventually {
                            !actions.editStatus.value.loading &&
                                actions.state.value.move
                                    ?.preview != null
                        },
                    )
                    assertNotNull(
                        actions.state.value.move
                            ?.preview,
                        actions.state.value.move
                            ?.error,
                    )
                    actions.cancelMove()
                    assertTrue(
                        actions.state.value.move
                            ?.preview == null,
                    )
                    assertTrue(upstream.writes().isEmpty())
                    actions.drop(entry, MOVE_DESTINATION, calendar)
                    assertTrue(
                        eventually {
                            actions.state.value.move
                                ?.preview != null
                        },
                    )
                    val landing =
                        checkNotNull(
                            actions.state.value.move
                                ?.preview,
                        ).check.changes
                    actions.setDeviationAccepted(true)
                    actions.setDeviationReason("Synthetic test")
                    assertNotNull(actions.saveMove()).join()
                    assertTrue(
                        actions.state.value.move
                            ?.verified == true,
                        actions.state.value.move
                            ?.error,
                    )
                    assertEquals(
                        landing,
                        actions.state.value.move
                            ?.landing,
                    )
                    actions.calendarLoaded(views.calendar(RUNNER, null).second)
                    assertTrue(
                        actions.state.value.move
                            ?.landing
                            ?.isEmpty() == true,
                    )
                    actions.openMovePicker()
                    assertEquals(
                        false,
                        actions.state.value.move
                            ?.verified,
                    )
                    assertNotNull(actions.chooseMoveDate(LocalDate(2026, 12, 8))).join()
                    assertNotNull(
                        actions.state.value.move
                            ?.preview,
                        actions.state.value.move
                            ?.error,
                    )
                    assertEquals(
                        null,
                        actions.state.value.move
                            ?.notice,
                    )
                    assertEquals(
                        null,
                        actions.state.value.move
                            ?.error,
                    )
                    assertEquals(
                        null,
                        actions.state.value.move
                            ?.report,
                    )
                    actions.cancelMove()
                    selectEvent()
                    assertNotNull(actions.openDeleteCheck()).join()
                    assertNotNull(
                        actions.state.value.delete
                            ?.preview,
                        actions.state.value.delete
                            ?.error,
                    )
                    assertNotNull(actions.confirmDelete()).join()
                    assertTrue(
                        actions.state.value.delete
                            ?.verified == true,
                        actions.state.value.delete
                            ?.error,
                    )
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun draggingIsDisabledWhileAPlanMoveOrDeleteIsBeingWritten() =
        runHarnessTest {
            val scope = this
            initializeTimeZones()
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val session = BrowserCalendarSession(client, reads, store, now)
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val actions = BrowserCalendarActions(session, store, edits, BrowserPlanHistory(session, store), scope)
                    val views = ReadOnlyViews(reads, { _, _ -> store.load(COACH)?.preferences }, now)
                    val calendar = views.calendar(RUNNER, null).second
                    val entry =
                        calendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.event?.id == EDITED_EVENT }
                    actions.select(entry, calendar)
                    assertTrue(eventually { !actions.editStatus.value.loading && actions.state.value.move != null })
                    actions.chooseMoveDate(MOVE_DESTINATION)?.join()
                    actions.setDeviationAccepted(true)
                    actions.setDeviationReason("Synthetic test")
                    assertTrue(
                        actions.state.value.move
                            ?.canSave == true,
                    )

                    val moveEntered = CompletableDeferred<Unit>()
                    val releaseMove = CompletableDeferred<Unit>()
                    upstream.script(ANY_WRITE, behavior = Faults.pause(moveEntered, releaseMove))
                    val moveSave = assertNotNull(actions.saveMove())
                    try {
                        moveEntered.await()
                        assertFalse(actions.draggable(entry, calendar))
                    } finally {
                        releaseMove.complete(Unit)
                    }
                    moveSave.join()
                    upstream.clearScripts()

                    val updatedCalendar = views.calendar(RUNNER, null).second
                    val movedEntry =
                        updatedCalendar.weeks
                            .flatMap { it.days }
                            .flatMap { it.entries }
                            .first { it.workout?.id == entry.workout?.id }
                    actions.select(movedEntry, updatedCalendar)
                    assertTrue(eventually { !actions.editStatus.value.loading && actions.state.value.delete != null })
                    assertNotNull(actions.openDeleteCheck()).join()
                    assertTrue(
                        actions.state.value.delete
                            ?.preview
                            ?.check
                            ?.hardBlocks
                            ?.isEmpty() == true,
                    )

                    val deleteEntered = CompletableDeferred<Unit>()
                    val releaseDelete = CompletableDeferred<Unit>()
                    upstream.script(ANY_WRITE, behavior = Faults.pause(deleteEntered, releaseDelete))
                    val delete = assertNotNull(actions.confirmDelete())
                    try {
                        deleteEntered.await()
                        assertFalse(actions.draggable(movedEntry, updatedCalendar))
                    } finally {
                        releaseDelete.complete(Unit)
                    }
                    delete.join()
                    upstream.clearScripts()
                } finally {
                    client.close()
                }
            }
        }
}

private const val OTHER_PLAN = 3_003L
private const val OTHER_WORKOUT = 5_201L
