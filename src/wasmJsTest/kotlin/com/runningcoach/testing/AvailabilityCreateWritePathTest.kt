package com.runningcoach.testing

import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.BrowserSpanCreateRecovery
import com.runningcoach.app.BrowserWriteCoordinator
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
import com.runningcoach.domain.Availability
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exercises the production availability service and journal through the shared write-path fault matrix. */
class AvailabilityCreateWritePathTest {
    @Test
    fun availabilityCreatePassesTheWritePathMatrix() = runHarnessTest { WritePathMatrix(AvailabilityCreatePath()).runAll() }
}

private class AvailabilityCreatePath : WritePathUnderTest<SpanFields> {
    override val athleteId: String = RUNNER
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

    override suspend fun seed(harness: WriteHarness) {
        harness.seedPreferences(AppPreferences(ownerAthleteId = COACH))
    }

    override suspend fun review(tab: HarnessTab): SpanFields = fields

    override suspend fun write(
        tab: HarnessTab,
        reviewed: SpanFields,
    ): WriteOutcome {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            val journal = BrowserWriteJournal(tab.harness.databaseName, COACH)
            val recovery = BrowserSpanCreateRecovery(journal)
            val session =
                object : SelectedAthleteSession {
                    override val client = client
                    override val selectedAthleteId = MutableStateFlow(RUNNER)
                    override val selectionEpoch = 0L
                    override val writes: WriteAccess = BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)
                }
            val service = AvailabilityService(session, recovery)
            val recheck = journal.pending().isNotEmpty()
            val result =
                if (!recheck) {
                    service.create(reviewed, RUNNER, 0, INTENT)
                } else {
                    service.recheck(reviewed, RUNNER, 0, INTENT)
                }
            when (result) {
                is SpanWriteResult.Saved -> WriteOutcome.SUCCEEDED
                // A fresh check that finds the create by its own match key, changed since, has settled it for review.
                is SpanWriteResult.Changed -> if (recheck) WriteOutcome.SUCCEEDED else WriteOutcome.STALE
                is SpanWriteResult.Unconfirmed -> WriteOutcome.UNCERTAIN
                SpanWriteResult.Busy -> WriteOutcome.BUSY
                SpanWriteResult.AlreadyThere -> WriteOutcome.STALE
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
        reviewed: SpanFields,
    ): UpstreamState {
        val existing = state.eventsOf(RUNNER).firstOrNull { it.name == reviewed.name && it.startDateLocal.startsWith("${reviewed.first}") }
        return if (existing == null) {
            state.withEvent(
                RUNNER,
                EventDto(
                    id = 9001,
                    category = "HOLIDAY",
                    startDateLocal = "${reviewed.first}T00:00:00",
                    endDateLocal = "2027-01-18T00:00:00",
                    name = reviewed.name,
                    trainingAvailability = "UNAVAILABLE",
                ),
            )
        } else {
            state.editEvent(RUNNER, existing.id) { it.copy(name = "Changed elsewhere") }
        }
    }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: SpanFields,
    ) {
        // Exactly one event carries a match key: the create, never a duplicate. A read-back mismatch scenario renames it.
        val created =
            harness.upstream.state
                .eventsOf(RUNNER)
                .filter { it.externalId != null }
        assertEquals(1, created.size)
        assertTrue(created.single().name in setOf(reviewed.name, "Changed elsewhere"))
        assertTrue(BrowserWriteJournal(harness.databaseName, COACH).pending().isEmpty())
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: SpanFields,
    ) {
        assertEquals(
            1,
            BrowserWriteJournal(harness.databaseName, COACH)
                .pending()
                .count { it.operation == "availability-create" },
        )
    }

    private companion object {
        const val INTENT = "synthetic-editor-intent"
    }
}
