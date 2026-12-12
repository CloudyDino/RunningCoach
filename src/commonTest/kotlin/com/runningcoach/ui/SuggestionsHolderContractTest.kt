package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AthleteSelectionChange
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared holder contracts run on both JVM and wasm against fake desktop and browser profiles. The browser profile
 * supplies a journal, partial history and a required athlete time zone; the desktop profile restores without a journal.
 * These tests cover holder-owned state and guards; service and Compose behavior has separate platform tests.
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
        for (platform in SuggestionsFakeProfile.entries) {
            val session = ContractSession(platform)
            session.analyses = { _, _ -> context }
            val holder = SuggestionsHolder(session, backgroundScope, platform.policy, session.historyGate)
            Profile(session, holder, platform).body()
        }
    }

    private class Profile(
        val session: ContractSession,
        val holder: SuggestionsHolder,
        val platform: SuggestionsFakeProfile,
    ) {
        val policy: AcceptPolicy get() = platform.policy
    }

    @Test
    fun selectingAnotherFolderDropsCardsEvenWhenItsAnalysisFails() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                session.analyses = { _, _ -> throw IllegalStateException("private analysis detail") }

                holder.selectFolder(2).join()
                runCurrent()

                val state = holder.state.value
                assertEquals(2L, state.selectedFolderId)
                assertEquals(emptyList(), state.context?.suggestions)
                assertNull(state.context?.accept)
                assertEquals(LOAD_FAILED, state.error)
            }
        }

    @Test
    fun manualAnalysisOnlyRunsAgainAfterInputsBecomeStale() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                assertEquals(1, session.folders.size)
                holder.analyseIfStale().join()
                runCurrent()
                assertEquals(1, session.folders.size)

                holder.markStale()
                holder.markStale()
                holder.analyseIfStale().join()
                runCurrent()
                holder.analyseIfStale().join()
                runCurrent()
                assertEquals(2, session.folders.size)
            }
        }

    @Test
    fun choosingAMethodKeepsTheExternalFolderSelected() =
        runTest {
            bothProfiles {
                session.analyses = { folder, method ->
                    session.methods += method
                    context.copy(folderId = folder ?: 1L, methodKnown = method != null)
                }
                holder.analyse().join()
                holder.selectFolder(2).join()
                holder.chooseMethod(MethodId.DANIELS).join()
                runCurrent()

                assertEquals(2L, holder.state.value.selectedFolderId)
                assertEquals(2L, session.folders.last())
                assertEquals(MethodId.DANIELS, session.methods.last())
            }
        }

    @Test
    fun browserCalendarAcceptRequiresTheZoneAndJournalsOnlyAfterThatGuard() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.BROWSER)
            val card = edit.copy(action = SuggestionAction.CalendarEdit, calendarWorkout = true)
            val check = CalendarCheck(0, emptyList(), false, AthleteSettings(), analysedToday = today)
            session.analyses = { _, _ -> context.copy(calendar = check, suggestions = listOf(card)) }
            val holder = SuggestionsHolder(session, backgroundScope, BrowserAcceptPolicy, session.historyGate)
            holder.analyse().join()
            holder.accept(card).join()
            runCurrent()
            assertIs<AcceptResult.NotWritable>(holder.state.value.result)
            assertTrue(session.journal.entries.isEmpty())
            assertTrue(session.writesLog.isEmpty())

            session.athleteZoneConfigured = true
            holder.analyse().join()
            holder.accept(card).join()
            runCurrent()
            assertEquals(AcceptResult.Stale, holder.state.value.result)
            assertEquals(listOf("pending:calendar", "sent:calendar"), session.journal.entries)
            assertEquals(listOf("calendar:runner"), session.writesLog)
        }

    @Test
    fun aBusyThresholdIsShownWithoutASecondAnalysis() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                val analysesBefore = session.folders.size
                session.thresholdResult = AcceptResult.Busy
                holder.accept(thresholdCard).join()
                holder.confirmThreshold().join()
                runCurrent()
                assertEquals(AcceptResult.Busy, holder.state.value.result)
                assertEquals(analysesBefore, session.folders.size)
            }
        }

    @Test
    fun fakeProfilesModelJournalHistoryAndZoneCapabilities() =
        runTest {
            val web = ContractSession(SuggestionsFakeProfile.BROWSER)
            val desktop = ContractSession(SuggestionsFakeProfile.DESKTOP)
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            web.analyses = { _, _ -> context.copy(record = record) }
            desktop.analyses = { _, _ -> context.copy(record = record) }
            val webHolder = SuggestionsHolder(web, backgroundScope, BrowserAcceptPolicy, web.historyGate)
            val desktopHolder = SuggestionsHolder(desktop, backgroundScope, DesktopAcceptPolicy, desktop.historyGate)
            webHolder.analyse().join()
            desktopHolder.analyse().join()
            webHolder.setGoal(3300).join()
            desktopHolder.setGoal(3300).join()
            assertEquals(listOf("pending:goal", "sent:goal"), web.journal.entries)
            assertTrue(desktop.journal.entries.isEmpty())

            val loose = edit.copy(action = SuggestionAction.CalendarEdit, calendarWorkout = true)
            val check = CalendarCheck(0, emptyList(), false, AthleteSettings(), analysedToday = today)
            web.analyses = { _, _ -> context.copy(record = record, calendar = check, suggestions = listOf(loose)) }
            desktop.analyses = { _, _ -> context.copy(record = record, calendar = check, suggestions = listOf(loose)) }
            webHolder.analyse().join()
            desktopHolder.analyse().join()
            webHolder.accept(loose).join()
            runCurrent()
            assertIs<AcceptResult.NotWritable>(webHolder.state.value.result)
            assertEquals(listOf("pending:goal", "sent:goal"), web.journal.entries)
            assertTrue(web.writesLog.isEmpty())
            web.athleteZoneConfigured = true
            webHolder.analyse().join()
            webHolder.accept(loose).join()
            runCurrent()
            assertEquals(listOf("pending:goal", "sent:goal", "pending:calendar", "sent:calendar"), web.journal.entries)
            desktopHolder.accept(loose).join()
            runCurrent()
            assertTrue(desktop.journal.entries.isEmpty())
            assertTrue(web.historyGate.partialHistory)
            assertFalse(desktop.historyGate.partialHistory)
            assertTrue(SuggestionsFakeProfile.BROWSER.athleteZoneRequired)
            assertFalse(SuggestionsFakeProfile.DESKTOP.athleteZoneRequired)
        }

    @Test
    fun aPartialHistoryGateControlsSelectionAnalysisInsteadOfTheAcceptPolicy() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.DESKTOP)
            session.analyses = { _, _ -> context }
            val customPolicy = object : AcceptPolicy by DesktopAcceptPolicy {}
            val notReadyGate = ContractHistoryGate(partialHistory = true, ready = false)
            val holder = SuggestionsHolder(session, backgroundScope, customPolicy, notReadyGate)
            runCurrent()

            session.athlete.value = "other"
            session.epoch++
            runCurrent()

            assertTrue(session.folders.isEmpty())
            assertEquals(1L, holder.state.value.selectionEpoch)
            assertTrue(notReadyGate.partialHistory)
        }

    @Test
    fun shellSummaryFollowerTracksTheHolderAnalysisForEachAthlete() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.BROWSER)
            session.analyses = { _, _ -> context }
            val holder = SuggestionsHolder(session, backgroundScope, BrowserAcceptPolicy, session.historyGate)
            val summary = SuggestionsSummary(backgroundScope, { error("The holder supplies this analysis") }, { it.message.orEmpty() })
            val follower = backgroundScope.launch { followSuggestionsSummary(summary, holder) }

            holder.analyse().join()
            runCurrent()
            assertEquals("runner", summary.state.value.athleteId)

            session.athlete.value = "other"
            session.epoch++
            holder.analyse().join()
            runCurrent()

            assertEquals("other", summary.state.value.athleteId)
            assertEquals(context, summary.state.value.suggestions.context)
            follower.cancel()
        }

    @Test
    fun aLostAcceptResponseIsReconciledBeforeTheHolderReanalyses() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.BROWSER)
            session.analyses = { _, _ -> context }
            session.acceptFailure = IntervalsApiException("PUT", "/athlete/runner/workouts/1", 503, "response lost")
            val holder = SuggestionsHolder(session, backgroundScope, BrowserAcceptPolicy, session.historyGate)
            holder.analyse().join()

            holder.accept(edit).join()
            runCurrent()

            assertEquals(listOf("pending:workout", "settled:workout"), session.journal.entries)
            assertEquals(2, session.folders.size)
            assertContains(
                holder.state.value.error
                    .orEmpty(),
                SuggestionsHolder.CHECK_INTERVALS_MESSAGE,
            )
            assertEquals(
                context.suggestions,
                holder.state.value.context
                    ?.suggestions,
            )
        }

    @Test
    fun aRecoveryRefreshFailureKeepsTheSuccessfulWriteCards() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.BROWSER)
            session.analyses = { _, _ -> context }
            session.afterWriteAction = { throw IllegalStateException("private recovery detail") }
            val holder = SuggestionsHolder(session, backgroundScope, BrowserAcceptPolicy, session.historyGate)
            holder.analyse().join()

            holder.accept(edit).join()
            runCurrent()

            assertEquals(
                context.suggestions,
                holder.state.value.context
                    ?.suggestions,
            )
            assertEquals(SuggestionsHolder.CHECK_UNFINISHED_WRITES, holder.state.value.error)
            assertTrue(session.logMessages.any { it.contains("IllegalStateException") })
            assertFalse(session.logMessages.any { it.contains("private recovery detail") })
        }

    @Test
    fun aDesktopNotAppliedReplaceReadLeavesApplyDisabledWithoutAnError() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.DESKTOP)
            session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
            session.replacementResult = CreateResult.Failure("POST", PlanWriter.NOT_APPLIED)
            val holder = SuggestionsHolder(session, backgroundScope, DesktopAcceptPolicy, session.historyGate)

            holder.analyse().join()
            runCurrent()

            assertNull(holder.state.value.error)
            assertNull(
                holder.state.value.replace
                    ?.prompt,
            )
            assertEquals(
                listOf(away),
                holder.state.value.context
                    ?.suggestions,
            )
        }

    @Test
    fun loadErrorsUseTheCredentialAndOnlyCoachedAthleteIds() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.BROWSER)
            val coached = IntervalsApiException("GET", "/athlete/runner/events", 403, "private body")
            val owner = IntervalsApiException("GET", "/athlete/coach/events", 403, "private body")
            assertContains(loadErrorText(coached, session), "Synthetic Runner hasn't allowed apps")
            assertFalse(loadErrorText(owner, session).contains("Coach hasn't allowed apps"))
        }

    @Test
    fun anUnexpectedLoadFailureLogsOnlyItsClassOnBothProfiles() =
        runTest {
            bothProfiles {
                session.analyses = { _, _ -> throw IllegalStateException("private analysis detail") }

                holder.analyse().join()

                assertEquals(LOAD_FAILED, holder.state.value.error)
                assertTrue(session.logMessages.any { it == "Load failed: IllegalStateException" })
                assertFalse(session.logMessages.any { it.contains("private analysis detail") })
            }
        }

    @Test
    fun injuryDatePickerBoundsAreSharedAcrossPlatforms() {
        val began = today.minusDays(5)
        assertTrue(injuryDateSelectable(began, today, began))
        assertTrue(injuryDateSelectable(today, today, began))
        assertFalse(injuryDateSelectable(began.minusDays(1), today, began))
        assertFalse(injuryDateSelectable(today.plusDays(1), today, began))
    }

    @Test
    fun onlyAReviewedCardCanBeAccepted() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                holder.accept(edit.copy(fingerprint = "not-reviewed")).join()
                runCurrent()
                assertTrue(session.writesLog.isEmpty())
                assertEquals(0, holder.changes.value)
            }
        }

    @Test
    fun rejectRemovesOnlyTheReviewedCardForTheCurrentSelection() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()

                holder.reject(edit).join()

                assertEquals(
                    listOf(thresholdCard),
                    holder.state.value.context
                        ?.suggestions,
                )
                assertEquals(listOf("runner" to edit.fingerprint), session.rejected)
            }
        }

    @Test
    fun aFailedRejectLeavesTheReviewedCardVisible() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                session.rejectFailure = IllegalStateException("reject failed")

                holder.reject(edit).join()

                assertEquals(
                    context.suggestions,
                    holder.state.value.context
                        ?.suggestions,
                )
                assertEquals("reject failed", holder.state.value.error)
            }
        }

    @Test
    fun rejectRefusesASelectionChangeBeforeThePreferencesTransform() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                session.rejectChangesEpoch = true
                session.suppressSelectionEvents = true

                holder.reject(edit).join()

                assertTrue(session.rejected.isEmpty())
                assertEquals(0L, holder.state.value.selectionEpoch)
                assertEquals(1L, session.epoch)
                assertNull(holder.state.value.error)
            }
        }

    @Test
    fun quickAwayAndBackSwitchResetsTheHolderAtTheFinalEpoch() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                val previous = session.epoch
                session.athlete.value = "other"
                session.epoch++
                session.athlete.value = "runner"
                session.epoch++
                runCurrent()
                assertEquals("runner", holder.state.value.athleteId)
                assertEquals(previous + 2, holder.state.value.selectionEpoch)
                assertTrue(holder.state.value.context == null || holder.state.value.context == context)
            }
        }

    @Test
    fun aFreshReadKeepsTheHeaderWhileItsCardsReload() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                val analysedAt = holder.state.value.analysedAt
                val pending = CompletableDeferred<AnalysisContext>()
                session.analyses = { _, _ -> pending.await() }
                val reload = holder.analyse()
                runCurrent()
                assertTrue(holder.state.value.loading)
                assertEquals(analysedAt, holder.state.value.analysedAt)
                assertEquals(
                    emptyList(),
                    holder.state.value.context
                        ?.suggestions,
                )
                pending.complete(context)
                reload.join()
                runCurrent()
            }
        }

    @Test
    fun writeStaysLockedUntilAfterWriteRecoveryRefreshCompletes() =
        runTest {
            bothProfiles {
                val refresh = CompletableDeferred<Unit>()
                session.afterWriteAction = { refresh.await() }
                holder.analyse().join()
                runCurrent()
                val write = holder.accept(edit)
                runCurrent()
                assertTrue(holder.state.value.writing)
                holder.accept(edit).join()
                runCurrent()
                assertEquals(listOf("workout:runner"), session.writesLog)
                assertEquals(0, session.afterWriteCalls)
                refresh.complete(Unit)
                write.join()
                runCurrent()
                assertEquals(1, session.afterWriteCalls)
                assertFalse(holder.state.value.writing)
            }
        }

    @Test
    fun revisionBeginsTheHolderLockBeforeLaunchingAndFinishesItAfterRecovery() =
        runTest {
            bothProfiles {
                val gate = CompletableDeferred<Unit>()
                session.revisionGate = gate
                session.replacePrompt =
                    CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                holder.analyse().join()
                runCurrent()
                assertEquals(
                    session.replacePrompt,
                    holder.state.value.replace
                        ?.prompt,
                )
                val write = holder.accept(away)
                runCurrent()
                assertTrue(holder.state.value.writing, "state=${holder.state.value}; writes=${session.writesLog}")
                holder.accept(away).join()
                runCurrent()
                assertEquals(listOf("revision:runner"), session.writesLog)
                gate.complete(Unit)
                write.join()
                runCurrent()
                assertFalse(holder.state.value.writing)
                assertEquals(1, holder.changes.value)
            }
        }

    @Test
    fun aStoppedRevisionStillRefreshesRecoveryAndReleasesTheHolderLock() =
        runTest {
            bothProfiles {
                session.replacePrompt =
                    CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                session.revisionFailure = IllegalStateException("private revision detail")
                holder.analyse().join()
                val write = holder.accept(away)
                write.join()
                runCurrent()
                assertFalse(holder.state.value.writing)
                assertEquals(1, holder.changes.value)
                assertEquals(1, session.afterWriteCalls)
                assertContains(
                    holder.state.value.error
                        .orEmpty(),
                    SuggestionsHolder.CHECK_INTERVALS_MESSAGE,
                )
                assertTrue(session.logMessages.any { it.contains("IllegalStateException") })
                assertFalse(session.logMessages.any { it.contains("private revision detail") })
            }
        }

    @Test
    fun unexpectedAcceptAndThresholdFailuresAreVisibleAndSafe() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                runCurrent()
                session.acceptFailure = IllegalStateException("private failure detail")
                holder.accept(edit).join()
                runCurrent()
                assertContains(
                    holder.state.value.error
                        .orEmpty(),
                    SuggestionsHolder.CHECK_INTERVALS_MESSAGE,
                )
                assertTrue(session.logMessages.any { it.contains("IllegalStateException") })
                assertFalse(session.logMessages.any { it.contains("private failure detail") })
                assertFalse(holder.state.value.writing)

                session.acceptFailure = null
                holder.analyse().join()
                runCurrent()
                holder.accept(thresholdCard).join()
                session.thresholdFailure = IllegalStateException("private threshold detail")
                holder.confirmThreshold().join()
                runCurrent()
                assertContains(
                    holder.state.value.error
                        .orEmpty(),
                    SuggestionsHolder.CHECK_THRESHOLD_MESSAGE,
                )
                assertTrue(session.logMessages.any { it.contains("IllegalStateException") })
                assertFalse(session.logMessages.any { it.contains("private threshold detail") })
                assertFalse(holder.state.value.writing)
            }
        }

    @Test
    fun acceptKeepsTheCapturedAthleteWhenSelectionChangesDuringTheWrite() =
        runTest {
            val session = ContractSession(SuggestionsFakeProfile.DESKTOP)
            session.analyses = { _, _ -> context }
            session.acceptGate = CompletableDeferred()
            val holder = SuggestionsHolder(session, backgroundScope, DesktopAcceptPolicy, session.historyGate)
            holder.analyse().join()

            val write = holder.accept(edit)
            runCurrent()
            session.athlete.value = "other"
            session.epoch++
            runCurrent()
            session.acceptGate!!.complete(Unit)
            write.join()

            assertEquals(listOf("workout:runner"), session.writesLog)
            assertNull(holder.state.value.result)
        }

    @Test
    fun aGoalFailureIsVisibleAndUsesThePlanDetailsCheckMessage() =
        runTest {
            bothProfiles {
                val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
                session.analyses = { _, _ -> context.copy(record = record) }
                session.goalFailure = PreferencesException("private preferences detail", IllegalStateException("private cause"))
                holder.analyse().join()
                holder.setGoal(3300).join()
                runCurrent()
                assertContains(
                    holder.state.value.error
                        .orEmpty(),
                    SuggestionsHolder.CHECK_PLAN_DETAILS_MESSAGE,
                )
                assertTrue(session.logMessages.any { it.contains("PreferencesException") })
                assertFalse(session.logMessages.any { it.contains("private preferences detail") })
                assertFalse(holder.state.value.writing)
            }
        }

    @Test
    fun desktopBusyAndRefusedGoalsAreErrorsBeforeAnyLocalSave() =
        runTest {
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            val results =
                listOf(
                    PlanDetailsWriteResult.Busy to SuggestionsHolder.GOAL_BUSY_MESSAGE,
                    PlanDetailsWriteResult.Refused("The folder is not writable.") to "The folder is not writable.",
                )
            for ((result, message) in results) {
                val session = ContractSession(SuggestionsFakeProfile.DESKTOP)
                session.analyses = { _, _ -> context.copy(record = record) }
                session.goalResult = result
                val holder = SuggestionsHolder(session, backgroundScope, DesktopAcceptPolicy, session.historyGate)
                holder.analyse().join()

                holder.setGoal(3300).join()

                assertNull(session.goal)
                assertEquals(message, holder.state.value.error)
                assertNull(holder.state.value.planDetailsNotice)
            }
        }

    @Test
    fun browserGoalOutcomesHaveDistinctMessagesAndMissingRecordsAreNotForeign() =
        runTest {
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            val results =
                listOf(
                    PlanDetailsWriteResult.Busy to SuggestionsHolder.GOAL_BUSY_MESSAGE,
                    PlanDetailsWriteResult.Refused("The folder is not writable.") to "The folder is not writable.",
                    PlanDetailsWriteResult.Uncertain("The folder may still change.") to "The folder may still change.",
                )
            for ((result, message) in results) {
                val session = ContractSession(SuggestionsFakeProfile.BROWSER)
                session.analyses = { _, _ -> context.copy(record = record) }
                session.goalResult = result
                val holder = SuggestionsHolder(session, backgroundScope, BrowserAcceptPolicy, session.historyGate)
                holder.analyse().join()
                holder.setGoal(3300).join()
                runCurrent()
                assertEquals(message, holder.state.value.error ?: holder.state.value.planDetailsNotice)
            }
            val missing = ContractSession(SuggestionsFakeProfile.BROWSER)
            missing.analyses = { _, _ -> context.copy(record = null) }
            val holder = SuggestionsHolder(missing, backgroundScope, BrowserAcceptPolicy, missing.historyGate)
            holder.analyse().join()
            holder.setGoal(3300).join()
            assertNull(holder.state.value.error)
            assertFalse(holder.state.value.error == SuggestionsHolder.GOAL_OTHER_ATHLETE)
        }

    @Test
    fun aRefusedGoalReanalysesLocalChangesButBusyDoesNot() =
        runTest {
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            for (profile in SuggestionsFakeProfile.entries) {
                val session = ContractSession(profile)
                session.analyses = { _, _ ->
                    context.copy(record = session.goal?.let { it.first.copy(goalTimeSec = it.second) } ?: record)
                }
                session.goalResult = PlanDetailsWriteResult.Refused("The folder reread failed.")
                session.goalSavesBeforeRefused = true
                val holder = SuggestionsHolder(session, backgroundScope, profile.policy, session.historyGate)
                holder.analyse().join()

                holder.setGoal(3300).join()
                runCurrent()

                assertEquals(2, session.folders.size)
                assertEquals(
                    3300,
                    holder.state.value.context
                        ?.record
                        ?.goalTimeSec,
                )
                assertEquals("The folder reread failed.", holder.state.value.error)

                val busy = ContractSession(profile)
                busy.analyses = { _, _ -> context.copy(record = record) }
                busy.goalResult = PlanDetailsWriteResult.Busy
                val busyHolder = SuggestionsHolder(busy, backgroundScope, profile.policy, busy.historyGate)
                busyHolder.analyse().join()

                busyHolder.setGoal(3300).join()
                runCurrent()

                assertEquals(1, busy.folders.size)
                assertEquals(SuggestionsHolder.GOAL_BUSY_MESSAGE, busyHolder.state.value.error)
            }
        }

    @Test
    fun replacementReadFailureIsShownRatherThanSilentlyDisablingApply() =
        runTest {
            bothProfiles {
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                session.replacementFailure = IntervalsApiException("GET", "/athlete/runner/training-plan", 503, "private body")
                holder.analyse().join()
                runCurrent()
                assertContains(
                    holder.state.value.error
                        .orEmpty(),
                    "HTTP 503",
                )
                assertNull(
                    holder.state.value.replace
                        ?.prompt,
                )
            }
        }

    @Test
    fun revisionResultsFromAnOldEpochAreNotShown() =
        runTest {
            bothProfiles {
                session.replacePrompt =
                    CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                session.revisionResult = CreateResult.Busy
                session.revisionGate = CompletableDeferred()
                session.revisionChangesEpoch = true
                session.suppressSelectionEvents = true
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                holder.analyse().join()
                val write = holder.accept(away)
                runCurrent()
                session.revisionGate!!.complete(Unit)
                write.join()
                assertNull(holder.state.value.revision)
                assertEquals(0L, holder.state.value.selectionEpoch)
                assertEquals(1L, session.epoch)
            }
        }

    @Test
    fun replacementRereadFromAnOldEpochCannotReplaceTheCurrentNotice() =
        runTest {
            bothProfiles {
                val shown = CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, today), ReplaceToken(1, listOf(10L)))
                val reread = CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 0, today), ReplaceToken(1, emptyList()))
                session.replacePrompt = shown
                session.revisionResult = reread
                session.revisionChangesEpoch = true
                session.suppressSelectionEvents = true
                session.analyses = { _, _ -> context.copy(suggestions = listOf(away)) }
                holder.analyse().join()

                holder.accept(away).join()

                assertEquals(
                    shown,
                    holder.state.value.replace
                        ?.prompt,
                )
                assertFalse(
                    holder.state.value.replace
                        ?.changed == true,
                )
                assertEquals(1L, session.epoch)
            }
        }

    @Test
    fun aStoppedWriteFromAnOldEpochDoesNotReplaceTheNewSelectionState() =
        runTest {
            bothProfiles {
                session.acceptFailure = IllegalStateException("private failure")
                session.acceptGate = CompletableDeferred()
                session.suppressSelectionEvents = true
                holder.analyse().join()
                val write = holder.accept(edit)
                runCurrent()
                session.epoch++
                session.acceptGate!!.complete(Unit)
                write.join()
                assertNull(holder.state.value.error)
                assertNull(holder.state.value.result)
                assertEquals(0L, holder.state.value.selectionEpoch)
                assertEquals(1L, session.epoch)
            }
        }

    @Test
    fun acceptedResultsFromAnOldEpochAreNotShown() =
        runTest {
            bothProfiles {
                session.acceptGate = CompletableDeferred()
                session.suppressSelectionEvents = true
                holder.analyse().join()
                val write = holder.accept(edit)
                runCurrent()
                session.epoch++
                session.acceptGate!!.complete(Unit)
                write.join()
                assertNull(holder.state.value.result)
                assertEquals(0L, holder.state.value.selectionEpoch)
                assertEquals(1L, session.epoch)
            }
        }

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
                if (policy === BrowserAcceptPolicy) {
                    assertNull(holder.state.value.revision)
                    assertTrue(session.writesLog.isEmpty())
                    assertEquals(0, holder.changes.value)
                } else {
                    assertEquals(CreateResult.Busy, holder.state.value.revision)
                    assertEquals(1, holder.changes.value)
                }

                holder.accept(edit).join()
                runCurrent()
                assertEquals(
                    if (policy === BrowserAcceptPolicy) listOf("workout:runner") else listOf("revision:runner", "workout:runner"),
                    session.writesLog,
                )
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
                assertTrue(session.logMessages.any { it == "Load failed: IllegalStateException" })
                assertFalse(session.logMessages.any { it.contains("A write is pending") })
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
                // The reload gets a fresh token, while the changed notice remains until the user resolves the stale card.
                assertEquals(
                    prompt,
                    holder.state.value.replace
                        ?.prompt,
                )
                assertEquals(
                    true,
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
    fun thresholdConfirmationIsDroppedWhenAnotherAthleteIsSelected() =
        runTest {
            bothProfiles {
                holder.analyse().join()
                holder.accept(thresholdCard).join()
                assertEquals(
                    threshold,
                    holder.state.value.confirming
                        ?.write,
                )

                session.athlete.value = "other"
                session.epoch++
                runCurrent()
                holder.confirmThreshold().join()

                assertNull(holder.state.value.confirming)
                assertTrue(session.writesLog.isEmpty())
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
                if (policy === BrowserAcceptPolicy) {
                    assertNull(holder.state.value.context)
                } else {
                    assertTrue(
                        holder.state.value.context!!
                            .suggestions
                            .isEmpty(),
                    )
                }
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
                // The desktop keeps its previous notice; the browser names the uncertain outcome itself.
                if (policy.saysGoalSaved) {
                    assertEquals("The folder may still change.", holder.state.value.planDetailsNotice)
                } else {
                    assertEquals(SuggestionsHolder.PLAN_DETAILS_OUTDATED, holder.state.value.planDetailsNotice)
                }
            }
        }
}

