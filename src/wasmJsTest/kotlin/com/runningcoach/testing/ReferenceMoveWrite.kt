package com.runningcoach.testing

import com.runningcoach.data.AppPreferences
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
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals

/**
 * Test-only reference write path used to exercise [WritePathMatrix] before the real services are ported. It moves one
 * planned workout event and records the move, using only what already exists for the browser: the in-tab
 * [com.runningcoach.app.WriteCoordinator], [com.runningcoach.app.BrowserWriteGuard], and
 * [com.runningcoach.data.BrowserPreferencesStore], with upstream calls through `fetch`. It is not the production
 * move: replace it with an adapter around the ported MoveService.
 */
internal class ReferenceMoveWrite(
    private val eventId: Long = 6_004,
    private val toDate: String = "2026-12-09",
) : WritePathUnderTest<EventDto> {
    override val athleteId = RUNNER
    private val credential = SyntheticIntervals.apiKeyCredential
    private val target = "${toDate}T00:00:00"

    override suspend fun seed(harness: WriteHarness) =
        harness.seedPreferences(
            AppPreferences(
                ownerAthleteId = COACH,
                coachedAthleteIds = listOf(RUNNER, BLOCKING_RUNNER),
                plans = mapOf("$PLAN_FOLDER" to PlanRecord(PLAN_FOLDER, COACH, RUNNER, "DANIELS")),
            ),
        )

    override suspend fun review(tab: HarnessTab): EventDto = checkNotNull(readEvent()) { "Event $eventId is missing" }

    override suspend fun write(
        tab: HarnessTab,
        reviewed: EventDto,
    ): WriteOutcome =
        try {
            tab.guarded(athleteId, WriteOutcome.BUSY) { writeGuarded(tab, reviewed) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The cross-tab guard is unavailable: fail closed.
            WriteOutcome.BLOCKED
        }

    private suspend fun writeGuarded(
        tab: HarnessTab,
        reviewed: EventDto,
    ): WriteOutcome {
        // Missing, unreadable or corrupt safety history is never treated as empty.
        val snapshot = attemptOrNull { tab.store.load(COACH) } ?: return WriteOutcome.BLOCKED
        val plan = snapshot.preferences.plans["$PLAN_FOLDER"] ?: return WriteOutcome.BLOCKED
        val fresh = attemptOrNull { listOf(readEvent()) } ?: return WriteOutcome.FAILED
        if (fresh.single() != reviewed) return WriteOutcome.STALE

        val body = EventUpdateDto(startDateLocal = target, planFolderId = reviewed.planFolderId, planWorkoutId = reviewed.planWorkoutId)
        val response =
            try {
                fetchUpstream(
                    "PUT",
                    "/athlete/$athleteId/events/$eventId",
                    credential,
                    IntervalsJson.encodeToString(EventUpdateDto.serializer(), body),
                )
            } catch (e: UpstreamTransportFailure) {
                return WriteOutcome.UNCERTAIN
            }
        if (!response.isSuccess) return if (response.status >= 500) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED

        val moved =
            plan.copy(
                movedEvents =
                    plan.movedEvents + (eventId to MovedEventRecord(checkNotNull(reviewed.planWorkoutId), athleteId)),
            )
        val saved =
            attemptOrNull {
                tab.store.replace(
                    snapshot,
                    snapshot.preferences.copy(
                        plans =
                            snapshot.preferences.plans + ("$PLAN_FOLDER" to moved),
                    ),
                )
            }
        // The remote move landed but is not recorded: the user must be told, never shown success.
        if (saved != true) return WriteOutcome.UNCERTAIN

        val readBack = attemptOrNull { readEvent() }
        return if (readBack?.startDateLocal == target) WriteOutcome.SUCCEEDED else WriteOutcome.UNCERTAIN
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: EventDto,
    ): UpstreamState = state.editEvent(athleteId, eventId) { it.copy(startDateLocal = "2026-12-12T00:00:00") }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: EventDto,
    ) {
        assertEquals(
            target,
            harness.upstream.state
                .event(athleteId, eventId)
                .startDateLocal,
        )
        val record = checkNotNull(harness.storedPreferences()).plans.getValue("$PLAN_FOLDER")
        assertEquals(MovedEventRecord(reviewed.planWorkoutId!!, athleteId), record.movedEvents[eventId])
        assertEquals(listOf("PUT"), harness.upstream.writes().map { it.method })
    }

    private suspend fun readEvent(): EventDto? {
        val response = fetchUpstream("GET", "/athlete/$athleteId/events?oldest=2026-11-01&newest=2026-12-31", credential)
        check(response.isSuccess) { "GET events answered ${response.status}" }
        return IntervalsJson.decodeFromString(ListSerializer(EventDto.serializer()), response.body).firstOrNull { it.id == eventId }
    }

    private suspend fun <T> attemptOrNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
}
