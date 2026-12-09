package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebSuggestionsHolderTest {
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

    private inner class Session : WebSuggestionsSession {
        override var athleteId = "runner"
        override var selectionEpoch = 0L
        var analyses: suspend () -> AnalysisContext = { context }
        val writes = mutableListOf<String>()
        var goal: Triple<PlanRecord, Int, GoalBeforeLayoffRecord?>? = null
        var goalResult: PlanDetailsWriteResult = PlanDetailsWriteResult.Verified
        var replacePrompt: CreateResult.NeedsReplaceConfirmation? = null
        var revisionResult: CreateResult = CreateResult.Busy
        val rejected = mutableListOf<Pair<String, String>>()
        var rejectFailure: Exception? = null

        val folders = mutableListOf<Long?>()

        override suspend fun analyse(): AnalysisContext {
            folders += null
            return analyses()
        }

        override suspend fun analyse(folderId: Long?): AnalysisContext {
            folders += folderId
            return analyses().let { analysed ->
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
        ): AcceptResult {
            writes += "workout:$athleteId"
            return AcceptResult.Stale
        }

        override suspend fun threshold(
            athleteId: String,
            action: SuggestionAction.WriteThreshold,
        ): AcceptResult {
            writes += "threshold:$athleteId"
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
            token: ReplaceToken,
        ) = revisionResult

        override fun errorText(error: Exception) = error.message.orEmpty()
    }

    @Test
    fun aPickedNonAppliedPlanCanAcceptItsLibraryEdit() =
        runTest {
            val session = Session()
            val record = PlanRecord(2, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            session.analyses = { context.copy(record = record, suggestions = listOf(edit, thresholdCard, away)) }
            val holder = WebSuggestionsHolder(session, this, { LocalTime(9, 30) }) {}
            holder.load()
            runCurrent()
            holder.selectFolder(2)
            runCurrent()

            assertEquals(listOf(null, 2L), session.folders)
            assertEquals(2L, holder.state.value.picked)
            assertEquals(LocalTime(9, 30), holder.state.value.analysedAt)
            // An Away revision replaces the applied plan; selecting another folder cannot authorize that operation.
            holder.accept(away)
            assertNull(holder.state.value.revision)
            assertTrue(session.writes.isEmpty())
            holder.accept(edit)
            runCurrent()
            assertEquals(listOf("workout:runner"), session.writes)
            // A later analysis keeps the plan picked.
            holder.load()
            runCurrent()
            assertEquals(2L, session.folders.last())
        }

    @Test
    fun aPickedNonAppliedPlanCanSaveItsGoal() =
        runTest {
            val session = Session()
            val record = PlanRecord(2, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            session.analyses = { context.copy(record = record) }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.selectFolder(2)
            runCurrent()
            holder.setGoal(3300)
            runCurrent()
            assertEquals(2L, session.goal?.first?.folderId)
            assertEquals(3300, session.goal?.second)
            assertTrue(session.writes.isEmpty())
        }

    @Test
    fun theAnalysisFollowsTheAppliedPlanAsItChanges() =
        runTest {
            val session = Session()
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            // Another plan is applied, here or elsewhere: the next analysis is of it, not of the first one analysed.
            session.analyses = { context.copy(folderId = 3, appliedFolderId = 3) }
            holder.load()
            runCurrent()
            assertEquals(listOf<Long?>(null, null), session.folders)
            assertNull(holder.state.value.picked)
            holder.accept(edit)
            runCurrent()
            assertEquals(listOf("workout:runner"), session.writes)

            // A pick that becomes the applied plan is dropped, and so is a pick once the web applies a plan.
            session.analyses = { context.copy(appliedFolderId = 2) }
            holder.selectFolder(2)
            runCurrent()
            assertNull(holder.state.value.picked)
            session.analyses = { context.copy(appliedFolderId = 3) }
            holder.selectFolder(2)
            runCurrent()
            assertEquals(2L, holder.state.value.picked)
            holder.followApplied()
            holder.load()
            runCurrent()
            assertNull(session.folders.last())
        }

    @Test
    fun rejectRemovesOnlyTheReviewedCardForTheSelectedAthlete() =
        runTest {
            val session = Session()
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.reject(edit)
            runCurrent()
            assertEquals(listOf("runner" to "edit"), session.rejected)
            assertEquals(
                listOf(thresholdCard),
                holder.state.value.context
                    ?.suggestions,
            )
            session.selectionEpoch++
            holder.reject(thresholdCard)
            assertEquals(1, session.rejected.size)
        }

    @Test
    fun rejectFailureLeavesTheCardVisibleAndExplainsTheFailure() =
        runTest {
            val session = Session()
            session.rejectFailure = IllegalStateException("Browser history is unavailable")
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.reject(edit)
            runCurrent()
            assertEquals(
                context.suggestions,
                holder.state.value.context
                    ?.suggestions,
            )
            assertEquals("Browser history is unavailable", holder.state.value.error)
        }

    @Test
    fun analysisCanBeRetriedAfterAPendingWriteIsCleared() =
        runTest {
            val session = Session()
            session.analyses = { throw IllegalStateException("A write is pending") }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            assertEquals("A write is pending", holder.state.value.error)
            session.analyses = { context }
            holder.load()
            runCurrent()
            assertNull(holder.state.value.error)
            assertEquals(context, holder.state.value.context)
        }

    @Test
    fun awayCalendarChangedNoticeSurvivesSuggestionReload() =
        runTest {
            val session = Session()
            val prompt = CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
            session.replacePrompt = prompt
            session.revisionResult = prompt
            session.analyses = { context.copy(suggestions = listOf(away)) }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()

            holder.accept(away)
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
            holder.load()
            runCurrent()
            assertTrue(
                holder.state.value.replace
                    ?.changed == true,
            )
        }

    @Test
    fun thresholdNeedsConfirmationAndOldSelectionCannotWrite() =
        runTest {
            val session = Session()
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.accept(thresholdCard)
            assertEquals(emptyList(), session.writes)
            assertEquals(
                threshold,
                holder.state.value.confirming
                    ?.write,
            )
            session.selectionEpoch++
            holder.confirmThreshold()
            holder.accept(edit)
            assertEquals(emptyList(), session.writes)
            assertNull(holder.state.value.confirming)
        }

    @Test
    fun workoutAndConfirmedThresholdUseTheirOwnWritePaths() =
        runTest {
            val session = Session()
            var recoveryChecks = 0
            val holder = WebSuggestionsHolder(session, this) { recoveryChecks++ }
            holder.load()
            runCurrent()
            holder.accept(edit)
            runCurrent()
            assertEquals(listOf("workout:runner"), session.writes)
            assertEquals(AcceptResult.Stale, holder.state.value.result)
            holder.load()
            runCurrent()
            holder.accept(thresholdCard)
            holder.confirmThreshold()
            runCurrent()
            assertEquals(listOf("workout:runner", "threshold:runner"), session.writes)
            assertEquals(2, recoveryChecks)
        }

    @Test
    fun aSupersededAnalysisNeverShowsItsCards() =
        runTest {
            val session = Session()
            val first = CompletableDeferred<AnalysisContext>()
            session.analyses = { first.await() }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            session.athleteId = "other"
            session.selectionEpoch++
            session.analyses = { context.copy(suggestions = emptyList()) }
            holder.load()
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

    // Analysis cost (UNIFY_PLAN B-2): a superseded web analysis keeps running every read it started, where the desktop's
    // is cancelled. The shared Suggestions holder (UNIFY_PLAN P6) cancels it; this test is turned on then.
    @Ignore
    @Test
    fun aSupersededAnalysisIsCancelledSoItStopsReading() =
        runTest {
            val session = Session()
            val first = CompletableDeferred<AnalysisContext>()
            var cancelled = 0
            session.analyses = {
                try {
                    first.await()
                } catch (e: CancellationException) {
                    cancelled++
                    throw e
                }
            }
            val holder = WebSuggestionsHolder(session, backgroundScope) {}
            holder.load()
            runCurrent()

            session.analyses = { context }
            holder.load()
            runCurrent()

            assertEquals(1, cancelled)
        }

    @Test
    fun writesStayLockedUntilRecoveryRefreshCompletes() =
        runTest {
            val session = Session()
            val recovery = CompletableDeferred<Unit>()
            val holder = WebSuggestionsHolder(session, this) { recovery.await() }
            holder.load()
            runCurrent()
            holder.accept(edit)
            runCurrent()
            assertTrue(holder.state.value.writing)
            holder.accept(edit)
            assertEquals(listOf("workout:runner"), session.writes)
            recovery.complete(Unit)
            runCurrent()
            assertEquals(false, holder.state.value.writing)
        }

    @Test
    fun manualGoalAndGoalSuggestionKeepTheReviewedLayoffBasis() =
        runTest {
            val session = Session()
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            val from = GoalBeforeLayoff(today, 3000, today)
            val card = edit.copy(fingerprint = "goal", action = SuggestionAction.StoreGoal(GoalUpdate(3030, from)))
            session.analyses = { context.copy(record = record, suggestions = listOf(card)) }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.setGoal(3200)
            runCurrent()
            assertEquals(Triple(record, 3200, null), session.goal)
            assertEquals("Goal saved and plan details updated.", holder.state.value.notice)
            holder.load()
            runCurrent()
            holder.accept(card)
            runCurrent()
            assertEquals(3030, session.goal?.second)
            assertEquals(GoalBeforeLayoffRecord(today.toString(), 3000, today.toString()), session.goal?.third)
        }

    @Test
    fun foreignOrStaleSelectionCannotSaveAndUncertainWriteIsVisible() =
        runTest {
            val session = Session()
            val record = PlanRecord(1, "coach", "other", "DANIELS")
            session.analyses = { context.copy(record = record) }
            val holder = WebSuggestionsHolder(session, this) {}
            holder.load()
            runCurrent()
            holder.setGoal(3000)
            assertNull(session.goal)
            assertTrue(
                holder.state.value.error!!
                    .contains("another athlete"),
            )
            session.analyses = { context.copy(record = record.copy(athleteId = "runner")) }
            holder.load()
            runCurrent()
            session.selectionEpoch++
            holder.setGoal(3000)
            assertNull(session.goal)
            holder.load()
            runCurrent()
            session.goalResult = PlanDetailsWriteResult.Uncertain("The folder may still change.")
            holder.setGoal(3000)
            runCurrent()
            assertTrue(
                holder.state.value.notice!!
                    .contains("folder may still change"),
            )
        }
}
