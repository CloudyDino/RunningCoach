package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared [SuggestionsHolder]'s contract, run against two fake profiles — the desktop's [DesktopAcceptPolicy] and
 * the browser's [BrowserAcceptPolicy] — on the JVM and on wasm. Each case asserts what both platforms owe the user; the
 * one place the policies legitimately part (B-12, an Away revision of a picked plan that isn't applied) is asserted
 * per profile. Ported from the deleted web holder tests and the desktop holder tests' holder-level contract.
 */
class SuggestionsHolderContractTest {
    private val today = LocalDate(2026, 12, 7)
    private val edit =
        Suggestion(
            "1",
            "Reason",
            "Source",
            1,
            today,
            null,
            true,
            WorkoutSnapshot("Run", null, "Before"),
            WorkoutSnapshot("Run", null, "After"),
            null,
            null,
            "edit",
            SuggestionAction.WorkoutEdit,
        )
    private val threshold =
        SuggestionAction.WriteThreshold(1, 400.0, AnchorCandidate(AnchorSource.MANUAL, today, 5000.0, 1200.0, null), null)
    private val thresholdCard = edit.copy(fingerprint = "threshold", action = threshold)
    private val away =
        edit.copy(
            fingerprint = "away",
            action = SuggestionAction.ReviseForAway(DateStretch(today, today), emptyList(), null),
        )
    private val acceptContext = AcceptContext(1, DanielsMethod(), null, 1, 0, today, emptyList())
    private val context =
        AnalysisContext(emptyList(), 1, true, listOf(edit, thresholdCard), acceptContext, true, null, today = today, appliedFolderId = 1)

    /** Runs [body] once per platform profile, each with a fresh fake session and holder. */
    private suspend fun TestScope.bothProfiles(body: suspend Profile.() -> Unit) {
        for (policy in listOf<AcceptPolicy>(DesktopAcceptPolicy, BrowserAcceptPolicy)) {
            val session = ContractSession()
            session.analyses = { _, _ -> context }
            val holder = SuggestionsHolder(session, backgroundScope, policy)
            Profile(session, holder, policy).body()
        }
    }

    private class Profile(
        val session: ContractSession,
        val holder: SuggestionsHolder,
        val policy: AcceptPolicy,
    )

    @Test
    fun aPickedNonAppliedPlanCanAcceptItsLibraryEdit() =
        runTest {
            bothProfiles {
                val record = PlanRecord(2, "coach", "runner", "DANIELS", goalTimeSec = 3000)
                session.stored = record
                session.replacePrompt =
                    CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                session.analyses = { _, _ -> context.copy(record = record, suggestions = listOf(edit, thresholdCard, away)) }
                holder.analyse().join()
                runCurrent()
                holder.selectFolder(2).join()
                runCurrent()

                assertEquals(listOf<Long?>(null, 2L), session.folders)
                assertEquals(2L, holder.state.value.selectedFolderId)
                assertEquals(LocalTime(9, 30), holder.state.value.analysedAt)

                // An Away revision replaces the applied plan; selecting another folder cannot authorize that operation
                // on the web (B-12). On the desktop the revision is offered, and writes in the place of the read.
                holder.accept(away).join()
                runCurrent()
                if (policy is BrowserAcceptPolicy) {
                    assertNull(holder.state.value.revision)
                    assertTrue(session.writesLog.isEmpty())
                    assertEquals(0, holder.changes.value)
                } else {
                    assertEquals(CreateResult.Busy, holder.state.value.revision)
                    assertEquals(1, holder.changes.value)
                }

                holder.accept(edit).join()
                runCurrent()
                assertEquals(listOf("workout:runner"), session.writesLog)
                // A later analysis keeps the plan picked.
                holder.analyse().join()
                runCurrent()
                assertEquals(2L, session.folders.last())
            }
        }

    @Test
    fun aPickedNonAppliedPlanCanSaveItsGoal() =
        runTest {
            bothProfiles {
                val record = PlanRecord(2, "coach", "runner", "DANIELS", goalTimeSec = 3000)
                session.stored = record
                session.analyses = { _, _ -> context.copy(record = record) }
                holder.analyse().join()
                runCurrent()
                holder.selectFolder(2).join()
                runCurrent()
                holder.setGoal(3300).join()
                runCurrent()
                assertEquals(2L, session.goal?.first?.folderId)
                assertEquals(3300, session.goal?.second)
                assertTrue(session.writesLog.isEmpty())
            }
        }

    @Test
    fun theAnalysisFollowsTheAppliedPlanAsItChanges() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                assertEquals(listOf<Long?>(null), session.folders)
                // A plan write applies another plan, here or elsewhere: the analysis follows it (RR-1), never the
                // folder the last analysis read, which may be the plan it replaced.
                session.analyses = { _, _ -> context.copy(folderId = 3, appliedFolderId = 3) }
                holder.followApplied("runner", 3)
                runCurrent()
                holder.analyseIfStale().join()
                runCurrent()
                assertEquals(3L, session.folders.last())
                holder.accept(edit).join()
                runCurrent()
                assertEquals(listOf("workout:runner"), session.writesLog)

                // A pick that is the applied plan is dropped when a write applies it; a later write follows the new plan.
                session.analyses = { _, _ -> context.copy(appliedFolderId = 2) }
                holder.selectFolder(2).join()
                runCurrent()
                assertEquals(2L, holder.state.value.selectedFolderId)
                holder.followApplied("runner", 2)
                runCurrent()
                session.analyses = { _, _ -> context.copy(appliedFolderId = 3) }
                holder.followApplied("runner", 3)
                runCurrent()
                assertEquals(3L, holder.state.value.selectedFolderId)

                // A pick that isn't the applied plan stays the user's (RR-1): a write applying another plan keeps it.
                session.analyses = { _, _ -> context.copy(appliedFolderId = 3) }
                holder.selectFolder(2).join()
                runCurrent()
                assertEquals(2L, holder.state.value.selectedFolderId)
                holder.followApplied("runner", 3)
                runCurrent()
                holder.analyseIfStale().join()
                runCurrent()
                assertEquals(2L, session.folders.last())
            }
        }

    @Test
    fun rejectRemovesOnlyTheReviewedCardForTheSelectedAthlete() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                holder.reject(edit).join()
                runCurrent()
                assertEquals(listOf("runner" to "edit"), session.rejected)
                assertEquals(
                    listOf(thresholdCard),
                    holder.state.value.context
                        ?.suggestions,
                )
                session.epoch++
                holder.reject(thresholdCard).join()
                runCurrent()
                assertEquals(1, session.rejected.size)
            }
        }

    @Test
    fun rejectFailureLeavesTheCardVisibleAndExplainsTheFailure() =
        runTest {
            bothProfiles {
                session.rejectFailure = IllegalStateException("Browser history is unavailable")
                holder.analyse().join()
                runCurrent()
                holder.reject(edit).join()
                runCurrent()
                assertEquals(
                    context.suggestions,
                    holder.state.value.context
                        ?.suggestions,
                )
                assertEquals("Browser history is unavailable", holder.state.value.error)
            }
        }

    @Test
    fun analysisCanBeRetriedAfterAPendingWriteIsCleared() =
        runTest {
            bothProfiles {
                session.analyses = { _, _ -> throw IllegalStateException("A write is pending") }
                holder.analyse().join()
                runCurrent()
                // Anything but intervals.icu or stored data is said with one generic line (the log names its kind).
                assertEquals(LOAD_FAILED, holder.state.value.error)
                session.analyses = { _, _ -> context }
                holder.analyse().join()
                runCurrent()
                assertNull(holder.state.value.error)
                assertEquals(context, holder.state.value.context)
            }
        }

    @Test
    fun awayCalendarChangedNoticeSurvivesSuggestionReload() =
        runTest {
            bothProfiles {
                val prompt = CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                session.replacePrompt = prompt
                session.revisionResult = prompt
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                holder.analyse().join()
                runCurrent()

                holder.accept(away).join()
                runCurrent()

                assertEquals(
                    prompt,
                    holder.state.value.replace
                        ?.prompt,
                )
                assertTrue(
                    holder.state.value.replace
                        ?.changed == true,
                )
                assertNull(holder.state.value.revision)
                holder.analyse().join()
                runCurrent()
                // The unified holder re-reads the replacement with the analysis; a fresh read supersedes the in-flight
                // change notice (the desktop's model), so the notice's tone resets while the prompt stands.
                assertEquals(
                    prompt,
                    holder.state.value.replace
                        ?.prompt,
                )
                assertEquals(
                    false,
                    holder.state.value.replace
                        ?.changed,
                )
            }
        }

    @Test
    fun thresholdNeedsConfirmationAndOldSelectionCannotWrite() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                holder.accept(thresholdCard).join()
                runCurrent()
                assertEquals(emptyList(), session.writesLog)
                assertEquals(
                    threshold,
                    holder.state.value.confirming
                        ?.write,
                )
                session.epoch++
                holder.confirmThreshold().join()
                holder.accept(edit).join()
                runCurrent()
                assertEquals(emptyList(), session.writesLog)
                assertNull(holder.state.value.confirming)
            }
        }

    @Test
    fun workoutAndConfirmedThresholdUseTheirOwnWritePaths() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                holder.accept(edit).join()
                runCurrent()
                assertEquals(listOf("workout:runner"), session.writesLog)
                assertEquals(AcceptResult.Stale, holder.state.value.result)
                holder.analyse().join()
                runCurrent()
                holder.accept(thresholdCard).join()
                holder.confirmThreshold().join()
                runCurrent()
                assertEquals(listOf("workout:runner", "threshold:runner"), session.writesLog)
                // Every write the holder ran is counted once, for the shells to turn into one SuggestionWritten.
                assertEquals(2, holder.changes.value)
            }
        }

    @Test
    fun aSupersededAnalysisNeverShowsItsCards() =
        runTest {
            bothProfiles {
                val first = CompletableDeferred<AnalysisContext>()
                session.analyses = { _, _ -> first.await() }
                holder.analyse()
                runCurrent()
                // The selection moves on: the holder resets and analyses the new athlete's applied plan, superseding it.
                session.athlete.value = "other"
                session.epoch++
                session.analyses = { _, _ -> context.copy(suggestions = emptyList()) }
                runCurrent()
                first.complete(context)
                runCurrent()
                assertEquals("other", holder.state.value.athleteId)
                assertTrue(
                    holder.state.value.context!!
                        .suggestions
                        .isEmpty(),
                )
            }
        }

    @Test
    fun aSupersededAnalysisIsCancelledSoItStopsReading() =
        runTest {
            bothProfiles {
                val first = CompletableDeferred<AnalysisContext>()
                var cancelled = 0
                session.analyses = { _, _ ->
                    try {
                        first.await()
                    } catch (e: CancellationException) {
                        cancelled++
                        throw e
                    }
                }
                holder.analyse()
                runCurrent()

                session.analyses = { _, _ -> context }
                holder.analyse()
                runCurrent()

                assertEquals(1, cancelled)
            }
        }

    @Test
    fun writesStayLockedWhileAWriteRunsAndFreeAfter() =
        runTest {
            bothProfiles {
                val gate = CompletableDeferred<Unit>()
                session.acceptGate = gate
                holder.analyse().join()
                runCurrent()
                val write = holder.accept(edit)
                runCurrent()
                assertTrue(holder.state.value.writing)
                // A second write is refused while the first runs (Q1); nothing is sent twice.
                holder.accept(edit).join()
                runCurrent()
                assertEquals(listOf("workout:runner"), session.writesLog)
                gate.complete(Unit)
                write.join()
                runCurrent()
                assertEquals(false, holder.state.value.writing)
            }
        }

    @Test
    fun manualGoalAndGoalSuggestionKeepTheReviewedLayoffBasis() =
        runTest {
            bothProfiles {
                val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
                val from = GoalBeforeLayoff(today, 3000, today)
                val card = edit.copy(fingerprint = "goal", action = SuggestionAction.StoreGoal(GoalUpdate(3030, from)))
                session.stored = record
                session.analyses = { _, _ -> context.copy(record = record, suggestions = listOf(card)) }
                holder.analyse().join()
                runCurrent()
                holder.setGoal(3200).join()
                runCurrent()
                assertEquals(1L, session.goal?.first?.folderId)
                assertEquals(3200, session.goal?.second)
                assertNull(session.goal?.third)
                // The unified wording: a verified goal edit leaves no notice (the desktop's single set of strings).
                assertNull(holder.state.value.planDetailsNotice)
                holder.analyse().join()
                runCurrent()
                holder.accept(card).join()
                runCurrent()
                assertEquals(3030, session.goal?.second)
                assertEquals(GoalBeforeLayoffRecord(today.toString(), 3000, today.toString()), session.goal?.third)
            }
        }

    @Test
    fun foreignOrStaleSelectionCannotSaveAndUncertainWriteIsVisible() =
        runTest {
            bothProfiles {
                val record = PlanRecord(1, "coach", "other", "DANIELS")
                session.stored = record
                session.analyses = { _, _ -> context.copy(record = record) }
                holder.analyse().join()
                runCurrent()
                holder.setGoal(3000).join()
                runCurrent()
                // A record another athlete's is not changed, and the refusal is said visibly.
                assertNull(session.goal)
                assertEquals(SuggestionsHolder.GOAL_OTHER_ATHLETE, holder.state.value.error)
                // A selection that moved on since the analysis refuses the save too.
                session.analyses = { _, _ -> context.copy(record = record.copy(athleteId = "runner")) }
                session.stored = record.copy(athleteId = "runner")
                holder.analyse().join()
                runCurrent()
                session.epoch++
                holder.setGoal(3000).join()
                runCurrent()
                assertNull(session.goal)
                holder.analyse().join()
                runCurrent()
                session.goalResult = PlanDetailsWriteResult.Uncertain("The folder may still change.")
                holder.setGoal(3000).join()
                runCurrent()
                // The unified wording: an unverified goal edit leaves the desktop's out-of-date notice.
                assertEquals(SuggestionsHolder.PLAN_DETAILS_OUTDATED, holder.state.value.planDetailsNotice)
            }
        }
}

