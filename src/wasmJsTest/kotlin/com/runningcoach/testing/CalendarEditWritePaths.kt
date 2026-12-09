package com.runningcoach.testing

import com.runningcoach.app.BrowserMoveRecovery
import com.runningcoach.app.BrowserWorkoutDeleteRecovery
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.CalendarEditSession
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.MovePreview
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveRecovery
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.MoveService
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.app.PendingMove
import com.runningcoach.app.PendingWorkoutDelete
import com.runningcoach.app.PreferencesServices
import com.runningcoach.app.WorkoutDeletePhase
import com.runningcoach.app.WorkoutDeleteRecovery
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.app.WriteAccess
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_START
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamState
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The plan workout the synthetic move, swap and deletion change, its event, and the swap's other slot and event. */
internal const val EDITED_WORKOUT = 5_004L
internal const val EDITED_EVENT = 6_004L
internal const val SWAPPED_WORKOUT = 5_005L
internal const val SWAPPED_EVENT = 6_005L
internal val MOVE_DESTINATION = LocalDate(2026, 12, 10)
internal val SWAP_DESTINATION = LocalDate(2026, 12, 13)

/** Deliberately unsafe ways to run the production services; each must fail the scenario named for it. */
internal enum class CalendarEditMutant {
    /** No durable recovery: desktop semantics, which report a failure after a write landed and keep no browser record. */
    DESKTOP_SEMANTICS,

    /** The in-tab coordinator only, without the cross-tab Web Locks guard. */
    IN_TAB_LOCK_ONLY,

    /**
     * The in-tab coordinator only, and progress kept only in memory: nothing stops a second tab's move. A second tab's
     * deletion is still refused by the plan record's pending deletion, so this shows harm for moves only.
     */
    NO_CROSS_TAB_GUARD,

    /** Progress is kept only in the tab's memory, which a crash loses. */
    IN_MEMORY_ONLY,

    /** A result the next review cannot establish is released as if the user had checked intervals.icu. */
    AUTO_CONFIRMS_UNRESOLVED,

    /** The writes a move or a folder removal sends are recorded only once its first request has completed. */
    RECORDS_AFTER_THE_FIRST_WRITE,
}

/** Safety history for the synthetic runner's applied plan, as an earlier session stored it. */
internal fun calendarEditPreferences() =
    AppPreferences(
        ownerAthleteId = COACH,
        coachedAthleteIds = listOf(RUNNER, BLOCKING_RUNNER),
        plans =
            mapOf(
                "$PLAN_FOLDER" to PlanRecord(PLAN_FOLDER, COACH, RUNNER, MethodId.DANIELS.name, requestedStartDate = "$PLAN_START"),
            ),
    )

