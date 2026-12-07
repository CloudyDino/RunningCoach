package com.runningcoach.testing

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamState
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Test-only reference write path used to exercise [WritePathMatrix] before the real services are ported. It swaps two
 * planned workout events (two PUTs, so partial failure is real) using only what already exists for the browser: the
 * in-tab [com.runningcoach.app.WriteCoordinator], [com.runningcoach.app.BrowserWriteGuard] and [BrowserPreferencesStore],
 * with upstream calls through `fetch`. It records both moves durably before writing, writes only events not yet at
 * their target (so a retry reconciles), and verifies by read-back. It is not the production move or swap.
 *
 * [unsafe] switches on one deliberately unsafe behaviour; [WritePathMatrixSelfTest] proves the matrix catches each.
 */
internal class ReferenceSwapWrite(
    private val unsafe: Unsafe? = null,
) : WritePathUnderTest<List<EventDto>> {
    enum class Unsafe {
        NO_STALE_CHECK,
        IN_TAB_LOCK_ONLY,
        NO_READ_BACK,
        THROWS_ON_READ_BACK_MISMATCH,
        RECORDS_ONLY_AFTER_WRITING,
        RECORDS_IN_FINALLY,
        MISSING_HISTORY_AS_EMPTY,
        SERVER_ERROR_AS_FAILED,
        TRANSPORT_FAILURE_AS_FAILED,
        PARTIAL_WRITE_AS_FAILED,
        IGNORES_PERSISTENCE_FAILURE,
    }

    override val athleteId = RUNNER
    private val credential = SyntheticIntervals.apiKeyCredential

    /** Event id to the date it moves to: the two plan workouts on 8 and 13 December trade places. */
    private val targets = mapOf(6_004L to "2026-12-13T00:00:00", 6_005L to "2026-12-08T00:00:00")

    override suspend fun seed(harness: WriteHarness) =
        harness.seedPreferences(
            AppPreferences(
                ownerAthleteId = COACH,
                coachedAthleteIds = listOf(RUNNER, BLOCKING_RUNNER),
                plans = mapOf("$PLAN_FOLDER" to PlanRecord(PLAN_FOLDER, COACH, RUNNER, "DANIELS")),
            ),
        )

    override suspend fun review(tab: HarnessTab): List<EventDto> = readEvents()

    override suspend fun write(
        tab: HarnessTab,
        reviewed: List<EventDto>,
    ): WriteOutcome {
        var entered = false
        return try {
            val run: suspend () -> WriteOutcome = {
                entered = true
                writeGuarded(tab, reviewed)
            }
            val inTabOnly = unsafe == Unsafe.IN_TAB_LOCK_ONLY
            if (inTabOnly) tab.coordinator.runOrBusy(athleteId, WriteOutcome.BUSY, run) else tab.guarded(athleteId, WriteOutcome.BUSY, run)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the cross-tab guard itself may fail here (Web Locks unavailable): fail closed.
            if (entered) throw e
            WriteOutcome.BLOCKED
        }
    }

    private suspend fun writeGuarded(
        tab: HarnessTab,
        reviewed: List<EventDto>,
    ): WriteOutcome {
        // Missing, unreadable or corrupt safety history is never treated as empty.
        val loaded = attemptOrNull { tab.store.load(COACH) }
        val trustsEmptyHistory = loaded == null && unsafe == Unsafe.MISSING_HISTORY_AS_EMPTY
        val snapshot =
            loaded ?: if (trustsEmptyHistory) BrowserPreferencesStore.Snapshot("", emptyHistory()) else return WriteOutcome.BLOCKED
        if ("$PLAN_FOLDER" !in snapshot.preferences.plans) return WriteOutcome.BLOCKED
        val fresh = attemptOrNull { readEvents() } ?: return WriteOutcome.FAILED
        if (fresh != reviewed && unsafe != Unsafe.NO_STALE_CHECK) return WriteOutcome.STALE

        // Record both moves before writing, so a crash or lost response leaves them protected and reconcilable.
        if (unsafe == Unsafe.RECORDS_IN_FINALLY) {
            // Survives coroutine cancellation, but a real tab crash runs no code at all.
            return try {
                writeAndVerify(tab, fresh, undoOnRejection = false)
            } finally {
                withContext(NonCancellable) { record(tab, snapshot) }
            }
        }
        var recorded = snapshot
        if (unsafe != Unsafe.RECORDS_ONLY_AFTER_WRITING) {
            val ignoresFailure = unsafe == Unsafe.IGNORES_PERSISTENCE_FAILURE || trustsEmptyHistory
            recorded = record(tab, snapshot) ?: if (ignoresFailure) snapshot else return WriteOutcome.FAILED
        }

        val outcome = writeAndVerify(tab, fresh, undoOnRejection = true)
        if (unsafe == Unsafe.RECORDS_ONLY_AFTER_WRITING && outcome == WriteOutcome.SUCCEEDED) {
            record(tab, recorded) ?: return WriteOutcome.UNCERTAIN
        }
        return outcome
    }

    /** Writes every event not yet at its target, then verifies by read-back. */
    private suspend fun writeAndVerify(
        tab: HarnessTab,
        fresh: List<EventDto>,
        undoOnRejection: Boolean,
    ): WriteOutcome {
        var landedHere = false
        for (event in fresh.filter { it.startDateLocal != targets.getValue(it.id) }) {
            val body =
                EventUpdateDto(
                    startDateLocal = targets.getValue(event.id),
                    planFolderId = event.planFolderId,
                    planWorkoutId = event.planWorkoutId,
                )
            val response =
                try {
                    fetchUpstream(
                        "PUT",
                        "/athlete/$athleteId/events/${event.id}",
                        credential,
                        IntervalsJson.encodeToString(EventUpdateDto.serializer(), body),
                    )
                } catch (e: UpstreamTransportFailure) {
                    return if (unsafe == Unsafe.TRANSPORT_FAILURE_AS_FAILED) WriteOutcome.FAILED else WriteOutcome.UNCERTAIN
                }
            if (!response.isSuccess) {
                return when {
                    landedHere && unsafe != Unsafe.PARTIAL_WRITE_AS_FAILED -> WriteOutcome.UNCERTAIN
                    response.status >= 500 && unsafe != Unsafe.SERVER_ERROR_AS_FAILED -> WriteOutcome.UNCERTAIN
                    response.status in 400..499 && unsafe != Unsafe.PARTIAL_WRITE_AS_FAILED -> WriteOutcome.UNCERTAIN
                    // The unsafe variant assumes a rejected request could not have landed.
                    undoOnRejection -> if (unrecord(tab)) WriteOutcome.FAILED else WriteOutcome.UNCERTAIN
                    else -> WriteOutcome.FAILED
                }
            }
            landedHere = true
        }
        if (unsafe == Unsafe.NO_READ_BACK) return WriteOutcome.SUCCEEDED

        val readBack = attemptOrNull { readEvents() }
        val verified = readBack != null && readBack.all { it.startDateLocal == targets.getValue(it.id) }
        if (!verified && unsafe == Unsafe.THROWS_ON_READ_BACK_MISMATCH) throw UnexpectedReadBack()
        return if (verified) WriteOutcome.SUCCEEDED else WriteOutcome.UNCERTAIN
    }

    /** Adds both moves to the plan record; null when they could not be stored. Already-recorded moves are kept. */
    private suspend fun record(
        tab: HarnessTab,
        snapshot: BrowserPreferencesStore.Snapshot,
    ): BrowserPreferencesStore.Snapshot? {
        val plan = snapshot.preferences.plans.getValue("$PLAN_FOLDER")
        if (plan.movedEvents.keys.containsAll(targets.keys)) return snapshot
        val moved = plan.copy(movedEvents = plan.movedEvents + movedRecords())
        val updated = snapshot.preferences.copy(plans = snapshot.preferences.plans + ("$PLAN_FOLDER" to moved))
        return if (attemptOrNull { tab.store.replace(snapshot, updated) } == true) attemptOrNull { tab.store.load(COACH) } else null
    }

    private suspend fun unrecord(tab: HarnessTab): Boolean {
        val current = attemptOrNull { tab.store.load(COACH) } ?: return false
        val plan = current.preferences.plans.getValue("$PLAN_FOLDER")
        val restored = plan.copy(movedEvents = plan.movedEvents - targets.keys)
        return attemptOrNull {
            tab.store.replace(current, current.preferences.copy(plans = current.preferences.plans + ("$PLAN_FOLDER" to restored)))
        } == true
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: List<EventDto>,
    ): UpstreamState = state.editEvent(athleteId, 6_004L) { it.copy(startDateLocal = "2026-12-12T00:00:00") }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: List<EventDto>,
    ) {
        targets.forEach { (id, date) ->
            assertEquals(
                date,
                harness.upstream.state
                    .event(athleteId, id)
                    .startDateLocal,
            )
        }
        verifyUncertainRecorded(harness, reviewed)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: List<EventDto>,
    ) {
        val plan = checkNotNull(harness.storedPreferences()) { "No stored safety history" }.plans.getValue("$PLAN_FOLDER")
        assertTrue(plan.movedEvents.entries.containsAll(movedRecords().entries), "Moves are not recorded: ${plan.movedEvents}")
    }

    private fun movedRecords(): Map<Long, MovedEventRecord> =
        SyntheticIntervals
            .state()
            .eventsOf(RUNNER)
            .filter { it.id in targets }
            .associate { it.id to MovedEventRecord(checkNotNull(it.planWorkoutId), athleteId) }

    private fun emptyHistory() =
        AppPreferences(
            ownerAthleteId = COACH,
            plans =
                mapOf(
                    "$PLAN_FOLDER" to PlanRecord(PLAN_FOLDER, COACH, RUNNER, "DANIELS"),
                ),
        )

    private suspend fun readEvents(): List<EventDto> {
        val response = fetchUpstream("GET", "/athlete/$athleteId/events?oldest=2026-11-01&newest=2026-12-31", credential)
        check(response.isSuccess) { "GET events answered ${response.status}" }
        val events = IntervalsJson.decodeFromString(ListSerializer(EventDto.serializer()), response.body).filter { it.id in targets }
        check(events.size == targets.size) { "Swapped events are missing" }
        return events
    }

    /** Thrown only by [Unsafe.THROWS_ON_READ_BACK_MISMATCH]. */
    class UnexpectedReadBack : Exception("Unexpected read-back")

    private suspend fun <T> attemptOrNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
}
