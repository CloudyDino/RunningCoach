package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PREFERENCES_CALL
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanAbandonResult
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanWriteMatching
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.SafePlanWriteMatching
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.ScopedPreferencesAccess
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.upstream.AppliedPlan
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Browser plan write scenarios the generic matrix can't express, judged on the writer's own results: storage failing
 * part way, abandoning, what **Check again** may adopt, which replaced workouts are removed, read-back, and the
 * browser-only checks before the apply and before each removal. [path] is a replace; [away] an Away revision.
 */
internal class PlanWriteFaultScenarios(
    private val path: PlanReplacePath = PlanReplacePath(),
    private val away: AwayRevisionPath = AwayRevisionPath(),
) {
    /**
     * The journal fails at each of its nine updates in turn. Nothing more is sent after the failure; with something
     * already sent the write stays pending, recording every request sent, and **Check again** finishes it with no
     * request sent twice.
     */
    suspend fun journalFailingAtEachStepStopsAndIsFinishedLater() {
        // How many requests a clean write has sent at each of its journal updates, so a new update is covered too.
        val sentBefore = mutableListOf<Int>()
        scenario {
            val observed =
                PlanReplacePath(
                    recovery = { journal, _ ->
                        ObservedJournalUpdates(BrowserPlanWriteRecovery(journal)) { sentBefore += upstream.writes().size }
                    },
                )
            assertIs<CreateResult.Success>(withWriter(observed) { write(it) })
        }
        assertTrue(sentBefore.size > PlanReplacePath.WRITES, "Fewer journal updates than requests: $sentBefore")
        for (k in 1..sentBefore.size) {
            scenario {
                val failing = PlanReplacePath(recovery = { journal, _ -> FailingJournalUpdate(BrowserPlanWriteRecovery(journal), k) })
                val result = assertIs<CreateResult.Failure>(withWriter(failing) { write(it) }, "update $k")
                assertEquals(sentBefore[k - 1], upstream.writes().size, "update $k: a request was sent after the journal failed")
                if (sentBefore[k - 1] == 0) {
                    assertNull(result.pendingWriteId, "update $k: nothing was sent, so nothing is pending")
                    assertTrue(storedPlanWrites(this).isEmpty())
                    return@scenario
                }
                assertNotNull(result.pendingWriteId, "update $k: ${result.message}")
                assertEquals(PREFERENCES_CALL, result.failedCall)
                assertRecordsEveryRequest(this, storedPlanWrites(this).single())
                assertIs<CreateResult.Success>(checkAgain(), "update $k")
                assertEquals(PlanReplacePath.WRITES, upstream.writes().size, "update $k: a request was sent twice")
                assertNoBlindPostReplay(upstream.exchanges)
                path.verifySucceeded(this, path.review(tab("A")))
            }
        }
    }

    /** The new plan's record can't be stored after the apply: the write is kept, and Check again stores it and finishes. */
    suspend fun recordStoreFailingAfterTheApplyIsFinishedLater() =
        scenario {
            val result = assertIs<CreateResult.Failure>(withWriter(path, { FailingUpdates(it, 1) }) { write(it) })
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertNotNull(result.pendingWriteId)
            assertEquals(5, upstream.writes().size, "Removals were sent before the record was stored")
            assertIs<CreateResult.Success>(checkAgain())
            assertEquals(PlanReplacePath.WRITES, upstream.writes().size)
            path.verifySucceeded(this, path.review(tab("A")))
        }

    /** Recovery rechecks a confirmed event against the saved new-plan start before deleting it. */
    suspend fun recoveryKeepsAConfirmedWorkoutMovedBeforeTheReplacementStart() {
        val replacementStart = TODAY.plus(1, DateTimeUnit.WEEK)
        val eventId = 6_100L
        val oldPlanRun = {
            EventDto(
                id = eventId,
                category = "WORKOUT",
                startDateLocal = "${replacementStart.plus(2, DateTimeUnit.DAY)}T00:00:00",
                name = "Old plan run",
                planFolderId = PLAN_FOLDER,
                planWorkoutId = 5_001,
                type = "Run",
            )
        }
        val beforeStart = "${replacementStart.minus(1, DateTimeUnit.DAY)}T00:00:00"

        scenario {
            val recoveryPath = PlanReplacePath(replacementStartDate = replacementStart)
            upstream.edit {
                it.withEvent(RUNNER, oldPlanRun())
            }
            val reviewed = recoveryPath.review(tab("A"))
            assertEquals(setOf(eventId), reviewed.eventIds)
            val pending =
                assertIs<CreateResult.Failure>(
                    withWriter(recoveryPath, { FailingUpdates(it, 1) }) { writer ->
                        writer.write(PlanReplacePath.folder(replacementStart), CreateMode.CREATE_AND_APPLY, RUNNER, reviewed)
                    },
                )
            val pendingId = assertNotNull(pending.pendingWriteId)
            assertEquals(replacementStart, storedPlanWrites(this).single().replacementStartDate)
            assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == eventId }, "the failed record store must leave the event available")

            upstream.edit { it.editEvent(RUNNER, eventId) { event -> event.copy(startDateLocal = beforeStart) } }
            assertIs<CreateResult.Success>(checkAgain(recoveryPath))
            assertTrue(upstream.writes().none { it.method == "DELETE" })
            assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == eventId })
        }

        scenario {
            val recoveryPath = PlanReplacePath(replacementStartDate = replacementStart)
            upstream.edit { it.withEvent(RUNNER, oldPlanRun()) }
            val reviewed = recoveryPath.review(tab("A"))
            upstream.script(
                "DELETE",
                route = "/athlete/$RUNNER/events/$eventId",
                times = IntervalsClient.MAX_ATTEMPTS,
                behavior = Faults.serverError(503),
            )
            val pending =
                assertIs<CreateResult.Failure>(
                    withWriter(recoveryPath) { writer ->
                        writer.write(PlanReplacePath.folder(replacementStart), CreateMode.CREATE_AND_APPLY, RUNNER, reviewed)
                    },
                )
            val pendingId = assertNotNull(pending.pendingWriteId)
            assertEquals(replacementStart, storedPlanWrites(this).single().replacementStartDate)
            val deletesBeforeRecovery = upstream.writes().count { it.method == "DELETE" }
            upstream.clearScripts()
            upstream.edit { it.editEvent(RUNNER, eventId) { event -> event.copy(startDateLocal = beforeStart) } }

            val result =
                assertIs<CreateResult.Failure>(
                    withWriter(recoveryPath, tab = tab("Recovery")) { it.resume(pendingId, retryUnresolved = true) },
                )
            assertEquals(pendingId, result.pendingWriteId)
            assertEquals(deletesBeforeRecovery, upstream.writes().count { it.method == "DELETE" })
            assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == eventId })
        }
    }

    /** Another tab's write is running: abandoning it from here is refused and changes nothing, and that write finishes. */
    suspend fun abandonWaitsForALiveWrite() {
        for (pause in listOf(1, 4)) {
            scenario {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, skip = pause, behavior = Faults.pause(entered, release))
                coroutineScope {
                    val running = async { withWriter(path) { write(it) } }
                    try {
                        entered.await()
                        val before = storedPlanWrites(this@scenario).single()
                        val result = withWriter(path, tab = tab("B")) { it.abandon(before.id) }
                        assertEquals(PlanAbandonResult.Busy, result, "request ${pause + 1}: a running write was abandoned")
                        assertEquals(listOf(before), storedPlanWrites(this@scenario))
                    } finally {
                        release.complete(Unit)
                    }
                    assertIs<CreateResult.Success>(running.await())
                }
                path.verifySucceeded(this, path.review(tab("A")))
            }
        }
    }

    /**
     * A crashed tab's workout POST is still in flight: abandoning says it may still arrive and that the folder is
     * partial, releases the write and sends nothing, then or after the request lands.
     */
    suspend fun abandonWhileACrashedRequestIsInFlight() =
        scenario {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, skip = 1, behavior = Faults.pause(entered, release))
            try {
                var inFlight = -1
                coroutineScope {
                    val crashed = launch { withWriter(path) { write(it) } }
                    entered.await()
                    inFlight = upstream.exchanges.last { it.request.isWrite }.sequence
                    crashed.cancelAndJoin()
                }
                val id = storedPlanWrites(this).single().id
                val abandoned =
                    assertIs<PlanAbandonResult.Abandoned>(retryUntilFree { withWriter(path, tab = tab("B")) { it.abandon(id) } })
                assertTrue("may still arrive" in abandoned.message, abandoned.message)
                assertTrue(PlanWriter.PARTIAL_FOLDER_NOTICE in abandoned.message, abandoned.message)
                assertTrue(storedPlanWrites(this).isEmpty())
                release.complete(Unit)
                assertTrue(eventually { upstream.exchanges[inFlight].landed })
                // Once the request lands, the abandoned write is gone: Check again finds nothing to finish and sends nothing.
                val sent = upstream.writes().size
                val checked = assertIs<CreateResult.Failure>(withWriter(path, tab = tab("C")) { it.resume(id) })
                assertEquals(PlanWriter.NOT_PENDING, checked.message)
                assertEquals(sent, upstream.writes().size, "An abandoned write was resumed")
                val folder =
                    upstream.state.folders
                        .getValue(COACH)
                        .values
                        .single { it.name == PlanReplacePath.FOLDER_NAME }
                assertNull(storedPreferences()?.plans?.get(folder.id.toString()), "A partial folder was given a plan record")
            } finally {
                release.complete(Unit)
            }
        }

    /** The write changed in another tab between reading and releasing it: abandoning refuses and keeps it. */
    suspend fun abandonRefusesAWriteThatChanged() =
        scenario {
            val id = unresolvedApply()
            val changing = PlanReplacePath(recovery = { journal, _ -> ChangesBeforeFinish(BrowserPlanWriteRecovery(journal)) })
            val result = assertIs<PlanAbandonResult.Failure>(withWriter(changing) { it.abandon(id) })
            assertEquals(PlanWriter.PENDING_CHANGED, result.message)
            assertEquals(1, storedPlanWrites(this).size)
        }

    /** A complete folder's record can't be stored before abandoning it: the write is kept. */
    suspend fun abandonKeepsTheWriteWhenItsRecordCantBeStored() =
        scenario {
            val id = unresolvedApply()
            val result = assertIs<PlanAbandonResult.Failure>(withWriter(path, { FailingUpdates(it, 1) }) { it.abandon(id) })
            assertTrue("still kept" in result.message, result.message)
            assertEquals(listOf(id), storedPlanWrites(this).map { it.id })
        }

    /** The folder POST was refused, and the only folder of that name starts on another day: nothing is adopted. */
    suspend fun checkAgainIgnoresAFolderOfAnotherStart() =
        unresolvedThenChecked(folderRequest = true, expected = PlanWriter.NOT_FOUND) {
            it.withFolder(
                COACH,
                FolderDto(USER_FOLDER, PlanReplacePath.FOLDER_NAME, "PLAN", "${TODAY.plus(7, DateTimeUnit.DAY)}T00:00:00", COACH),
            )
        }

    /** The folder POST landed unanswered, and another folder of that name and start exists too: neither is adopted. */
    suspend fun checkAgainAdoptsNoneOfSeveralFolders() =
        unresolvedThenChecked(folderRequest = true, landed = true, expected = "several folders") { userFolder(it) }

    /** The user's own folder of that name and start already holds a workout: it is not taken for this write's. */
    suspend fun checkAgainLeavesAFolderWithWorkouts() =
        unresolvedThenChecked(folderRequest = true, expected = "already holds a plan") {
            userFolder(it).withWorkout(COACH, WorkoutDto(USER_WORKOUT, USER_FOLDER, 2, "Their run", "- 5km Z2 Pace", "Run"))
        }

    /** An empty folder of that name and start is the athlete's applied plan: it is not taken for this write's. */
    suspend fun checkAgainLeavesAnAppliedFolder() =
        unresolvedThenChecked(folderRequest = true, expected = "already holds a plan") {
            userFolder(it).withAppliedPlan(RUNNER, AppliedPlan(USER_FOLDER, TODAY.toString()))
        }

    /** An empty folder of that name and start has a plan record: it is not taken for this write's. */
    suspend fun checkAgainLeavesARecordedFolder() =
        unresolvedThenChecked(
            folderRequest = true,
            expected = "already holds a plan",
            history = {
                BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH).updateScoped(
                    setOf(PreferenceResources.plan(USER_FOLDER.toString())),
                ) { it.copy(plans = it.plans + (USER_FOLDER.toString() to PlanRecord(USER_FOLDER, COACH, RUNNER, MethodId.DANIELS.name))) }
            },
        ) { userFolder(it) }

    /** The first workout POST was refused, and another workout appeared in the new folder: it is not adopted. */
    suspend fun checkAgainLeavesAnotherWorkout() =
        unresolvedThenChecked(folderRequest = false, expected = "holds other workouts") { state ->
            val folder =
                state.folders
                    .getValue(COACH)
                    .values
                    .single { it.name == PlanReplacePath.FOLDER_NAME }
            state.withWorkout(COACH, WorkoutDto(USER_WORKOUT, folder.id, 5, "Their run", "- 5km Z2 Pace", "Run"))
        }

    /**
     * Another workout of the replaced plan appears after the replace was confirmed: only the confirmed ones are
     * removed, as the prompt counted.
     */
    suspend fun removesOnlyTheConfirmedWorkouts() =
        scenario {
            val reviewed = path.review(tab("A"))
            upstream.edit {
                it.withEvent(
                    RUNNER,
                    EventDto(
                        id = UNCONFIRMED_EVENT,
                        category = "WORKOUT",
                        startDateLocal = "${TODAY.plus(3, DateTimeUnit.DAY)}T00:00:00",
                        name = "Added after the prompt",
                        planFolderId = PLAN_FOLDER,
                        planWorkoutId = 5_005L,
                        type = "Run",
                    ),
                )
            }
            assertIs<CreateResult.Success>(
                withWriter(path) { it.write(PlanReplacePath.folder(), CreateMode.CREATE_AND_APPLY, RUNNER, reviewed) },
            )
            val deleted = upstream.writes().filter { it.method == "DELETE" }.map { it.route.substringAfterLast('/').toLong() }
            assertEquals(reviewed.eventIds.sorted(), deleted.sorted(), "deleted an event the user didn't confirm")
            assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == UNCONFIRMED_EVENT })
        }

    /** Each way the new plan can read back changed after its last write keeps the write pending. */
    suspend fun readBackMismatchesKeepTheWrite() {
        val edits: List<Pair<String, (UpstreamState, Long) -> UpstreamState>> =
            listOf(
                "renamed" to { s, f ->
                    s.withFolder(
                        COACH,
                        s.folders
                            .getValue(COACH)
                            .getValue(f)
                            .copy(name = "Renamed elsewhere"),
                    )
                },
                "workout deleted" to { s, f -> s.withoutWorkout(COACH, s.workoutsOf(COACH, f).first().id) },
                "workout moved" to { s, f -> s.editWorkout(COACH, s.workoutsOf(COACH, f).first().id) { it.copy(day = 5) } },
                "workout added" to
                    { s, f -> s.withWorkout(COACH, WorkoutDto(USER_WORKOUT, f, 2, "Added elsewhere", "- 3km Z2 Pace", "Run")) },
            )
        for ((change, edit) in edits) {
            scenario {
                val rule =
                    upstream.script(
                        ANY_WRITE,
                        skip = PlanReplacePath.WRITES - 1,
                        behavior =
                            Faults.externalEditAfter { state ->
                                edit(
                                    state,
                                    state.folders
                                        .getValue(COACH)
                                        .values
                                        .single { it.name == PlanReplacePath.FOLDER_NAME }
                                        .id,
                                )
                            },
                    )
                val result = assertIs<CreateResult.Failure>(withWriter(path) { write(it) }, "$change: read back as written")
                assertEquals(1, rule.applied)
                assertEquals(PlanWriter.READ_BACK_CALL, result.failedCall, change)
                assertNotNull(result.pendingWriteId, change)
                assertEquals(1, storedPlanWrites(this).size, change)
            }
        }
    }

    /** Another plan is applied while the workouts are sent: the apply is not sent and the write is closed. */
    suspend fun appliedPlanChangingDuringTheWorkoutsClosesTheWrite() =
        scenario {
            val result =
                assertIs<CreateResult.Failure>(
                    pausedAt(
                        1,
                        { it.withAppliedPlan(RUNNER, AppliedPlan(OTHER_FOLDER, TODAY.toString())) },
                    ) { withWriter(path) { write(it) } },
                )
            assertTrue("was not sent (the applied plan changed" in result.message, result.message)
            assertNull(result.pendingWriteId)
            assertTrue(upstream.writes().none { it.method == "PUT" }, "The apply was sent")
            assertTrue(storedPlanWrites(this).isEmpty())
        }

    /** The athlete's time zone is gone once the plan is applied: nothing is removed, and the result says so. */
    suspend fun unknownTimeZoneAfterTheApplyRemovesNothing() =
        scenario {
            val result =
                assertIs<CreateResult.Success>(
                    pausedAt(4, { it.withAthlete(it.athletes.getValue(RUNNER).copy(timezone = null)) }) { withWriter(path) { write(it) } },
                )
            assertEquals(PlanWriter.TIMEZONE_UNKNOWN, result.deleteFailure)
            assertTrue(upstream.writes().none { it.method == "DELETE" }, "A workout was removed without the athlete's time zone")
            assertTrue(storedPlanWrites(this).isEmpty())
        }

    /**
     * The first removal landed unanswered, and the write is checked again on a later day, or once the athlete ran the
     * other replaced workout today: it has passed, so it is kept.
     */
    suspend fun resumedOnALaterDayRemovesNothingThatPassed() {
        val days = listOf(LocalDate(2026, 12, 14) to false, LocalDate(2026, 12, 13) to true)
        for ((later, ran) in days) {
            val resumed = PlanReplacePath()
            scenario {
                val reviewed = resumed.review(tab("A"))
                upstream.script(ANY_WRITE, skip = 5, behavior = Faults.landThenFail(502))
                assertNotNull(assertIs<CreateResult.Failure>(withWriter(resumed) { write(it) }).pendingWriteId)
                resumed.day.today = later
                resumed.day.ranToday = ran
                val result = assertIs<CreateResult.Success>(checkAgain(resumed), "$later")
                assertEquals(PlanWriter.keptReplaced(1), result.deleteFailure, "$later")
                assertEquals(1, upstream.writes().count { it.method == "DELETE" }, "$later: a passed workout was removed")
                assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == reviewed.eventIds.max() }, "$later")
                assertTrue(storedPlanWrites(this).isEmpty())
            }
        }
    }

    /**
     * The first removal landed unanswered, and the athlete's time zone is gone at Check again: nothing more is removed,
     * and the result says only the workout left wasn't deleted.
     */
    suspend fun resumedWithoutATimeZoneRemovesNothingMore() =
        scenario {
            val reviewed = path.review(tab("A"))
            upstream.script(ANY_WRITE, skip = 5, behavior = Faults.landThenFail(502))
            assertNotNull(assertIs<CreateResult.Failure>(withWriter(path) { write(it) }).pendingWriteId)
            upstream.clearScripts()
            upstream.edit { it.withAthlete(it.athletes.getValue(RUNNER).copy(timezone = null)) }
            val result = checkAgain()
            assertEquals(1, upstream.writes().count { it.method == "DELETE" }, "A workout was removed without the athlete's time zone")
            assertEquals(PlanWriter.keptNoTimeZone(1), assertIs<CreateResult.Success>(result).deleteFailure)
            assertTrue(upstream.state.eventsOf(RUNNER).any { it.id == reviewed.eventIds.max() })
            assertTrue(storedPlanWrites(this).isEmpty())
        }

    /** The first removal landed unanswered, and reading the calendar fails as the removals are checked again. */
    suspend fun removalRecheckFailingToReadEventsSendsNothingMore() =
        scenario {
            upstream.script(ANY_WRITE, skip = 5, behavior = Faults.landThenFail(502))
            withWriter(path) { write(it) }
            upstream.clearScripts()
            // Check again's own read finds the removal landed; the recheck's read after it fails.
            upstream.script("GET", route = "/athlete/$RUNNER/events", skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
            val result = assertIs<CreateResult.Failure>(checkAgain())
            assertNotNull(result.pendingWriteId)
            assertTrue("nothing more was removed" in result.message, result.message)
            assertEquals(1, upstream.writes().count { it.method == "DELETE" })
            assertEquals(1, storedPlanWrites(this).size)
        }

    /** The first removal landed unanswered, and the safety history can't be read as the removals are checked again. */
    suspend fun removalRecheckFailingToReadHistorySendsNothingMore() =
        scenario {
            upstream.script(ANY_WRITE, skip = 5, behavior = Faults.landThenFail(502))
            withWriter(path) { write(it) }
            upstream.clearScripts()
            val result =
                assertIs<CreateResult.Failure>(
                    withWriter(path, { FailingLoads(it, 1) }, tab("Recovery")) { it.resume(storedPlanWrites(this).single().id) },
                )
            assertEquals(PREFERENCES_CALL, result.failedCall)
            assertNotNull(result.pendingWriteId)
            assertTrue("nothing more was removed" in result.message, result.message)
            assertEquals(1, upstream.writes().count { it.method == "DELETE" })
            assertEquals(1, storedPlanWrites(this).size)
        }

    /**
     * The first removal was refused, and the user allows it again on a later day, once its workout has passed: it is
     * not sent again, and the write keeps it reserved, as the first DELETE may still arrive.
     */
    suspend fun removalSentAgainOnALaterDayIsNotSent() {
        val later = PlanReplacePath()
        scenario {
            upstream.script(ANY_WRITE, skip = 5, behavior = Faults.serverError(500))
            val id = assertNotNull(assertIs<CreateResult.Failure>(withWriter(later) { write(it) }).pendingWriteId)
            upstream.clearScripts()
            later.day.today = LocalDate(2026, 12, 9)
            val sent = upstream.writes().size
            val retried = assertIs<CreateResult.Failure>(withWriter(later, tab = tab("Recovery")) { it.resume(id, retryUnresolved = true) })
            assertEquals(sent, upstream.writes().size, "A removal was sent again after its day passed")
            assertEquals(id, retried.pendingWriteId)
            assertTrue(PlanWriter.NOT_SENT_AGAIN_PASSED in retried.message, retried.message)
            assertTrue(storedPlanWrites(this).single().sent, "The unresolved removal is no longer recorded as sent")
        }
    }

    /**
     * The user sends an unresolved removal again while it is still removable, but the removals' recheck then keeps it
     * ([keepsAll] stands in for a day changing between the two reads): it is not dropped, and the write stays unresolved.
     */
    suspend fun removalKeptBetweenReadsStaysUnresolved() {
        val keepsAll =
            PlanReplacePath(
                matching =
                    object : PlanWriteMatching by SafePlanWriteMatching {
                        override fun kept(
                            pending: PendingPlanWrite,
                            left: List<Long>,
                            eligible: List<Long>?,
                        ) = left
                    },
            )
        scenario {
            upstream.script(ANY_WRITE, skip = 5, behavior = Faults.serverError(500))
            val id = assertNotNull(assertIs<CreateResult.Failure>(withWriter(keepsAll) { write(it) }).pendingWriteId)
            upstream.clearScripts()
            val sent = upstream.writes().size
            val retried =
                assertIs<CreateResult.Failure>(withWriter(keepsAll, tab = tab("Recovery")) { it.resume(id, retryUnresolved = true) })
            assertEquals(sent, upstream.writes().size)
            assertEquals(id, retried.pendingWriteId)
            assertTrue(PlanWriter.NOT_SENT_AGAIN_PASSED in retried.message, retried.message)
            assertTrue(storedPlanWrites(this).single().sent, "The in-doubt removal is no longer recorded as sent")
        }
    }

    /**
     * The folder POST landed unanswered, and another operation for the athlete holds its safety history: Check again
     * can't tell whether the folder is this write's, so it stays unresolved instead of failing.
     */
    suspend fun checkAgainWithHistoryHeldElsewhereStaysUnresolved() =
        scenario {
            upstream.script(ANY_WRITE, skip = 0, behavior = Faults.landThenFail(502))
            val id = assertNotNull(assertIs<CreateResult.Failure>(withWriter(path) { write(it) }).pendingWriteId)
            upstream.clearScripts()
            val threshold =
                BrowserScopedWriteIntent(
                    "threshold",
                    "threshold-change",
                    listOf(WriteReservations.threshold(RUNNER, RUN_SETTINGS + 1), BrowserPreferenceResources.athlete(RUNNER)),
                    "synthetic",
                )
            assertTrue(BrowserWriteJournal(databaseName, COACH).begin(threshold))
            val sent = upstream.writes().size
            val checked = assertIs<CreateResult.Failure>(checkAgain())
            assertEquals(PREFERENCES_CALL, checked.failedCall)
            assertEquals(id, checked.pendingWriteId)
            assertEquals(sent, upstream.writes().size)
        }

    /** The athlete runs today while an Away revision's workouts are sent: it is not applied, and the write is closed. */
    suspend fun revisionOnANewDayIsNotApplied() =
        scenario(away) {
            val reviewed = away.review(tab("A"))
            val result =
                pausedAt(1, { it.also { away.day.ranToday = true } }) {
                    withClient { client ->
                        away.writing(tab("A"), client).revisions.acceptAway(reviewed.card, reviewed.ctx, RUNNER, reviewed.token)
                    }
                }
            val refused = result as? CreateResult.Failure
            assertTrue(refused != null && refused.newDay, "The revision was applied on a new day: $result")
            assertTrue(PlanWriter.UNAPPLIED_NOTICE in refused.message, refused.message)
            assertNull(refused.pendingWriteId)
            assertTrue(upstream.writes().none { it.method == "PUT" }, "The revision was applied on a new day")
            assertTrue(storedPlanWrites(this).isEmpty())
        }

    /** A revision's apply was refused, and the user allows it again on a new day: it is not sent, and the write is kept. */
    suspend fun retriedRevisionOnANewDayIsNotSent() =
        scenario(away) {
            val reviewed = away.review(tab("A"))
            upstream.script(ANY_WRITE, skip = 2, behavior = Faults.serverError(500))
            val first =
                withClient { client ->
                    away.writing(tab("A"), client).revisions.acceptAway(reviewed.card, reviewed.ctx, RUNNER, reviewed.token)
                }
            val id = assertNotNull(assertIs<CreateResult.Failure>(first).pendingWriteId)
            away.day.ranToday = true
            val sent = upstream.writes().size
            val retried =
                assertIs<CreateResult.Failure>(withClient { away.writing(tab("A"), it).writer.resume(id, retryUnresolved = true) })
            assertEquals(id, retried.pendingWriteId)
            assertTrue("was not sent again" in retried.message, retried.message)
            assertEquals(sent, upstream.writes().size, "The apply was sent again on a new day")
        }

    /** A write left at its apply: the folder and its workouts exist, the apply was refused. Returns its id. */
    private suspend fun WriteHarness.unresolvedApply(): String {
        upstream.script(ANY_WRITE, skip = 4, behavior = Faults.serverError(500))
        val result = assertIs<CreateResult.Failure>(withWriter(path) { write(it) })
        upstream.clearScripts()
        return assertNotNull(result.pendingWriteId)
    }

    /**
     * The folder POST ([folderRequest]) or the first workout POST is refused or, when [landed], lands unanswered; then
     * [edit] changes intervals.icu and [history] the browser's safety history. Check again must stay unresolved with
     * [expected] and send nothing.
     */
    private suspend fun unresolvedThenChecked(
        folderRequest: Boolean,
        expected: String,
        landed: Boolean = false,
        history: suspend WriteHarness.() -> Unit = {},
        edit: (UpstreamState) -> UpstreamState,
    ) = scenario {
        val fault = if (landed) Faults.landThenFail(502) else Faults.serverError(500)
        upstream.script(ANY_WRITE, skip = if (folderRequest) 0 else 1, behavior = fault)
        val id = assertNotNull(assertIs<CreateResult.Failure>(withWriter(path) { write(it) }).pendingWriteId)
        upstream.clearScripts()
        upstream.edit(edit)
        history()
        val sent = upstream.writes().size
        val result = checkAgain()
        assertEquals(sent, upstream.writes().size, "Check again sent a request")
        val checked = assertIs<CreateResult.Failure>(result)
        assertEquals(id, checked.pendingWriteId)
        assertTrue(expected in checked.message, checked.message)
        assertTrue(upstream.state.workoutsOf(COACH, USER_FOLDER).size <= 1, "The user's folder was written to")
    }

    /** Runs [block], pausing the write [index] until [edit] has changed intervals.icu. */
    private suspend fun <T> WriteHarness.pausedAt(
        index: Int,
        edit: (UpstreamState) -> UpstreamState,
        block: suspend () -> T,
    ): T {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        upstream.script(ANY_WRITE, skip = index, behavior = Faults.pause(entered, release))
        return coroutineScope {
            val running = async { block() }
            entered.await()
            upstream.edit(edit)
            release.complete(Unit)
            running.await()
        }
    }

    private suspend fun WriteHarness.write(writer: PlanWriter): CreateResult =
        writer.write(PlanReplacePath.folder(), CreateMode.CREATE_AND_APPLY, RUNNER, path.review(tab("A")))

    /** **Check again** from a fresh tab on [resumed]'s writer. */
    private suspend fun WriteHarness.checkAgain(resumed: PlanReplacePath = path): CreateResult =
        withWriter(resumed, tab = tab("Recovery")) { it.resume(storedPlanWrites(this).single().id) }

    private suspend fun <T> WriteHarness.withWriter(
        writing: PlanReplacePath,
        preferences: (ScopedPreferencesAccess) -> PreferencesAccess = { it },
        tab: HarnessTab = tab("A"),
        block: suspend WriteHarness.(PlanWriter) -> T,
    ): T = withClient { client -> block(writing.writer(tab, client, preferences)) }

    private suspend fun <T> WriteHarness.withClient(block: suspend (IntervalsClient) -> T): T {
        val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        try {
            return block(client)
        } finally {
            client.close()
        }
    }

    private suspend fun retryUntilFree(attempt: suspend () -> PlanAbandonResult): PlanAbandonResult {
        var result: PlanAbandonResult = PlanAbandonResult.Busy
        eventually {
            result = attempt()
            result != PlanAbandonResult.Busy
        }
        return result
    }

    private fun userFolder(state: UpstreamState) =
        state.withFolder(
            COACH,
            FolderDto(
                USER_FOLDER,
                PlanReplacePath.FOLDER_NAME,
                "PLAN",
                "${TODAY}T00:00:00",
                COACH,
                PlanDetailsBlock.descriptionFor(PlanReplacePath.folder().record(1), null),
            ),
        )

    private suspend fun scenario(
        seeding: WritePathUnderTest<*> = path,
        block: suspend WriteHarness.() -> Unit,
    ) = withWriteHarness(seeding.upstream()) {
        seeding.seed(this)
        block()
    }

    private companion object {
        /** Synthetic ids for the user's own folder and workout, made elsewhere, and a workout added after the prompt. */
        const val USER_FOLDER = 7_001L
        const val USER_WORKOUT = 7_002L
        const val UNCONFIRMED_EVENT = 7_003L
    }
}