private enum class SuggestionsFakeProfile(
    val policy: AcceptPolicy,
    val journalWrites: Boolean,
    val partialHistory: Boolean,
    val athleteZoneRequired: Boolean,
) {
    DESKTOP(DesktopAcceptPolicy, journalWrites = false, partialHistory = false, athleteZoneRequired = false),
    BROWSER(BrowserAcceptPolicy, journalWrites = true, partialHistory = true, athleteZoneRequired = true),
}

private class FakeSuggestionsJournal(
    private val enabled: Boolean,
) {
    val entries = mutableListOf<String>()

    fun before(operation: String) {
        if (enabled) entries += "pending:$operation"
    }

    fun sent(operation: String) {
        if (enabled) entries += "sent:$operation"
    }

    fun settled(operation: String) {
        if (enabled) entries += "settled:$operation"
    }
}

internal class ContractHistoryGate(
    override val partialHistory: Boolean,
    ready: Boolean = true,
) : PlanHistoryGate {
    private val mutable = MutableStateFlow(PlanHistoryGateState(ready = ready))
    override val state: StateFlow<PlanHistoryGateState> = mutable
    var refreshCalls = 0

    override suspend fun refresh(athleteId: String) {
        refreshCalls++
        mutable.value = PlanHistoryGateState(athleteId = athleteId, ready = true)
    }

    override suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    ) {
        mutable.value = PlanHistoryGateState(athleteId = athleteId, ready = true)
    }
}