/** A [CalendarEditSession] for the coach with [RUNNER] selected, on the synthetic upstream. */
internal fun calendarEditSession(
    client: IntervalsClient,
    writes: WriteAccess,
    preferences: PreferencesAccess,
): CalendarEditSession =
    object : CalendarEditSession {
        override val client = client
        override val writes = writes
        override val ownerId = COACH
        override val analysisOwnerId = COACH
        override val analysisSelectedAthleteId = MutableStateFlow(RUNNER)
        override val selectedAthleteId = analysisSelectedAthleteId
        override val selectionEpoch = 0L
        override val analysisAthleteIds = listOf(COACH, RUNNER)
        override val verificationPreferences =
            object : PreferencesServices {
                override val preferences = preferences
            }

        override fun calendarEditLog(message: String) = Unit

        override suspend fun verificationTrainingPlan(athleteId: String) = client.getTrainingPlan(athleteId)

        override fun verificationToday(plan: TrainingPlanDto) = TODAY

        override fun analysisAthleteToday(plan: TrainingPlanDto) = TODAY

        override suspend fun ownerFolders() = client.getFolders(COACH).map(DtoMapping::folder)

        override suspend fun folderWorkouts(folderId: Long) = client.getWorkouts(COACH, folderId).map(DtoMapping::workout)

        override suspend fun verificationFutureEvents(
            today: LocalDate,
            athleteId: String,
        ): List<CalendarEvent> = emptyList()

        override suspend fun analysisAthlete() = client.getAthlete(RUNNER)

        override suspend fun analysisActivities(
            oldest: LocalDate,
            newest: LocalDate,
            withIntervalsFor: Set<String>,
            athleteId: String,
        ) = client.getActivities(athleteId, oldest, newest).map { DtoMapping.activity(it, null) }

        override suspend fun analysisActivitiesBefore(
            from: LocalDate,
            today: LocalDate,
        ) = analysisActivities(
            mondayOnOrBefore(today).minus(Analytics.ESTABLISHED_LOOKBACK_WEEKS, DateTimeUnit.WEEK),
            from.minus(1, DateTimeUnit.DAY),
        )

        override suspend fun analysisWellness(
            oldest: LocalDate,
            newest: LocalDate,
        ) = client.getWellness(RUNNER, oldest, newest).map(DtoMapping::wellness)

        override suspend fun analysisEventsWithLookback(
            oldest: LocalDate,
            newest: LocalDate,
        ) = client
            .getEvents(RUNNER, oldest.minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY), newest)
            .map(DtoMapping::event)

        override suspend fun analysisInjuryEvents(
            oldest: LocalDate,
            newest: LocalDate,
            athleteId: String,
        ) = client.getEvents(athleteId, oldest, newest, setOf("INJURED", "SICK")).map(DtoMapping::event)
    }

/** Preferences held in memory, so a review can be shown whatever the stored history's state. */
private class ReviewPreferences(
    private var preferences: AppPreferences,
) : PreferencesAccess {
    override suspend fun load() = preferences

    override suspend fun update(transform: (AppPreferences) -> AppPreferences) = transform(preferences).also { preferences = it }
}

/** What a move or delete adapter reviews: a checked preview, or a pending browser operation to reconcile first. */
internal sealed interface CalendarEditReview<out P> {
    data class Checked<P>(
        val preview: P,
    ) : CalendarEditReview<P>

    data object Pending : CalendarEditReview<Nothing>
}

/**
 * Shared adapter plumbing: the tab's client, guard, preferences and the session over them. Only a failure to enter the
 * write guard (no Web Locks) maps to BLOCKED; any other exception escapes and fails the scenario.
 */
