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
import com.runningcoach.app.PendingMove
import com.runningcoach.app.PendingWorkoutDelete
import com.runningcoach.app.PreferencesServices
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
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_START
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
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

/** Deliberately unsafe ways to run the production services; each must fail a matrix scenario. */
internal enum class CalendarEditMutant {
    /** No durable recovery: desktop semantics, which restore after a failure and keep no browser record. */
    DESKTOP_SEMANTICS,

    /** The in-tab coordinator only, without the cross-tab Web Locks guard. */
    IN_TAB_LOCK_ONLY,

    /** Progress is kept only in the tab's memory, which a crash loses. */
    IN_MEMORY_ONLY,

    /** A result the next review cannot establish is released as if the user had checked intervals.icu. */
    AUTO_CONFIRMS_UNRESOLVED,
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

/** Shared adapter plumbing: the tab's client, guard, preferences and the session over them. */
internal abstract class CalendarEditPath<P>(
    protected val mutant: CalendarEditMutant?,
) : WritePathUnderTest<CalendarEditReview<P>> {
    override val athleteId: String = RUNNER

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
                preview(
                    calendarEditSession(
                        client,
                        tab.coordinator,
                        ReviewPreferences(
                            stored ?: calendarEditPreferences(),
                        ),
                    ),
                ),
            )
        }
    }

    override suspend fun write(
        tab: HarnessTab,
        reviewed: CalendarEditReview<P>,
    ): WriteOutcome =
        withClient(tab) { client ->
            try {
                val writes =
                    if (mutant ==
                        CalendarEditMutant.IN_TAB_LOCK_ONLY
                    ) {
                        tab.coordinator
                    } else {
                        BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)
                    }
                val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(tab.harness.databaseName), COACH)
                write(tab, calendarEditSession(client, writes, preferences), reviewed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                WriteOutcome.BLOCKED
            }
        }

    /** BUSY while another tab still holds the athlete's lock, which a reconcile would otherwise report as unsettled. */
    protected suspend fun busy(tab: HarnessTab): Boolean = tab.guarded(RUNNER, true) { false }

    protected fun journal(harness: WriteHarness) = BrowserWriteJournal(harness.databaseName, COACH)

    private suspend fun <T> withClient(
        tab: HarnessTab,
        block: suspend (IntervalsClient) -> T,
    ): T {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            block(client)
        } finally {
            client.close()
        }
    }
}

/** No write was sent twice to one path: nothing that may have landed is replayed, PUT and DELETE included. */
internal fun assertNoWriteReplay(exchanges: List<UpstreamExchange>) {
    val writes = exchanges.filter { it.request.isWrite }.map { "${it.request.method} ${it.request.path}" }
    assertEquals(writes.distinct(), writes, "A write was sent again")
}

/** The browser move ([swap] false: workout 5004 to 10 December) or swap (with 13 December's long run) under the matrix. */
internal class MoveWritePath(
    private val swap: Boolean,
    mutant: CalendarEditMutant? = null,
) : CalendarEditPath<MovePreview>(mutant) {
    private val destination = if (swap) SWAP_DESTINATION else MOVE_DESTINATION

    override suspend fun hasPending(harness: WriteHarness) = BrowserMoveRecovery(journal(harness)).pending(RUNNER).isNotEmpty()

    override suspend fun preview(session: CalendarEditSession): MovePreview =
        when (val result = MoveService(session, null).preview(PLAN_FOLDER, EDITED_WORKOUT, destination, RUNNER)) {
            is MovePreviewResult.Ready -> result.preview.also { check(it.check.hardBlocks.isEmpty()) { "Blocked: ${it.check.hardBlocks}" } }
            else -> fail("The synthetic move could not be reviewed: $result")
        }

    override suspend fun write(
        tab: HarnessTab,
        session: CalendarEditSession,
        reviewed: CalendarEditReview<MovePreview>,
    ): WriteOutcome {
        val service = MoveService(session, recovery(tab.harness))
        return when (reviewed) {
            is CalendarEditReview.Checked ->
                outcome(
                    service.save(reviewed.preview, accepted = true, reason = "Synthetic reason", athleteId = RUNNER),
                )
            CalendarEditReview.Pending -> {
                if (busy(tab)) return WriteOutcome.BUSY
                val results =
                    if (mutant == CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED) {
                        service.pendingMoves(RUNNER).map { service.confirmCheckedMove(it.id, RUNNER) }
                    } else {
                        service.reconcile(RUNNER)
                    }
                when {
                    PendingEditResult.Busy in results -> WriteOutcome.BUSY
                    service.pendingMoves(RUNNER).isNotEmpty() -> WriteOutcome.UNCERTAIN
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
            CalendarEditMutant.IN_MEMORY_ONLY ->
                object : MoveRecovery {
                    override suspend fun pending(athleteId: String) = emptyList<PendingMove>()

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
        if (swap) {
            assertEquals(original.event(RUNNER, SWAPPED_EVENT).name, state.event(RUNNER, EDITED_EVENT).name)
            assertEquals(original.event(RUNNER, EDITED_EVENT).name, state.event(RUNNER, SWAPPED_EVENT).name)
            assertEquals(original.event(RUNNER, SWAPPED_EVENT).name, workout(EDITED_WORKOUT).name)
            assertEquals(original.event(RUNNER, EDITED_EVENT).name, workout(SWAPPED_WORKOUT).name)
        } else {
            assertEquals("${MOVE_DESTINATION}T00:00:00", state.event(RUNNER, EDITED_EVENT).startDateLocal)
            assertEquals(10, workout(EDITED_WORKOUT).day)
        }
        val record = checkNotNull(harness.storedPreferences()).plans.getValue("$PLAN_FOLDER")
        val slots = if (swap) setOf(EDITED_WORKOUT, SWAPPED_WORKOUT) else setOf(EDITED_WORKOUT)
        assertEquals(slots, record.movedWorkouts.keys, "The move is not recorded")
        assertTrue(journal(harness).pending().isEmpty())
        assertNoWriteReplay(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<MovePreview>,
    ) {
        assertEquals(1, BrowserMoveRecovery(journal(harness)).pending(RUNNER).size, "The move is not recorded as pending")
        assertNoWriteReplay(harness.upstream.exchanges)
    }
}

/** The browser deletion of workout 5004 and its calendar event under the matrix. */
internal class WorkoutDeleteWritePath(
    mutant: CalendarEditMutant? = null,
) : CalendarEditPath<DeletePreview>(mutant) {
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
                if (busy(tab)) return WriteOutcome.BUSY
                if (mutant == CalendarEditMutant.AUTO_CONFIRMS_UNRESOLVED) {
                    service.pendingDeletions(RUNNER).forEach { service.confirmCheckedDeletion(it.workoutId, RUNNER) }
                }
                service.reconcile(RUNNER)
                if (service.pendingDeletions(RUNNER).isNotEmpty()) return WriteOutcome.UNCERTAIN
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
            CalendarEditMutant.IN_MEMORY_ONLY ->
                object : WorkoutDeleteRecovery {
                    override suspend fun pending(athleteId: String) = emptyList<PendingWorkoutDelete>()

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
        assertEquals(DeletionState.COMPLETE, deletion(harness)?.state)
        assertTrue(journal(harness).pending().isEmpty())
        assertNoWriteReplay(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<DeletePreview>,
    ) {
        assertEquals(1, BrowserWorkoutDeleteRecovery(journal(harness)).pending(RUNNER).size, "The deletion is not recorded as pending")
        assertNoWriteReplay(harness.upstream.exchanges)
    }
}