/** The fake engine exists only to build the client the session port names. */
@OptIn(InternalAPI::class)
private object NeverEngine : HttpClientEngine {
    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
    override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    override val config = HttpClientEngineConfig()

    override suspend fun execute(data: HttpRequestData): HttpResponseData = throw AssertionError("The contract tests never send HTTP.")

    override fun close() = Unit
}

/** A [SuggestionsSession] fake recording what the holder asks of it, for either platform profile. */
private class ContractSession(
    val platform: SuggestionsFakeProfile,
) : SuggestionsSession {
    val athlete = MutableStateFlow("runner")
    private val changes = MutableSharedFlow<AthleteSelectionChange>(replay = 1, extraBufferCapacity = 16)
    override val selectedAthleteId: StateFlow<String> = athlete
    override val selectionChanges = changes
    override val writes = WriteCoordinator()
    var epoch = 0L
        set(value) {
            field = value
            if (!suppressSelectionEvents) changes.tryEmit(AthleteSelectionChange(athlete.value, value))
        }
    override val selectionEpoch: Long get() = epoch
    override val client = IntervalsClient(NeverEngine, ApiCredentials("key", oauth = true), IntervalsClient.BASE_URL, {}, {})
    override val athleteIds = listOf("coach", "runner")
    override val ownerId = "coach"
    val journal = FakeSuggestionsJournal(platform.journalWrites)
    val historyGate = ContractHistoryGate(platform.partialHistory)
    var athleteZoneConfigured = false

    var analyses: suspend (Long?, MethodId?) -> AnalysisContext = { _, _ -> error("the test sets analyses") }
    val folders = mutableListOf<Long?>()
    val methods = mutableListOf<MethodId?>()
    val writesLog = mutableListOf<String>()
    var goal: Triple<PlanRecord, Int, GoalBeforeLayoffRecord?>? = null
    var goalResult: PlanDetailsWriteResult = PlanDetailsWriteResult.Verified
    var goalSavesBeforeRefused = false
    var goalFailure: Exception? = null
    var acceptFailure: Exception? = null
    var thresholdFailure: Exception? = null
    var thresholdResult: AcceptResult = AcceptResult.Stale
    var replacementFailure: Exception? = null
    var replacementResult: CreateResult? = null
    var revisionGate: CompletableDeferred<Unit>? = null
    var revisionChangesEpoch = false
    var revisionFailure: Exception? = null
    var acceptChangesEpoch = false
    var suppressSelectionEvents = false
    var afterWriteAction: suspend () -> Unit = {}
    var afterWriteCalls = 0
    val logMessages = mutableListOf<String>()
    var stored: PlanRecord? = null
    var replacePrompt: CreateResult.NeedsReplaceConfirmation? = null
    var revisionResult: CreateResult = CreateResult.Busy
    val rejected = mutableListOf<Pair<String, String>>()
    var rejectFailure: Exception? = null
    var rejectChangesEpoch = false
    var acceptGate: CompletableDeferred<Unit>? = null
    private var unreconciledAccept = false

    init {
        changes.tryEmit(AthleteSelectionChange(athlete.value, epoch))
    }

    override suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ): AnalysisContext {
        check(!unreconciledAccept) { "An earlier browser write must be reconciled." }
        folders += folderId
        return analyses(folderId, method).let { analysed ->
            folderId?.let { analysed.copy(folderId = it, accept = analysed.accept?.copy(folderId = it)) } ?: analysed
        }
    }

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
        selectionEpoch: Long,
    ) {
        if (rejectChangesEpoch) epoch++
        require(athleteId == selectedAthleteId.value && selectionEpoch == epoch) { "stale rejection" }
        rejectFailure?.let { throw it }
        rejected += athleteId to fingerprint
    }

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult {
        if (platform.journalWrites) {
            journal.before("workout")
            unreconciledAccept = true
        }
        writesLog += "workout:$athleteId"
        acceptGate?.await()
        if (acceptChangesEpoch) epoch++
        acceptFailure?.let { throw it }
        if (platform.journalWrites) {
            journal.sent("workout")
            unreconciledAccept = false
        }
        return AcceptResult.Stale
    }

    override suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult {
        if (platform.athleteZoneRequired && !athleteZoneConfigured) {
            return AcceptResult.NotWritable("Set your time zone in intervals.icu before editing.")
        }
        if (platform.journalWrites) journal.before("calendar")
        writesLog += "calendar:$athleteId"
        if (platform.journalWrites) journal.sent("calendar")
        return AcceptResult.Stale
    }

    override suspend fun threshold(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult {
        if (platform.journalWrites) journal.before("threshold")
        writesLog += "threshold:$athleteId"
        thresholdFailure?.let { throw it }
        if (platform.journalWrites) journal.sent("threshold")
        return thresholdResult
    }

    override suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): CreateResult {
        require(athleteId == selectedAthleteId.value && selectionEpoch == epoch) { "stale replacement read" }
        replacementFailure?.let { throw it }
        return replacementResult ?: replacePrompt ?: CreateResult.Failure("preflight", "No prompt")
    }

    override suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: com.runningcoach.app.ReplaceToken?,
    ): CreateResult {
        if (platform.journalWrites) journal.before("revision")
        writesLog += "revision:$athleteId"
        revisionGate?.await()
        revisionFailure?.let { throw it }
        if (revisionChangesEpoch) epoch++
        if (platform.journalWrites) journal.sent("revision")
        return revisionResult
    }

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult {
        if (platform.journalWrites) journal.before("goal")
        goalFailure?.let { throw it }
        if (goalResult != PlanDetailsWriteResult.Busy &&
            (goalResult !is PlanDetailsWriteResult.Refused || goalSavesBeforeRefused)
        ) {
            goal = Triple(record, seconds, beforeLayoff)
        }
        if (platform.journalWrites) journal.sent("goal")
        return goalResult
    }

    override suspend fun afterWrite() {
        afterWriteAction()
        if (unreconciledAccept) {
            journal.settled("workout")
            unreconciledAccept = false
        }
        afterWriteCalls++
    }

    override fun log(message: String) {
        logMessages += message
    }

    override fun errorText(e: Exception): String {
        if (e is IntervalsApiException) {
            return readLoadErrorText(e, client.oauth, athleteIds.drop(1)) { id -> if (id == "runner") "Synthetic Runner" else "Coach" }
        }
        if (e !is CancellationException) log("Suggestions failed: ${e::class.simpleName}")
        return e.message.orEmpty()
    }

    override fun now() = LocalTime(9, 30)
}