/** The contract sessions never send HTTP; the engine exists only to build the client the session port names. */
@OptIn(InternalAPI::class)
private object NeverEngine : HttpClientEngine {
    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
    override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    override val config = HttpClientEngineConfig()

    override suspend fun execute(data: HttpRequestData): HttpResponseData = throw AssertionError("The contract tests never send HTTP.")

    override fun close() = Unit
}

/** A [SuggestionsSession] fake recording what the holder asks of it, for either platform profile. */
private class ContractSession : SuggestionsSession {
    val athlete = MutableStateFlow("runner")
    override val selectedAthleteId: StateFlow<String> = athlete
    override val writes = WriteCoordinator()
    var epoch = 0L
    override val selectionEpoch: Long get() = epoch
    override val client = IntervalsClient(NeverEngine, ApiCredentials("key"), IntervalsClient.BASE_URL, {}, {})
    override val athleteIds = listOf("coach", "runner")
    override val ownerId = "coach"

    var analyses: suspend (Long?, MethodId?) -> AnalysisContext = { _, _ -> error("the test sets analyses") }
    val folders = mutableListOf<Long?>()
    val writesLog = mutableListOf<String>()
    var goal: Triple<PlanRecord, Int, GoalBeforeLayoffRecord?>? = null
    var goalResult: PlanDetailsWriteResult = PlanDetailsWriteResult.Verified
    var stored: PlanRecord? = null
    var replacePrompt: CreateResult.NeedsReplaceConfirmation? = null
    var revisionResult: CreateResult = CreateResult.Busy
    val rejected = mutableListOf<Pair<String, String>>()
    var rejectFailure: Exception? = null
    var acceptGate: CompletableDeferred<Unit>? = null