internal abstract class CalendarEditPath<P>(
    protected val mutant: CalendarEditMutant?,
) : WritePathUnderTest<CalendarEditReview<P>> {
    override val athleteId: String = RUNNER

    /** How many upstream writes the path sends when nothing fails. */
    abstract val writesOnSuccess: Int

    override suspend fun seed(harness: WriteHarness) = harness.seedPreferences(calendarEditPreferences())

    protected abstract suspend fun hasPending(harness: WriteHarness): Boolean

    protected abstract suspend fun preview(session: CalendarEditSession): P

    protected abstract suspend fun write(
        tab: HarnessTab,
        session: CalendarEditSession,
        reviewed: CalendarEditReview<P>,
    ): WriteOutcome

    override suspend fun review(tab: HarnessTab): CalendarEditReview<P> {
        val pending =
            try {
                hasPending(tab.harness)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        if (pending) return CalendarEditReview.Pending
        // The review is what the user was shown, even when stored history has since become unusable.
        val stored =
            try {
                tab.harness.storedPreferences()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        return withClient(tab) { client ->
            CalendarEditReview.Checked(
                preview(calendarEditSession(client, tab.coordinator, ReviewPreferences(stored ?: calendarEditPreferences()))),
            )
        }
    }

    override suspend fun write(
        tab: HarnessTab,
        reviewed: CalendarEditReview<P>,
    ): WriteOutcome =
        withClient(tab) { client ->
            var entered = false
            val base =
                if (mutant in IN_TAB_ONLY) tab.coordinator else BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)
            val writes =
                object : WriteAccess by base {
                    override suspend fun <T> runOrBusy(
                        athleteId: String,
                        busy: T,
                        block: suspend () -> T,
                    ): T =
                        base.runOrBusy(athleteId, busy) {
                            entered = true
                            block()
                        }
                }
            val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(tab.harness.databaseName), COACH)
            try {
                write(tab, calendarEditSession(client, writes, preferences), reviewed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the cross-tab guard itself may fail here (Web Locks unavailable): fail closed.
                if (entered) throw e
                WriteOutcome.BLOCKED
            }
        }

    protected fun journal(harness: WriteHarness) = BrowserWriteJournal(harness.databaseName, COACH)

    /** The browser engine the tab's client sends through; a mutant may wrap it. */
    protected open fun engine(harness: WriteHarness): HttpClientEngine = harness.engineFactory()

    /** Runs [record] only once the next upstream write has landed, before its answer reaches the caller, for the mutant. */
    protected suspend fun <T> deferredUntilFirstWrite(
        harness: WriteHarness,
        record: suspend () -> Unit,
        block: suspend () -> T,
    ): T {
        harness.upstream.script(
            ANY_WRITE,
            behavior =
                UpstreamBehavior {
                    val response = proceed()
                    record()
                    response
                },
        )
        return block()
    }

    private suspend fun <T> withClient(
        tab: HarnessTab,
        block: suspend (IntervalsClient) -> T,
    ): T {
        val client = IntervalsClient(engine(tab.harness), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            block(client)
        } finally {
            client.close()
        }
    }

    private companion object {
        val IN_TAB_ONLY = setOf(CalendarEditMutant.IN_TAB_LOCK_ONLY, CalendarEditMutant.NO_CROSS_TAB_GUARD)
    }
}

/**
 * No write that may have landed is sent again without the user. A second PUT or DELETE to the same path is allowed only
 * when the first did not land and a later successful GET of its collection showed that: a readable JSON array holding
 * the object (so the read's folder or date range covered it), with a removal's object still there and an update's fields
 * not as the first one sent them. Otherwise it is allowed only after a user confirmation at one of the [confirmedAt]
 * request counts.
 */
internal fun assertNoUnsafeResend(
    exchanges: List<UpstreamExchange>,
    confirmedAt: Set<Int> = emptySet(),
) {
    val last = mutableMapOf<String, UpstreamExchange>()
    exchanges.forEach { exchange ->
        val request = exchange.request
        if (!request.isWrite) return@forEach
        val key = "${request.method} ${request.path}"
        last[key]?.let { first ->
            val confirmed = confirmedAt.any { it in first.sequence + 1..exchange.sequence }
            val checked =
                !first.landed &&
                    exchanges.any { it.sequence in first.sequence + 1 until exchange.sequence && it.showsNotApplied(first.request) }
            if (!confirmed && !checked) {
                fail("$key was sent again after exchange ${first.sequence} without the user or a read showing it had not landed")
            }
        }
        last[key] = exchange
    }
}

/** Whether this exchange is a successful GET of [write]'s collection whose body shows [write] not applied. */
internal fun UpstreamExchange.showsNotApplied(write: UpstreamRequest): Boolean {
    if (request.method != "GET" || request.path != write.path.substringBeforeLast('/')) return false
    if (status !in 200..299 || failure != null) return false
    val listed =
        try {
            IntervalsJson.parseToJsonElement(responseBody.orEmpty()) as? JsonArray
        } catch (e: IllegalArgumentException) {
            null
        } ?: return false
    val id = write.path.substringAfterLast('/')
    val found = listed.firstOrNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.content == id } as? JsonObject ?: return false
    if (write.method == "DELETE") return true
    val sent = IntervalsJson.parseToJsonElement(write.body).jsonObject
    return sent.any { (field, value) -> (found[field] ?: JsonNull) != value }
}

