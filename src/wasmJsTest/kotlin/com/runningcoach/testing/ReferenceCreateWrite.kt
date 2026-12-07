package com.runningcoach.testing

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.AvailabilityEventDto
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.BrowserPreferencesCodec
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamResponse
import com.runningcoach.testing.upstream.UpstreamState
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Test-only reference for POST-based write paths. It creates one away-period HOLIDAY event, with a synthetic identity
 * in its description, and records the intent before posting. A later attempt reconciles the matching event or remains
 * uncertain without posting again. It is not the production Away flow or a claim about provider idempotency.
 *
 * [unsafe] switches on one deliberately unsafe re-POST; [WritePathMatrixSelfTest] proves the matrix catches each.
 */
internal class ReferenceCreateWrite(
    private val unsafe: Unsafe? = null,
) : WritePathUnderTest<List<EventDto>> {
    enum class Unsafe {
        /** Re-sends an unclear POST at once, without checking whether the first one landed. */
        BLIND_RETRY,

        /** Posts again even when a fresh read shows the event already exists. */
        IGNORES_EXISTING,

        /** Treats an absent event as proof that an abandoned request cannot still land. */
        RETRIES_IN_FLIGHT,
    }

    override val athleteId = RUNNER
    private val credential = SyntheticIntervals.apiKeyCredential
    private val away = AwayPeriodRecord("2027-01-10", "2027-01-12", id = "synthetic-away-period")
    private val span =
        AvailabilityEventDto(
            AvailabilityCategory.HOLIDAY,
            "2027-01-10T00:00:00",
            "2027-01-13T00:00:00",
            "Synthetic away",
            "UNAVAILABLE",
            description = "Synthetic intent: ${away.id}",
        )
    private val eventsRoute = "/athlete/$RUNNER/events"
    private val intent = "create:${away.id}"

    override suspend fun seed(harness: WriteHarness) =
        harness.seedPreferences(
            AppPreferences(
                ownerAthleteId = COACH,
                coachedAthleteIds = listOf(RUNNER),
                athletes =
                    mapOf(
                        RUNNER to AthleteSettings(),
                    ),
            ),
        )

    override suspend fun review(tab: HarnessTab): List<EventDto> = readSpan()

    override suspend fun write(
        tab: HarnessTab,
        reviewed: List<EventDto>,
    ): WriteOutcome {
        var entered = false
        return try {
            tab.guarded(athleteId, WriteOutcome.BUSY) {
                entered = true
                writeGuarded(tab, reviewed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (entered) throw e
            WriteOutcome.BLOCKED
        }
    }

    private suspend fun writeGuarded(
        tab: HarnessTab,
        reviewed: List<EventDto>,
    ): WriteOutcome {
        val records = BrowserRecordStore(tab.harness.databaseName)
        val stored = attemptOrNull { records.load() } ?: return WriteOutcome.BLOCKED
        if (stored.pending != null) {
            if (stored.pending != intent) return WriteOutcome.BLOCKED
            val preferences = attemptOrNull { BrowserPreferencesCodec.decode(stored.payload, COACH) } ?: return WriteOutcome.BLOCKED
            if (preferences.settings(RUNNER).awayPeriods.none { it == away }) return WriteOutcome.BLOCKED
            val fresh = attemptOrNull { readSpan() } ?: return WriteOutcome.UNCERTAIN
            if (fresh != reviewed) return WriteOutcome.STALE
            if (fresh.count(::hasIdentity) == 1 && fresh.any(::matches) && unsafe != Unsafe.IGNORES_EXISTING) {
                return if (attemptOrNull { records.finishPending(stored.revision, intent) } == true) {
                    WriteOutcome.SUCCEEDED
                } else {
                    WriteOutcome.UNCERTAIN
                }
            }
            if (unsafe != Unsafe.RETRIES_IN_FLIGHT && unsafe != Unsafe.IGNORES_EXISTING) return WriteOutcome.UNCERTAIN
            if (attemptOrNull { records.finishPending(stored.revision, intent) } != true) return WriteOutcome.UNCERTAIN
        }
        val snapshot = attemptOrNull { tab.store.load(COACH) } ?: return WriteOutcome.BLOCKED
        val fresh = attemptOrNull { readSpan() } ?: return WriteOutcome.FAILED
        if (fresh != reviewed) return WriteOutcome.STALE
        val identified = fresh.filter(::hasIdentity)
        if (identified.size > 1 || identified.singleOrNull()?.let { !matches(it) } == true) return WriteOutcome.BLOCKED
        val recorded = record(tab, snapshot) ?: return WriteOutcome.FAILED
        if (attemptOrNull { records.beginPending(recorded.revision, intent) } != true) return WriteOutcome.UNCERTAIN

        if (fresh.none(::matches) || unsafe == Unsafe.IGNORES_EXISTING) {
            val response = post()
            if (response == null || !response.isSuccess || !readable(response)) {
                val landed =
                    if (unsafe == Unsafe.BLIND_RETRY) {
                        post()?.let { it.isSuccess && readable(it) } ?: false
                    } else {
                        // The POST may have landed: check before doing anything else, never post again blindly.
                        attemptOrNull { readSpan() }?.any(::matches) ?: false
                    }
                if (!landed) return WriteOutcome.UNCERTAIN
            }
        }
        val readBack = attemptOrNull { readSpan() } ?: return WriteOutcome.UNCERTAIN
        if (readBack.count(::hasIdentity) != 1 || readBack.none(::matches)) return WriteOutcome.UNCERTAIN
        val pending = attemptOrNull { records.load() } ?: return WriteOutcome.UNCERTAIN
        return if (attemptOrNull { records.finishPending(pending.revision, intent) } == true) {
            WriteOutcome.SUCCEEDED
        } else {
            WriteOutcome.UNCERTAIN
        }
    }

    /** Test-only stand-in for an explicit confirmation after the user checks intervals.icu. */
    suspend fun confirmMissingAfterUserCheck(
        tab: HarnessTab,
        confirmed: Boolean,
    ): Boolean {
        if (!confirmed) return false
        return tab.guarded(athleteId, false) {
            val records = BrowserRecordStore(tab.harness.databaseName)
            val stored = attemptOrNull { records.load() } ?: return@guarded false
            if (stored.pending != intent) return@guarded false
            val preferences = attemptOrNull { BrowserPreferencesCodec.decode(stored.payload, COACH) } ?: return@guarded false
            if (preferences.settings(RUNNER).awayPeriods.none { it == away }) return@guarded false
            val events = attemptOrNull { readSpan() } ?: return@guarded false
            if (events.any(::hasIdentity)) return@guarded false
            attemptOrNull { records.finishPending(stored.revision, intent) } == true
        }
    }

    private suspend fun post(): UpstreamResponse? =
        try {
            fetchUpstream("POST", eventsRoute, credential, IntervalsJson.encodeToString(AvailabilityEventDto.serializer(), span))
        } catch (e: UpstreamTransportFailure) {
            null
        }

    private fun readable(response: UpstreamResponse): Boolean =
        try {
            IntervalsJson.decodeFromString(EventDto.serializer(), response.body)
            true
        } catch (e: IllegalArgumentException) {
            false
        }

    private suspend fun record(
        tab: HarnessTab,
        snapshot: BrowserPreferencesStore.Snapshot,
    ): BrowserPreferencesStore.Snapshot? {
        val settings = snapshot.preferences.settings(RUNNER)
        if (settings.awayPeriods.any { it.id == away.id }) return snapshot
        val updated =
            snapshot.preferences.copy(
                athletes =
                    snapshot.preferences.athletes + (RUNNER to settings.copy(awayPeriods = settings.awayPeriods + away)),
            )
        return if (attemptOrNull { tab.store.replace(snapshot, updated) } == true) attemptOrNull { tab.store.load(COACH) } else null
    }

    /** Before the event exists, adds a note in its span; once it exists, renames it so it no longer matches. */
    override fun makeStale(
        state: UpstreamState,
        reviewed: List<EventDto>,
    ): UpstreamState {
        val ours = state.eventsOf(RUNNER).firstOrNull(::matches)
        return if (ours == null) {
            state.withEvent(RUNNER, EventDto(9_001, "NOTE", "2027-01-11T00:00:00", name = "Synthetic external note"))
        } else {
            state.editEvent(RUNNER, ours.id) { it.copy(name = "Renamed elsewhere") }
        }
    }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: List<EventDto>,
    ) {
        assertEquals(
            1,
            harness.upstream.state
                .eventsOf(RUNNER)
                .count(::matches),
            "The away event is missing or duplicated",
        )
        assertNull(checkNotNull(BrowserRecordStore(harness.databaseName).load()).pending, "A successful create still has a pending intent")
        verifyHistory(harness)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: List<EventDto>,
    ) {
        val raw = checkNotNull(BrowserRecordStore(harness.databaseName).load()) { "No stored safety history" }
        assertEquals(intent, raw.pending, "The unresolved create intent is not durable")
        verifyHistory(harness)
    }

    private suspend fun verifyHistory(harness: WriteHarness) {
        val raw = checkNotNull(BrowserRecordStore(harness.databaseName).load()) { "No stored safety history" }
        val stored = BrowserPreferencesCodec.decode(raw.payload, COACH)
        assertTrue(stored.settings(RUNNER).awayPeriods.any { it.id == away.id }, "The away period is not recorded")
    }

    private fun hasIdentity(event: EventDto): Boolean = event.description == span.description

    private fun matches(event: EventDto): Boolean =
        hasIdentity(event) &&
            event.category == span.category.name &&
            event.startDateLocal == span.startDateLocal &&
            event.endDateLocal == span.endDateLocal &&
            event.name == span.name

    private suspend fun readSpan(): List<EventDto> {
        val response = fetchUpstream("GET", "$eventsRoute?oldest=2027-01-10&newest=2027-01-12", credential)
        check(response.isSuccess) { "GET events answered ${response.status}" }
        return IntervalsJson.decodeFromString(ListSerializer(EventDto.serializer()), response.body)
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
