package com.runningcoach.testing

import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.BrowserSpanChangeRecovery
import com.runningcoach.app.BrowserSpanCreateRecovery
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.SelectedAthleteSession
import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.WriteAccess
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AvailabilityChangeWritePathTest {
    @Test
    fun editsAndDeletionsPassTheWritePathFaultMatrix() =
        runHarnessTest {
            for (delete in listOf(false, true)) {
                val matrix = WritePathMatrix(AvailabilityChangePath(delete))
                matrix.succeeds()
                matrix.concurrentWritesInTwoTabsCannotOverlap()
                matrix.staleReviewIsRefusedWithoutWriting()
                matrix.readBackMismatchIsUncertain()
                matrix.everyRejectedWriteIsJudgedByWhatLanded()
                matrix.everyLandedWriteWithALostResponseIsReconciledOrUncertain()
                matrix.crashAfterCommitIsRecordedAndReconciled()
                matrix.persistenceFailureIsNeverSuccess()
                matrix.unavailableStorageBlocksEveryWrite()
                matrix.corruptSafetyHistoryBlocksEveryWrite()
                matrix.missingSafetyHistoryBlocksEveryWrite()
                matrix.unavailableWebLocksBlockEveryWrite()
            }
        }
}

internal class AvailabilityChangePath(
    private val delete: Boolean,
) : WritePathUnderTest<CalendarSpan> {
    override val athleteId: String = RUNNER

    override suspend fun seed(harness: WriteHarness) {
        harness.seedPreferences(AppPreferences(ownerAthleteId = COACH))
    }

    override suspend fun review(tab: HarnessTab): CalendarSpan {
        val event =
            tab.harness.upstream.state
                .eventsOf(RUNNER)
                .firstOrNull { it.id == HOLIDAY_EVENT }
        return event?.let { EventSpans.spans(listOf(DtoMapping.event(it))).single() }
            ?: requireNotNull(
                BrowserSpanChangeRecovery(BrowserWriteJournal(tab.harness.databaseName, COACH)).find(RUNNER, HOLIDAY_EVENT),
            ).shown
    }

    override suspend fun write(
        tab: HarnessTab,
        reviewed: CalendarSpan,
    ): WriteOutcome {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            val journal = BrowserWriteJournal(tab.harness.databaseName, COACH)
            val session =
                object : SelectedAthleteSession {
                    override val client = client
                    override val selectedAthleteId = MutableStateFlow(RUNNER)
                    override val selectionEpoch = 0L
                    override val writes: WriteAccess = BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)
                }
            val service = AvailabilityService(session, BrowserSpanCreateRecovery(journal), BrowserSpanChangeRecovery(journal))
            val result =
                if (delete) {
                    service.remove(reviewed, RUNNER, 0)
                } else {
                    service.update(reviewed, fields(reviewed), RUNNER, 0)
                }
            when (result) {
                is SpanWriteResult.Saved, SpanWriteResult.Removed -> WriteOutcome.SUCCEEDED
                is SpanWriteResult.Unconfirmed -> WriteOutcome.UNCERTAIN
                SpanWriteResult.Busy -> WriteOutcome.BUSY
                is SpanWriteResult.Changed, SpanWriteResult.Gone -> WriteOutcome.STALE
                is SpanWriteResult.NotWritable -> WriteOutcome.BLOCKED
                is SpanWriteResult.Failure -> WriteOutcome.FAILED
                else -> WriteOutcome.BLOCKED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            WriteOutcome.BLOCKED
        } finally {
            client.close()
        }
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: CalendarSpan,
    ): UpstreamState {
        val existing = state.eventsOf(RUNNER).firstOrNull { it.id == reviewed.eventId }
        return if (existing != null) {
            state.editEvent(RUNNER, reviewed.eventId) { it.copy(name = "Changed elsewhere") }
        } else {
            state.withEvent(
                RUNNER,
                EventDto(
                    id = reviewed.eventId,
                    category = reviewed.kind.name,
                    startDateLocal = "${reviewed.first}T00:00:00",
                    name = "Changed elsewhere",
                    trainingAvailability = reviewed.availability.name,
                ),
            )
        }
    }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: CalendarSpan,
    ) {
        val event =
            harness.upstream.state
                .eventsOf(RUNNER)
                .firstOrNull { it.id == reviewed.eventId }
        if (delete) assertEquals(null, event) else assertEquals("Updated synthetic holiday", event?.name)
        assertTrue(BrowserWriteJournal(harness.databaseName, COACH).pending().isEmpty())
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarSpan,
    ) {
        assertEquals(1, BrowserSpanChangeRecovery(BrowserWriteJournal(harness.databaseName, COACH)).pending(RUNNER).size)
    }

    private fun fields(shown: CalendarSpan): SpanFields =
        SpanFields(
            category = AvailabilityCategory.valueOf(shown.kind.name),
            first = shown.first,
            last = shown.last,
            availability = shown.availability,
            capSec = shown.capSec,
            name = "Updated synthetic holiday",
            note = shown.note,
        )
}
