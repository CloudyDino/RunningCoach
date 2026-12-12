package com.runningcoach.web

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptSession
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserPlanDetailsRecovery
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.PendingPlanDetails
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRecovery
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.WriteAccess
import com.runningcoach.app.analysisCurrentThresholdAnchor
import com.runningcoach.app.browserAcceptService
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.acceptPreferences
import com.runningcoach.testing.acceptReview
import com.runningcoach.testing.acceptUpstream
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.BrowserAcceptPolicy
import com.runningcoach.ui.NoSuggestionsRecovery
import com.runningcoach.ui.PendingWritesState
import com.runningcoach.ui.SuggestionsHolder
import com.runningcoach.ui.SuggestionsRecovery
import com.runningcoach.ui.SuggestionsSession
import com.runningcoach.ui.SuggestionsSummary
import com.runningcoach.ui.actionableCount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserSuggestionsWiringTest {
    @Test
    fun browserSessionLockIncludesSuggestionRecoveryBusyState() {
        val busy = MutableStateFlow(false)
        val recovery =
            object : SuggestionsRecovery {
                override val busy = busy

                override suspend fun refresh() = Unit
            }
        val lock = browserLockState(emptyList(), recovery)

        assertFalse(lock.isLocked())
        busy.value = true
        assertTrue(lock.isLocked())
    }

    @Test
    fun thresholdNeedsConfirmationBeforeTheBrowserWrites() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(calendar, journal)
                    val recovery = BrowserAcceptRecoveryController(COACH, store, service)
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val real =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            service,
                            threshold,
                            details,
                            recovery = NoSuggestionsRecovery,
                        ) {
                            "Read failed"
                        }
                    val anchor = assertNotNull(calendar.analysisCurrentThresholdAnchor(RUNNER))
                    val action = SuggestionAction.WriteThreshold(RUN_SETTINGS + 1, 450.0, anchor, METERS_PER_MILE / 4.0)
                    val card =
                        Suggestion(
                            "threshold",
                            "Threshold",
                            "Synthetic",
                            null,
                            null,
                            null,
                            true,
                            null,
                            null,
                            null,
                            null,
                            "threshold",
                            action,
                        )
                    val session =
                        object : SuggestionsSession by real {
                            override suspend fun analyse(
                                folderId: Long?,
                                method: MethodId?,
                            ) = real.analyse(folderId, method).copy(suggestions = listOf(card))
                        }
                    val holderScope = CoroutineScope(scope.coroutineContext + Job())
                    val holder =
                        SuggestionsHolder(
                            session,
                            holderScope,
                            BrowserAcceptPolicy,
                            com.runningcoach.ui.ContractHistoryGate(partialHistory = true),
                        )
                    holder.analyse().join()
                    holder.accept(card)
                    assertNotNull(holder.state.value.confirming)
                    assertTrue(upstream.writes().isEmpty())
                    holder.confirmThreshold()
                    val state = withTimeout(10_000) { holder.state.first { !it.writing && (it.result != null || it.error != null) } }
                    assertIs<AcceptResult.Success>(state.result, state.error)
                    assertTrue(upstream.writes().isNotEmpty())
                    holderScope.cancel()
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun browserAcceptPassesSelectionEpochIntoTheAcquiredWriteGate() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val changingGate =
                        object : WriteAccess by calendar.writes {
                            override suspend fun <T> runOrBusy(
                                athleteId: String,
                                busy: T,
                                block: suspend () -> T,
                            ): T =
                                calendar.writes.runOrBusy(athleteId, busy) {
                                    reads.select(COACH)
                                    reads.select(RUNNER)
                                    block()
                                }
                        }
                    val acceptSession =
                        object : AcceptSession by calendar {
                            override val writes: WriteAccess = changingGate
                        }
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(acceptSession, journal)
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val real =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            service,
                            threshold,
                            details,
                            recovery = NoSuggestionsRecovery,
                        ) { "Read failed" }
                    val review = acceptReview(calendar)
                    val epoch = real.selectionEpoch

                    val result = real.accept(review.suggestion, review.ctx, RUNNER, epoch)

                    assertEquals(AcceptResult.Stale, result)
                    val calendarEdit = review.suggestion.copy(action = SuggestionAction.CalendarEdit, calendarWorkout = true)
                    val calendarCheck = CalendarCheck(0, emptyList(), false, AthleteSettings(), analysedToday = LocalDate(2026, 12, 7))
                    val beforeCalendarGate = upstream.requests.size
                    assertEquals(
                        AcceptResult.Stale,
                        real.acceptCalendar(calendarEdit, calendarCheck, RUNNER, real.selectionEpoch),
                    )
                    assertEquals(beforeCalendarGate, upstream.requests.size)
                    assertTrue(upstream.writes().isEmpty())
                    assertTrue(journal.pending().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun pendingAcceptCanBeCheckedAndSuggestionsAnalysedAgain() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(calendar, journal)
                    val recovery = BrowserAcceptRecoveryController(COACH, store, service)
                    var recoveryChecks = 0
                    val suggestionRecovery =
                        object : SuggestionsRecovery {
                            private val checking = MutableStateFlow(false)
                            override val busy = checking

                            override suspend fun refresh() {
                                checking.value = true
                                try {
                                    recoveryChecks++
                                    recovery.refresh()
                                } finally {
                                    checking.value = false
                                }
                            }
                        }
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val real =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            service,
                            threshold,
                            details,
                            recovery = suggestionRecovery,
                        ) { "Read failed" }
                    val review = acceptReview(calendar)
                    val session =
                        object : SuggestionsSession by real {
                            override suspend fun analyse(
                                folderId: Long?,
                                method: MethodId?,
                            ) = real.analyse(folderId, method).copy(suggestions = listOf(review.suggestion))
                        }
                    val holderScope = CoroutineScope(scope.coroutineContext + Job())
                    val holder =
                        SuggestionsHolder(
                            session,
                            holderScope,
                            BrowserAcceptPolicy,
                            com.runningcoach.ui.ContractHistoryGate(partialHistory = true),
                        )
                    holder.analyse().join()
                    upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                    holder.accept(review.suggestion)
                    val failed = withTimeout(10_000) { holder.state.first { !it.writing && it.result != null } }
                    assertTrue(assertIs<AcceptResult.Failure>(failed.result).pending)
                    assertEquals(1, recoveryChecks)
                    assertTrue(
                        recovery.state.value.pending
                            .isNotEmpty(),
                    )
                    upstream.clearScripts()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    suggestionRecovery.refresh()
                    assertEquals(2, recoveryChecks)
                    if (recovery.state.value.pending
                            .isNotEmpty()
                    ) {
                        recovery.confirmChecked(pending.id)
                    }
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    holder.analyse().join()
                    assertIs<com.runningcoach.app.AnalysisContext>(holder.state.value.context, holder.state.value.error)
                    real.reject(RUNNER, "test-rejected", real.selectionEpoch)
                    assertTrue(checkNotNull(storedPreferences()).settings(RUNNER).rejectedFingerprints.contains("test-rejected"))
                    holderScope.cancel()
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun theSummaryAnalysesAFreshBrowserReadOnlyAsTheDesktopDoes() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val analysis = AnalysisService(BrowserSummaryAnalysis(calendar, BrowserRecordPresence(databaseName, COACH)))
                    // As the page's own analysis does, a browser with no record cannot analyse; the summary can.
                    assertFailsWith<Exception> { AnalysisService(calendar).analyse(null, null) }
                    val summary = SuggestionsSummary(scope, { analysis.analyse(null, null) }, { "Analysis failed" })
                    summary.load(RUNNER).join()
                    val state = summary.state.value
                    assertEquals(RUNNER, state.athleteId)
                    assertNull(state.suggestions.error, state.suggestions.error)
                    val context = assertNotNull(state.suggestions.context)
                    // With no plan record the plan's suggestions use Daniels and none is writable (AC 63).
                    assertTrue(!context.methodKnown)
                    assertTrue(context.suggestions.filter { it.action !is SuggestionAction.WriteThreshold }.none { it.writable })
                    assertEquals(actionableCount(context.suggestions), summary.pendingWritable.value[RUNNER])
                    assertNull(storedPreferences())
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun goalEditDoesNotChangeTheLocalRecordWhenRecoveryRefusesToOpen() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness(acceptUpstream()) {
                val preferences = acceptPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val accepting = browserAcceptService(calendar, journal)
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, RefusingPlanDetailsRecovery)
                    val session =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            accepting,
                            threshold,
                            details,
                            recovery = NoSuggestionsRecovery,
                        ) { "Read failed" }
                    val holderScope = CoroutineScope(coroutineContext + Job())
                    val holder =
                        SuggestionsHolder(
                            session,
                            holderScope,
                            BrowserAcceptPolicy,
                            com.runningcoach.ui.ContractHistoryGate(partialHistory = true),
                        )
                    holder.analyse().join()
                    val before = assertNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")

                    holder.setGoal(3300).join()

                    assertEquals(before, storedPreferences()?.plans?.get("$PLAN_FOLDER"))
                    assertTrue(upstream.writes().isEmpty())
                    assertTrue(
                        holder.state.value.error
                            .orEmpty()
                            .contains("earlier plan-details change"),
                    )
                    holderScope.cancel()
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun browserGoalEditJournalsBeforeSavingLocalIntent() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val accepting = browserAcceptService(calendar, journal)
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val session =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            accepting,
                            threshold,
                            details,
                            recovery = NoSuggestionsRecovery,
                        ) { "Read failed" }
                    val holderScope = CoroutineScope(scope.coroutineContext + Job())
                    val holder =
                        SuggestionsHolder(
                            session,
                            holderScope,
                            BrowserAcceptPolicy,
                            com.runningcoach.ui.ContractHistoryGate(partialHistory = true),
                        )
                    holder.analyse().join()
                    val original = assertNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")

                    holder.setGoal(3300).join()

                    assertEquals(
                        3300,
                        storedPreferences()?.plans?.get("$PLAN_FOLDER")?.goalTimeSec,
                        "${holder.state.value}; ${storedPreferences()?.plans?.get("$PLAN_FOLDER")}",
                    )
                    assertTrue(original.goalTimeSec != 3300, "${original.goalTimeSec}")
                    assertTrue(journal.pending().isEmpty(), "${journal.pending()}")
                    assertTrue(
                        upstream.writes().any { it.method == "PUT" && it.path.endsWith("/athlete/$COACH/folders/$PLAN_FOLDER") },
                        "${upstream.writes()}",
                    )
                    holderScope.cancel()
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun summaryAnalysisKeepsAConflictingSharedEditVisibleWithoutWritingPreferences() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness(acceptUpstream()) {
                val preferences = acceptPreferences()
                val stored = preferences.plans.getValue("$PLAN_FOLDER")
                val previous = stored.copy(goalTimeSec = 3600)
                val local =
                    stored.copy(
                        goalTimeSec = 3300,
                        sharedDetailsBaseline = SharedPlanDetailsBaseline.from(previous),
                        sharedDetailsPending = setOf(PlanDetailsBlock.GOAL),
                    )
                seedPreferences(preferences.copy(plans = preferences.plans + ("$PLAN_FOLDER" to local)))
                val remote = previous.copy(goalTimeSec = 3500)
                upstream.edit { state ->
                    val folder =
                        state.folders.getValue(COACH).getValue(PLAN_FOLDER).copy(
                            description = PlanDetailsBlock.descriptionFor(remote, null),
                        )
                    state.withFolder(COACH, folder)
                }
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val analysis = AnalysisService(BrowserSummaryAnalysis(calendar, BrowserRecordPresence(databaseName, COACH)))

                    val context = analysis.analyse(null, null)

                    assertEquals(3300, context.record?.goalTimeSec)
                    assertEquals(setOf(PlanDetailsBlock.GOAL), context.record?.sharedDetailsPending)
                    assertEquals(SharedPlanDetailsBaseline.from(previous), context.record?.sharedDetailsBaseline)
                    assertTrue(context.record?.sharedDetailsNotice == true)
                    assertEquals(local, storedPreferences()?.plans?.get("$PLAN_FOLDER"))
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun freshBrowserChecksPlanDetailsWithoutAnError() =
        runHarnessTest {
            withWriteHarness {
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val recovery = BrowserDetailsRecovery(writer) { RUNNER }
                    recovery.refresh()
                    assertEquals(PendingWritesState(), recovery.state.value)
                    assertNull(storedPreferences())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun uncertainGoalEditRemainsVisibleUntilExplicitRelease() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val recovery = BrowserDetailsRecovery(writer) { RUNNER }
                    upstream.script(ANY_WRITE, behavior = Faults.landThenDisconnect())
                    assertIs<PlanDetailsWriteResult.Uncertain>(
                        writer.editGoal(preferences.plans.getValue("$PLAN_FOLDER"), 3300, null),
                    )
                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    recovery.check(pending)
                    assertTrue(
                        recovery.state.value.message!!
                            .contains("could still arrive"),
                    )
                    assertTrue(writer.pending().isNotEmpty())
                    recovery.release(pending)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertTrue(writer.pending().isEmpty())
                    assertTrue(
                        recovery.state.value.message!!
                            .contains("could still arrive"),
                    )
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun reviewedWorkoutUsesTheJournaledBrowserService() =
        runHarnessTest {
            initializeTimeZones()
            val scope = this
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(client, COACH, listOf(COACH, RUNNER), { Instant.parse("2026-12-07T18:00:00Z") }, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(calendar, journal)
                    val recovery = BrowserAcceptRecoveryController(COACH, store, service)
                    val record = BrowserRecordPresence(databaseName, COACH)
                    val threshold = BrowserThreshold(calendar, { reads.athleteIds }, { reads.selectedAthleteId.value }, journal, record)
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val real =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            service,
                            threshold,
                            details,
                            recovery = NoSuggestionsRecovery,
                        ) {
                            "Read failed"
                        }
                    val review = acceptReview(calendar)
                    val session =
                        object : SuggestionsSession by real {
                            override suspend fun analyse(
                                folderId: Long?,
                                method: MethodId?,
                            ) = real.analyse(folderId, method).copy(suggestions = listOf(review.suggestion))
                        }
                    val holderScope = CoroutineScope(scope.coroutineContext + Job())
                    val holder =
                        SuggestionsHolder(
                            session,
                            holderScope,
                            BrowserAcceptPolicy,
                            com.runningcoach.ui.ContractHistoryGate(partialHistory = true),
                        )
                    holder.analyse().join()
                    assertIs<com.runningcoach.app.AnalysisContext>(holder.state.value.context, holder.state.value.error)
                    assertIs<com.runningcoach.app.AcceptContext>(
                        holder.state.value.context
                            ?.accept,
                    )
                    assertTrue(upstream.writes().isEmpty())
                    holder.accept(review.suggestion)
                    val state = withTimeout(10_000) { holder.state.first { !it.writing && (it.result != null || it.error != null) } }
                    assertIs<AcceptResult.Success>(state.result)
                    assertTrue(journal.pending().isEmpty())
                    assertTrue(upstream.writes().isNotEmpty())
                    holderScope.cancel()
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun staleSuggestionsSelectionIsRefusedBeforeRevisionWrites() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val reads =
                        AthleteReads(
                            client,
                            COACH,
                            listOf(COACH, RUNNER),
                            { Instant.parse("2026-12-07T18:00:00Z") },
                            { TimeZone.UTC },
                        )
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserSession(client, reads, store, now = { Instant.parse("2026-12-07T18:00:00Z") })
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val service = browserAcceptService(calendar, journal)
                    val threshold =
                        BrowserThreshold(
                            calendar,
                            { reads.athleteIds },
                            { reads.selectedAthleteId.value },
                            journal,
                            BrowserRecordPresence(databaseName, COACH),
                        )
                    val details = PlanDetailsWriter(calendar, BrowserPlanDetailsRecovery(journal))
                    val writing = browserPlanWriting(calendar, databaseName)
                    val real =
                        BrowserSuggestionsSession(
                            calendar,
                            AnalysisService(calendar),
                            service,
                            threshold,
                            details,
                            writing.revisions,
                            recovery = NoSuggestionsRecovery,
                        ) { "Read failed" }
                    val review = acceptReview(calendar)
                    val epoch = real.selectionEpoch
                    reads.select(COACH)
                    reads.select(RUNNER)

                    assertFailsWith<IllegalArgumentException> {
                        real.reviseAway(review.suggestion, review.ctx, RUNNER, epoch, ReplaceToken(PLAN_FOLDER, emptyList()))
                    }
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }
}

private object RefusingPlanDetailsRecovery : PlanDetailsRecovery {
    override suspend fun pending(): List<PendingPlanDetails> = emptyList()

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
    ): PendingPlanDetails? = null

    override suspend fun markSending(pending: PendingPlanDetails): PendingPlanDetails = error("No pending entry")

    override suspend fun finish(pending: PendingPlanDetails): Boolean = true

    override suspend fun <T> withPending(
        pending: PendingPlanDetails,
        block: suspend () -> T,
    ): T = block()
}