    override suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ): AnalysisContext {
        folders += folderId
        return analyses(folderId, method).let { analysed ->
            folderId?.let { analysed.copy(folderId = it, accept = analysed.accept?.copy(folderId = it)) } ?: analysed
        }
    }

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
    ) {
        rejectFailure?.let { throw it }
        rejected += athleteId to fingerprint
    }

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult {
        writesLog += "workout:$athleteId"
        acceptGate?.await()
        return AcceptResult.Stale
    }

    override suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult {
        writesLog += "calendar:$athleteId"
        return AcceptResult.Stale
    }

    override suspend fun threshold(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult {
        writesLog += "threshold:$athleteId"
        return AcceptResult.Stale
    }

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult {
        goal = Triple(record, seconds, beforeLayoff)
        return goalResult
    }

    override suspend fun saveGoal(
        key: String,
        athleteId: String,
        transform: (PlanRecord) -> PlanRecord,
    ): PlanRecord? {
        val record = stored ?: return null
        return if (record.ownerId == ownerId && record.athleteId == athleteId) {
            transform(record).also { stored = it }
        } else {
            record
        }
    }

    override suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ) = replacePrompt ?: CreateResult.Failure("preflight", "No prompt")

    override suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: ReplaceToken?,
    ) = revisionResult

    override fun errorText(e: Exception) = e.message.orEmpty()

    override fun now() = LocalTime(9, 30)
}