/** The browser move ([swap] false: workout 5004 to 10 December) or swap (with 13 December's long run) under the matrix. */
internal class MoveWritePath(
    private val swap: Boolean,
    mutant: CalendarEditMutant? = null,
) : CalendarEditPath<MovePreview>(mutant) {
    private val destination = if (swap) SWAP_DESTINATION else MOVE_DESTINATION
    override val writesOnSuccess = if (swap) 4 else 2

    /** The first review, made against the seeded state: what every success must record. */
    private var expected: MovePreview? = null

    override suspend fun hasPending(harness: WriteHarness) = BrowserMoveRecovery(journal(harness)).pending(RUNNER).isNotEmpty()

    override suspend fun preview(session: CalendarEditSession): MovePreview =
        when (val result = MoveService(session, null).preview(PLAN_FOLDER, EDITED_WORKOUT, destination, RUNNER)) {
            is MovePreviewResult.Ready ->
                result.preview.also {
                    check(it.check.hardBlocks.isEmpty()) { "Blocked: ${it.check.hardBlocks}" }
                    if (expected == null) expected = it
                }
            else -> fail("The synthetic move could not be reviewed: $result")
        }

    override suspend fun write(
        tab: HarnessTab,
        session: CalendarEditSession,
        reviewed: CalendarEditReview<MovePreview>,
    ): WriteOutcome {
        val service = MoveService(session, recovery(tab.harness))
        return when (reviewed) {
            is CalendarEditReview.Checked -> outcome(service.save(reviewed.preview, accepted = true, reason = REASON, athleteId = RUNNER))
            CalendarEditReview.Pending -> {
                val results =
                    if (mutant == CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED) {
                        listed(service.pendingMoves()).map { service.confirmCheckedMove(it.id) }
                    } else {
                        service.reconcile()
                    }
                when {
                    PendingEditResult.Busy in results -> WriteOutcome.BUSY
                    listed(service.pendingMoves()).isNotEmpty() -> WriteOutcome.UNCERTAIN
                    PendingEditResult.Settled in results -> WriteOutcome.SUCCEEDED
                    // Nothing had been sent: the user reviews and saves again.
                    else -> write(tab, review(tab))
                }
            }
        }
    }

    private fun outcome(result: MoveSaveResult): WriteOutcome =
        when (result) {
            is MoveSaveResult.Success -> WriteOutcome.SUCCEEDED
            is MoveSaveResult.VerificationFailed -> if (result.warning != null) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
            is MoveSaveResult.Failure -> if (result.uncertain) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
            is MoveSaveResult.Stale -> WriteOutcome.STALE
            is MoveSaveResult.NotWritable -> WriteOutcome.BLOCKED
            MoveSaveResult.Busy -> WriteOutcome.BUSY
        }

    private fun recovery(harness: WriteHarness): MoveRecovery? {
        val browser = BrowserMoveRecovery(journal(harness))
        return when (mutant) {
            CalendarEditMutant.DESKTOP_SEMANTICS -> null
            CalendarEditMutant.IN_MEMORY_ONLY, CalendarEditMutant.NO_CROSS_TAB_GUARD -> InMemoryMoves()
            CalendarEditMutant.RECORDS_AFTER_THE_FIRST_WRITE ->
                object : MoveRecovery by browser {
                    private var deferred: Pair<PendingMove, PendingMove>? = null

                    override suspend fun expand(
                        pending: PendingMove,
                        next: PendingMove,
                    ): PendingMove = next.also { deferred = pending to next }

                    override suspend fun <T> withPending(
                        pending: PendingMove,
                        block: suspend () -> T,
                    ): T {
                        val (before, after) = deferred?.takeIf { it.second == pending } ?: return browser.withPending(pending, block)
                        deferred = null
                        return deferredUntilFirstWrite(harness, { browser.expand(before, after) }) { browser.withPending(pending, block) }
                    }
                }
            else -> browser
        }
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: CalendarEditReview<MovePreview>,
    ): UpstreamState = state.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = "Changed elsewhere") }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<MovePreview>,
    ) {
        val state = harness.upstream.state
        val original = SyntheticIntervals.state()
        val workout = { id: Long -> state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == id } }
        val event = { id: Long -> state.event(RUNNER, id) }
        // The swapped slots and events keep their dates and trade sessions; a move changes only its slot's day and date.
        val dates =
            if (swap) {
                assertEquals(original.event(RUNNER, SWAPPED_EVENT).name, event(EDITED_EVENT).name)
                assertEquals(original.event(RUNNER, EDITED_EVENT).name, event(SWAPPED_EVENT).name)
                assertEquals(original.event(RUNNER, SWAPPED_EVENT).name, workout(EDITED_WORKOUT).name)
                assertEquals(original.event(RUNNER, EDITED_EVENT).name, workout(SWAPPED_WORKOUT).name)
                assertEquals("2026-12-08T00:00:00", event(EDITED_EVENT).startDateLocal)
                assertEquals("2026-12-13T00:00:00", event(SWAPPED_EVENT).startDateLocal)
                assertEquals(listOf(8, 13), listOf(workout(EDITED_WORKOUT).day, workout(SWAPPED_WORKOUT).day))
                mapOf(EDITED_WORKOUT to "2026-12-08", SWAPPED_WORKOUT to "2026-12-13")
            } else {
                assertEquals("${MOVE_DESTINATION}T00:00:00", event(EDITED_EVENT).startDateLocal)
                assertEquals(10, workout(EDITED_WORKOUT).day)
                mapOf(EDITED_WORKOUT to "$MOVE_DESTINATION")
            }
        val record = checkNotNull(harness.storedPreferences()).plans.getValue("$PLAN_FOLDER")
        assertEquals(dates, record.movedWorkouts, "The move is not recorded with its dates")
        val violations = checkNotNull(expected).check.violations
        assertEquals(
            violations.flatMap { v -> v.workoutIds.map { Triple(it, dates.getValue(it), v.label) } }.toSet(),
            record.acceptedDeviations.map { Triple(it.workoutId, it.date, it.label) }.toSet(),
            "The accepted deviations are not the reviewed violations on their new dates",
        )
        assertTrue(record.acceptedDeviations.all { REASON in it.reason }, "${record.acceptedDeviations}")
        assertTrue(journal(harness).pending().isEmpty())
        assertNoUnsafeResend(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<MovePreview>,
    ) {
        val pending = BrowserMoveRecovery(journal(harness)).pending(RUNNER)
        assertEquals(1, pending.size, "The move is not recorded as pending")
        val move = pending.single()
        val sent =
            harness.upstream
                .writes()
                .map { it.path.substringAfterLast('/').toLong() }
                .toSet()
        if (sent.isNotEmpty()) {
            assertTrue(move.sending && move.recordAfter != null, "The move does not record the requests it sent")
            assertEquals(writesOnSuccess, move.workoutPuts.size + move.eventPuts.size, "The move does not record every write")
            assertTrue(
                sent.all { id -> move.workoutPuts.any { it.workoutId == id } || move.eventPuts.any { it.eventId == id } },
                "The move does not record the requests it sent",
            )
        }
        assertNoUnsafeResend(harness.upstream.exchanges)
    }

    private companion object {
        const val REASON = "Synthetic reason"
    }
}

/** The browser deletion of workout 5004 and its calendar event under the matrix. */
internal class WorkoutDeleteWritePath(
    mutant: CalendarEditMutant? = null,
) : CalendarEditPath<DeletePreview>(mutant) {
    override val writesOnSuccess = 2

    override suspend fun hasPending(harness: WriteHarness) = BrowserWorkoutDeleteRecovery(journal(harness)).pending(RUNNER).isNotEmpty()

    override suspend fun preview(session: CalendarEditSession): DeletePreview =
        when (val result = WorkoutDeleteService(session, null).check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER)) {
            is DeletePreviewResult.Ready ->
                result.preview.also {
                    check(
                        it.check.hardBlocks.isEmpty(),
                    ) { "Blocked: ${it.check.hardBlocks}" }
                }
            else -> fail("The synthetic deletion could not be reviewed: $result")
        }

    override suspend fun write(
        tab: HarnessTab,
        session: CalendarEditSession,
        reviewed: CalendarEditReview<DeletePreview>,
    ): WriteOutcome {
        val service = WorkoutDeleteService(session, recovery(tab.harness))
        return when (reviewed) {
            is CalendarEditReview.Checked -> outcome(service.confirm(reviewed.preview, RUNNER))
            CalendarEditReview.Pending -> {
                val results =
                    if (mutant == CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED) {
                        listed(service.pendingDeletions()).map { service.confirmCheckedDeletion(it.id) }
                    } else {
                        service.reconcilePending()
                    }
                if (PendingEditResult.Busy in results) return WriteOutcome.BUSY
                service.reconcile(RUNNER)
                if (listed(service.pendingDeletions()).isNotEmpty()) return WriteOutcome.UNCERTAIN
                when (deletion(tab.harness)?.state) {
                    DeletionState.COMPLETE -> WriteOutcome.SUCCEEDED
                    // The calendar event is gone: the user retries the folder workout's removal.
                    DeletionState.EVENT_REMOVED -> outcome(service.retry(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))
                    null -> write(tab, review(tab))
                    else -> WriteOutcome.BLOCKED
                }
            }
        }
    }

    private fun outcome(result: DeleteResult): WriteOutcome =
        when (result) {
            is DeleteResult.Success -> WriteOutcome.SUCCEEDED
            is DeleteResult.VerificationFailed -> if (result.warning != null) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
            is DeleteResult.Failure -> if (result.uncertain) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
            is DeleteResult.FolderFailed -> WriteOutcome.FAILED
            is DeleteResult.Stale -> WriteOutcome.STALE
            is DeleteResult.NotWritable -> WriteOutcome.BLOCKED
            DeleteResult.Busy -> WriteOutcome.BUSY
        }

    private fun recovery(harness: WriteHarness): WorkoutDeleteRecovery? {
        val browser = BrowserWorkoutDeleteRecovery(journal(harness))
        return when (mutant) {
            CalendarEditMutant.DESKTOP_SEMANTICS -> null
            CalendarEditMutant.IN_MEMORY_ONLY, CalendarEditMutant.NO_CROSS_TAB_GUARD -> InMemoryDeletes()
            CalendarEditMutant.RECORDS_AFTER_THE_FIRST_WRITE ->
                object : WorkoutDeleteRecovery by browser {
                    private var deferred: Pair<PendingWorkoutDelete, PendingWorkoutDelete>? = null

                    override suspend fun advance(
                        pending: PendingWorkoutDelete,
                        phase: String,
                        deletion: DeletedWorkoutRecord?,
                    ): PendingWorkoutDelete? {
                        // The event removal needs its record first; the folder removal is the one recorded late.
                        if (phase != WorkoutDeletePhase.WORKOUT) return browser.advance(pending, phase, deletion)
                        return pending.copy(phase = phase, deletion = deletion).also { deferred = pending to it }
                    }

                    override suspend fun <T> withPending(
                        pending: PendingWorkoutDelete,
                        block: suspend () -> T,
                    ): T {
                        val (before, after) = deferred?.takeIf { it.second == pending } ?: return browser.withPending(pending, block)
                        deferred = null
                        return deferredUntilFirstWrite(harness, { browser.advance(before, after.phase, after.deletion) }) {
                            browser.withPending(pending, block)
                        }
                    }
                }
            else -> browser
        }
    }

    private suspend fun deletion(harness: WriteHarness): DeletedWorkoutRecord? =
        harness
            .storedPreferences()
            ?.plans
            ?.get("$PLAN_FOLDER")
            ?.deletedWorkouts
            ?.get(EDITED_WORKOUT)

    override fun makeStale(
        state: UpstreamState,
        reviewed: CalendarEditReview<DeletePreview>,
    ): UpstreamState {
        val original = SyntheticIntervals.state().event(RUNNER, EDITED_EVENT)
        val current = state.eventsOf(RUNNER).firstOrNull { it.id == EDITED_EVENT } ?: original
        return state.withEvent(RUNNER, current.copy(name = "Changed elsewhere"))
    }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<DeletePreview>,
    ) {
        val state = harness.upstream.state
        assertTrue(state.eventsOf(RUNNER).none { it.id == EDITED_EVENT }, "The event is still there")
        assertTrue(state.workoutsOf(COACH, PLAN_FOLDER).none { it.id == EDITED_WORKOUT }, "The folder workout is still there")
        val deletion = deletion(harness)
        assertEquals(DeletionState.COMPLETE, deletion?.state)
        assertEquals(EDITED_EVENT, deletion?.eventId)
        assertTrue(journal(harness).pending().isEmpty())
        assertNoUnsafeResend(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<DeletePreview>,
    ) {
        val pending = BrowserWorkoutDeleteRecovery(journal(harness)).pending(RUNNER)
        assertEquals(1, pending.size, "The deletion is not recorded as pending")
        val phase = pending.single().phase
        val sent = harness.upstream.writes().map { it.path }
        val recorded =
            when {
                sent.any { "/workouts/" in it } -> phase == WorkoutDeletePhase.WORKOUT
                sent.any { "/events/" in it } -> phase != WorkoutDeletePhase.CHECKING && pending.single().deletion != null
                else -> true
            }
        assertTrue(recorded, "The deletion does not record the requests it sent (phase $phase after $sent)")
        assertNoUnsafeResend(harness.upstream.exchanges)
    }
}

private fun <T> listed(edits: PendingEdits<T>): List<T> =
    when (edits) {
        is PendingEdits.Listed -> edits.pending
        is PendingEdits.Failure -> fail("Pending browser edits could not be read: ${edits.message}")
    }

/** A move recovery that keeps everything in the tab's memory. */
private class InMemoryMoves : MoveRecovery {
    override suspend fun pending(athleteId: String?) = emptyList<PendingMove>()

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        sourceWorkoutId: Long,
        destination: LocalDate,
        slots: List<Long>,
    ) = PendingMove("in-memory", athleteId, ownerId, folderId, sourceWorkoutId, destination, slots)

    override suspend fun expand(
        pending: PendingMove,
        next: PendingMove,
    ) = next

    override suspend fun finish(pending: PendingMove) = true

    override suspend fun <T> withPending(
        pending: PendingMove,
        block: suspend () -> T,
    ) = block()
}

/** A deletion recovery that keeps everything in the tab's memory. */
private class InMemoryDeletes : WorkoutDeleteRecovery {
    override suspend fun pending(athleteId: String?) = emptyList<PendingWorkoutDelete>()

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        eventId: Long?,
    ) = PendingWorkoutDelete("in-memory", athleteId, ownerId, folderId, workoutId, eventId)

    override suspend fun advance(
        pending: PendingWorkoutDelete,
        phase: String,
        deletion: DeletedWorkoutRecord?,
    ) = pending.copy(phase = phase, deletion = deletion)

    override suspend fun finish(pending: PendingWorkoutDelete) = true

    override suspend fun <T> withPending(
        pending: PendingWorkoutDelete,
        block: suspend () -> T,
    ) = block()
}
