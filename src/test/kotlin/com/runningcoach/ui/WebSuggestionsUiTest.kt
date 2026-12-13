package com.runningcoach.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSelectionChange
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.REMOVED_WORKOUT
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SecretStore
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WebSuggestionsUiTest {
    private fun ComposeUiTest.shown(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** Opens every collapsed row to its card, as Review does. */
    private fun ComposeUiTest.openRows() {
        while (shown("Review")) {
            onAllNodesWithText("Review")[0].performScrollTo().performClick()
            waitForIdle()
        }
    }

    @TempDir
    lateinit var dir: Path

    @Test
    fun aPartialHistoryGateRefreshesBeforeAnalysisRegardlessOfAcceptPolicy() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession().also { it.methodKnown = false }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val gate = ComposeFakeHistoryGate(partialHistory = true, readyInitially = false)
            val customPolicy = object : AcceptPolicy by DesktopAcceptPolicy {}
            val holder = SuggestionsHolder(session, scope, customPolicy, gate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            gate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                        )
                    }
                }
                waitForIdle()
                assertEquals(0, session.analyses)
                assertEquals(1, gate.refreshCalls)

                session.select("other")
                waitUntil(timeoutMillis = 5_000) { holder.state.value.athleteId == "other" }
                waitUntil(timeoutMillis = 5_000) { gate.refreshCalls == 2 }
                assertEquals(0, session.analyses)

                gate.setReady("other")
                waitUntil(timeoutMillis = 5_000) { session.analyses == 1 }
                waitForIdle()
                assertEquals(2, gate.refreshCalls)
                assertFalse(shown(methodQuestion(null)))

                onNodeWithText("Analyse again").performClick()
                waitUntil(timeoutMillis = 5_000) { gate.refreshCalls == 3 && session.analyses == 2 }
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun readOnlyShellFollowsItsSuggestionsAndRefreshesAfterAcceptRecovery() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val graph = SessionGraph(fixture.session, WriteRecoveries())
            val suggestionSession = MutableInjuryAnalysisSession()
            val context =
                AnalysisContext(
                    emptyList(),
                    1,
                    true,
                    emptyList(),
                    null,
                    false,
                    null,
                    today = LocalDate(2026, 12, 8),
                )
            suggestionSession.contextOverride = context
            val suggestions =
                SuggestionsHolder(
                    suggestionSession,
                    scope,
                    BrowserAcceptPolicy,
                    AlwaysReadyPlanHistoryGate,
                )
            val gate = ShellFakePlanHistoryGate()
            val pending =
                object : WebAcceptRecovery {
                    private val mutable =
                        MutableStateFlow(
                            WebAcceptRecoveryState(
                                pending = listOf(PendingWebAccept("write-1", "runner", "Easy run")),
                            ),
                        )
                    override val state = mutable
                    var confirmed = 0

                    override suspend fun refresh() = Unit

                    override suspend fun confirmChecked(id: String) {
                        assertEquals("write-1", id)
                        confirmed++
                        mutable.value = mutable.value.copy(pending = emptyList())
                    }
                }
            val summary =
                SuggestionsSummary(
                    scope,
                    { error("The shell should follow page analysis, not load another one") },
                    { it.message.orEmpty() },
                )
            val signInPlatform =
                object : ConnectPlatform<com.runningcoach.app.AthleteSession> {
                    override val secretStore: SecretStore = InMemorySecretStore()
                    override val ioDispatcher = Dispatchers.Unconfined
                    override val logger: (String) -> Unit = {}

                    override fun clientFor(
                        key: String,
                        oauth: Boolean,
                    ): IntervalsClient = fixture.session.client

                    override fun openSession(
                        client: IntervalsClient,
                        ownerId: String,
                        athleteIds: List<String>,
                        athleteName: (String) -> String,
                    ) = fixture.session

                    override suspend fun loadAccount() = AppPreferences()

                    override suspend fun updateAccount(transform: (AppPreferences) -> AppPreferences) = transform(AppPreferences())
                }
            val signIn = SignInHolder(signInPlatform, scope, "", { error("OAuth is not used in this test") })
            val display =
                DisplayHolder(
                    object : DisplayStore {
                        override val place = "test"

                        override fun load() = SavedDisplay()

                        override suspend fun save(
                            units: Units?,
                            theme: ThemeMode,
                            formDisplay: FormDisplay,
                        ) = Unit
                    },
                    scope,
                )
            val calendarRecovery =
                object : CalendarRecovery {
                    override val state = MutableStateFlow(CalendarRecoveryState())

                    override suspend fun refresh() = Unit

                    override suspend fun confirmChecked(edit: CalendarPendingEdit) = Unit
                }
            val actions =
                object : WebCalendarActions {
                    override val state = MutableStateFlow(CalendarState())
                    override val editStatus = MutableStateFlow(WebCalendarEditStatus())
                    override val changes = MutableStateFlow(0)

                    override fun openMovePicker() = Unit

                    override fun chooseMoveDate(date: LocalDate): Job? = null

                    override fun cancelMove() = Unit

                    override fun setDeviationAccepted(accepted: Boolean) = Unit

                    override fun setDeviationReason(reason: String) = Unit

                    override fun saveMove(): Job? = null

                    override fun openDeleteCheck(): Job? = null

                    override fun cancelDelete() = Unit

                    override fun confirmDelete(): Job? = null

                    override fun retryDelete(workoutId: Long): Job? = null

                    override fun checkDeletes(): Job? = null

                    override fun openLoosePicker() = Unit

                    override fun chooseLooseDate(date: LocalDate): Job? = null

                    override fun openLooseDelete(): Job? = null

                    override fun cancelLoose() = Unit

                    override fun saveLoose(): Job? = null

                    override fun select(
                        entry: DayEntry?,
                        calendar: CalendarState,
                    ) = Unit

                    override fun calendarLoaded(calendar: CalendarState) = Unit

                    override fun startHistory(): Job? = null

                    override fun chooseMethod(method: MethodId) = Unit

                    override fun draggable(
                        entry: DayEntry,
                        calendar: CalendarState,
                    ) = false

                    override fun drop(
                        entry: DayEntry,
                        date: LocalDate?,
                        calendar: CalendarState,
                    ) = Unit
                }
            val spanRecovery = ShellPendingWrites()
            val timeOff =
                WebTimeOff(
                    fixture.holder,
                    CalendarSpans(DesktopTimeOffSession(fixture.session), scope) {},
                    spanRecovery,
                    ShellWebThreshold(),
                )
            val generator =
                SharedGeneratorHolder(
                    AppGeneratorSession(fixture.session, { it.message.orEmpty() }, {}),
                    graph.planWriter,
                    scope,
                    Dispatchers.Default,
                    planDetailsWriter = graph.planDetails,
                )
            val detailsRecovery = ShellPendingWrites()
            val realign = RealignHolder(fixture.session, graph.analysis, graph.revisions, scope, Dispatchers.Default)
            val dashboard =
                DashboardHolder(
                    fixture.session,
                    scope,
                    { _, _ -> null },
                    kotlinx.coroutines.flow.emptyFlow(),
                    { it.message.orEmpty() },
                    {},
                )
            val athletes =
                AthleteSummaries(
                    scope,
                    { fixture.session.athleteIds },
                    fixture.session.athletes,
                    summary.pendingWritable,
                    { null },
                    {},
                )
            try {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        ReadOnlyShell(
                            fixture.session,
                            { _, _ -> null },
                            scope,
                            signIn,
                            display,
                            PlatformChrome("key help", "connecting", "browser", "remove"),
                            calendarRecovery,
                            actions,
                            NoPlanRecovery,
                            generator,
                            gate,
                            timeOff,
                            pending,
                            suggestions,
                            NoSuggestionsRecovery,
                            detailsRecovery,
                            realign,
                            AppTab.SUGGESTIONS,
                            {},
                            summary,
                            athletes,
                            dashboard,
                            AppEvents(),
                            LockState(emptyList()),
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { suggestionSession.analyses == 1 }
                waitUntil(timeoutMillis = 5_000) { summary.state.value.suggestions.context == context }
                val refreshesBeforeCheck = gate.refreshes

                onNodeWithText("I've checked intervals.icu — release").performClick()

                waitUntil(timeoutMillis = 5_000) {
                    pending.confirmed == 1 && gate.refreshes > refreshesBeforeCheck && suggestionSession.analyses == 2
                }
                assertEquals(context, summary.state.value.suggestions.context)
            } finally {
                scope.cancel()
                fixture.session.close()
                suggestionSession.client.close()
            }
        }

    @Test
    fun browserDoesNotAnalyzeUntilRecoverySetupSucceedsAndCanRetry() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val recovery =
                object : SuggestionsRecovery {
                    private val mutableBusy = MutableStateFlow(false)
                    override val busy = mutableBusy
                    var refreshes = 0

                    override suspend fun refresh() {
                        mutableBusy.value = true
                        try {
                            refreshes++
                            if (refreshes == 1) error("unavailable")
                        } finally {
                            mutableBusy.value = false
                        }
                    }
                }
            val holder = SuggestionsHolder(session, scope, BrowserAcceptPolicy, AlwaysReadyPlanHistoryGate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            recovery,
                            LockState(listOf(LockSource(recovery.busy, { it }))),
                            scope = compositionScope,
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { shown("Could not check unfinished writes. Try Refresh.") }
                assertEquals(0, session.analyses)

                onNodeWithText("Analyse again").performClick()

                waitUntil(timeoutMillis = 5_000) { session.analyses == 1 && holder.state.value.context != null }
                assertEquals(2, recovery.refreshes)
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun suggestionsCardsStayVisibleWhileRecoveryRefreshHoldsTheWriteLock() =
        runComposeUiTest {
            val today = LocalDate(2026, 12, 7)
            val card =
                Suggestion(
                    ruleId = "review",
                    reason = "Keep this workout",
                    citation = "Source",
                    targetWorkoutId = 1,
                    targetDate = today,
                    groupId = null,
                    writable = true,
                    before = WorkoutSnapshot("Run", null, "Before"),
                    after = WorkoutSnapshot("Run", null, "After"),
                    currentValue = null,
                    proposedValue = null,
                    fingerprint = "review",
                    action = SuggestionAction.WorkoutEdit,
                )
            val accept = AcceptContext(1, DanielsMethod(), null, 1, 0, today, emptyList())
            val session =
                MutableInjuryAnalysisSession().also {
                    it.contextOverride =
                        AnalysisContext(emptyList(), 1, true, listOf(card), accept, true, null, today = today)
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val recoveryBusy = MutableStateFlow(false)
            val recovery =
                object : SuggestionsRecovery {
                    override val busy = recoveryBusy

                    override suspend fun refresh() = Unit
                }
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, AlwaysReadyPlanHistoryGate)
            try {
                holder.analyse().join()
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            recovery,
                            LockState(listOf(LockSource(recovery.busy, { it }))),
                            scope = compositionScope,
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { shown("Review") }

                recoveryBusy.value = true
                waitForIdle()

                assertTrue(shown("Review"))
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun openingDesktopSuggestionsDoesNotDuplicateItsFinishedAnalysis() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            try {
                holder.analyse().join()
                assertEquals(1, session.analyses)
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { shown("No suggestions") }
                assertEquals(1, session.analyses)
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun openingDesktopSuggestionsDoesNotDiscardAnInFlightAwayReread() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            val date = LocalDate(2026, 12, 8)
            val away =
                Suggestion(
                    "away",
                    "Away period",
                    "Source",
                    1,
                    date,
                    null,
                    true,
                    null,
                    null,
                    null,
                    null,
                    "away",
                    SuggestionAction.ReviseForAway(
                        com.runningcoach.domain.DateStretch(date, date),
                        emptyList(),
                        null,
                    ),
                )
            val accept = AcceptContext(1, DanielsMethod(), null, 1, 0, date, emptyList())
            session.contextOverride =
                AnalysisContext(
                    emptyList(),
                    1,
                    true,
                    listOf(away),
                    accept,
                    true,
                    null,
                    today = date,
                    appliedFolderId = 1,
                )
            session.replacement =
                CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 1, date), ReplaceToken(1, listOf(10L)))
            val changedRead =
                CreateResult.NeedsReplaceConfirmation(ReplaceInfo("Plan", 0, date), ReplaceToken(1, emptyList()))
            session.revisionResult = changedRead
            session.revisionGate = CompletableDeferred()
            session.revisionStarted = CompletableDeferred()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            try {
                holder.analyse().join()
                val applying = holder.accept(away)
                session.revisionStarted!!.await()
                val analysisCount = session.analyses

                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                        )
                    }
                }
                waitForIdle()
                session.revisionGate!!.complete(Unit)
                applying.join()
                waitUntil(timeoutMillis = 5_000) {
                    holder.state.value.replace
                        ?.changed == true
                }
                assertEquals(analysisCount, session.analyses)
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun switchingAthletesClosesTheOpenReportForm() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            timeOff = fixture.holder,
                            scope = compositionScope,
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { holder.state.value.context != null && !holder.state.value.loading }
                onNodeWithText(REPORT_INJURY).performClick()
                waitUntil(timeoutMillis = 5_000) { shown("Start date") }

                session.select("other")

                waitUntil(timeoutMillis = 5_000) { holder.state.value.athleteId == "other" && !holder.state.value.loading }
                assertFalse(shown("Start date"))
            } finally {
                scope.cancel()
                fixture.session.close()
                session.client.close()
            }
        }

    @Test
    fun lockedSuggestionActionsAreDisabled() =
        runComposeUiTest {
            val today = LocalDate(2026, 12, 7)
            val action = SuggestionAction.WriteThreshold(1, 400.0, AnchorCandidate(AnchorSource.MANUAL, today, 5000.0, 1200.0, null), null)
            val injury = InjuryReport(today, "sore calf", null)
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    androidx.compose.foundation.layout.Column {
                        ActiveInjuryNotice(injury, enabled = false) {}
                        SuggestionsReportAction(false, false, enabled = false) {}
                        ThresholdConfirm(PendingThreshold("runner", action), {}, {}, enabled = false)
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Mark resolved").assertIsNotEnabled()
            onNodeWithText("Change threshold").assertIsNotEnabled()
            val report = onAllNodesWithText(REPORT_INJURY).fetchSemanticsNodes()
            if (report.isEmpty()) {
                onNode(hasContentDescription(REPORT_INJURY)).assertIsNotEnabled()
            } else {
                onNodeWithText(REPORT_INJURY).assertIsNotEnabled()
            }
        }

    @Test
    fun `desktop Suggestions confirms same-day unmarked injury removal`() = confirmUnmarkedInjuryRemoval(web = false)

    @Test
    fun `web Suggestions confirms same-day unmarked injury removal`() = confirmUnmarkedInjuryRemoval(web = true)

    @Test
    fun `desktop Suggestions does not show another span removal`() = otherRemovalIsNotShown(web = false)

    @Test
    fun `web Suggestions does not show another span removal`() = otherRemovalIsNotShown(web = true)

    @Test
    fun `failed injury removal leaves the confirmation open`() = confirmUnmarkedInjuryRemoval(web = true, failDelete = true)

    @Test
    fun `desktop closes and refreshes an injury already removed elsewhere`() =
        confirmUnmarkedInjuryRemoval(web = false, goneBeforeDelete = true)

    @Test
    fun `web closes and refreshes an injury already removed elsewhere`() = confirmUnmarkedInjuryRemoval(web = true, goneBeforeDelete = true)

    @Test
    fun `desktop shows an unconfirmed injury removal notice`() = confirmUnmarkedInjuryRemoval(web = false, unconfirmed = true)

    @Test
    fun `web shows an unconfirmed injury removal notice`() = confirmUnmarkedInjuryRemoval(web = true, unconfirmed = true)

    private fun confirmUnmarkedInjuryRemoval(
        web: Boolean,
        failDelete: Boolean = false,
        goneBeforeDelete: Boolean = false,
        unconfirmed: Boolean = false,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = FakeIntervalsServer()
        val present = AtomicBoolean(true)
        val failReadBack = AtomicBoolean(false)
        val event =
            """{"id":11,"category":"INJURED","start_date_local":"2026-12-08T00:00:00","end_date_local":"2026-12-09T00:00:00","name":"Injured","training_availability":"UNAVAILABLE"}"""
        server.on(HttpMethod.Get, "/athlete/runner/events") {
            if (failReadBack.get()) respondJson("{}", HttpStatusCode.BadRequest) else respondJson(if (present.get()) "[$event]" else "[]")
        }
        server.on(HttpMethod.Delete, "/athlete/runner/events/11") {
            if (failDelete) {
                respondJson("{}", HttpStatusCode.BadRequest)
            } else {
                present.set(false)
                failReadBack.set(unconfirmed)
                respondJson("{}")
            }
        }
        var active by mutableStateOf<InjuryReport?>(
            InjuryReport(LocalDate(2026, 12, 8), "Injured", null, fromCalendar = true, calendarEventId = 11),
        )
        var reporting by mutableStateOf(true)
        val changes = AtomicInteger()
        val fixture = timeOffFixture(dir, scope, server) { changes.incrementAndGet() }
        val graph = SessionGraph(fixture.session, WriteRecoveries())
        val suggestions =
            SuggestionsHolder(
                DesktopSuggestionsSession(
                    fixture.session,
                    graph.analysis,
                    graph.accept,
                    graph.threshold,
                    graph.planDetails,
                    graph.revisions,
                ),
                scope,
                DesktopAcceptPolicy,
                com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
            )
        try {
            runComposeUiTest {
                setContent {
                    RunningCoachTheme(ThemeMode.DARK) {
                        if (reporting) {
                            InjuryReportForm(fixture.holder, LocalDate(2026, 12, 8), active, false, { true }) { reporting = false }
                        }
                    }
                }
                onNodeWithText("Choose a date").performTextInput("2026-12-08")
                onNodeWithText("Resolve").performClick()
                waitUntil(timeoutMillis = 5_000) { fixture.holder.spans.state.value.removal != null }
                onNodeWithText("Delete").assertExists()
                assertTrue(server.writes().isEmpty())
                if (goneBeforeDelete) present.set(false)
                onNodeWithText("Delete").performClick()
                if (goneBeforeDelete) {
                    waitUntil(timeoutMillis = 5_000) { !reporting && changes.get() == 1 }
                    assertTrue(server.writes().isEmpty())
                    onNodeWithText("Choose a date").assertDoesNotExist()
                } else if (failDelete) {
                    waitUntil(timeoutMillis = 5_000) {
                        fixture.holder.spans.state.value.removal
                            ?.error != null
                    }
                    onNodeWithText("Delete").assertExists()
                    assertTrue(reporting)
                } else if (unconfirmed) {
                    waitUntil(timeoutMillis = 5_000) { fixture.holder.state.value.notice != null }
                    onNodeWithText(AvailabilityService.NOT_CHECKED, substring = true).assertExists()
                    onNodeWithText("Resolve").assertExists()
                    assertTrue(reporting)
                } else {
                    waitUntil(timeoutMillis = 5_000) { !reporting }
                    assertEquals("/athlete/runner/events/11", server.writes().single().path)
                    runOnIdle { active = null }
                    onNodeWithText("Choose a date").assertDoesNotExist()
                    onNodeWithText("Report").assertDoesNotExist()
                }
            }
        } finally {
            scope.cancel()
            fixture.session.close()
        }
    }

    private fun otherRemovalIsNotShown(web: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = FakeIntervalsServer()
        val fixture = timeOffFixture(dir, scope, server) {}
        val today = LocalDate(2026, 12, 8)
        val active = InjuryReport(today, "Injured", null, fromCalendar = true, calendarEventId = 11)
        val holiday = CalendarSpan(22, SpanKind.HOLIDAY, today, today, "Holiday", null)
        fixture.holder.spans.openRemoval(holiday)
        val graph = SessionGraph(fixture.session, WriteRecoveries())
        val suggestions =
            SuggestionsHolder(
                DesktopSuggestionsSession(
                    fixture.session,
                    graph.analysis,
                    graph.accept,
                    graph.threshold,
                    graph.planDetails,
                    graph.revisions,
                ),
                scope,
                DesktopAcceptPolicy,
                com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
            )
        try {
            runComposeUiTest {
                setContent {
                    var reporting by remember { mutableStateOf(false) }
                    RunningCoachTheme(ThemeMode.DARK) {
                        if (reporting) {
                            InjuryReportForm(fixture.holder, today, active, false, { true }) { reporting = false }
                        } else {
                            ActiveInjuryNotice(active) { reporting = true }
                        }
                    }
                }
                onNodeWithText("Mark resolved").performClick()
                onNodeWithText("Delete").assertDoesNotExist()
                onNodeWithText("Choose a date").performTextInput("2026-12-08")
                onNodeWithText("Resolve").performClick()
                waitUntil(timeoutMillis = 5_000) { fixture.holder.state.value.error != null }
                onNodeWithText("Close the open time-off editor before resolving an injury.").assertExists()
                onNodeWithText("Delete").assertDoesNotExist()
                assertEquals(
                    22L,
                    fixture.holder.spans.state.value.removal
                        ?.span
                        ?.eventId,
                )
                assertTrue(server.writes().isEmpty())
            }
        } finally {
            scope.cancel()
            fixture.session.close()
        }
    }

    @Test
    fun `Suggestions injury action opens the report form and submits the entered date and note`() =
        runComposeUiTest {
            val today = LocalDate(2026, 12, 8)
            var submitted: Triple<LocalDate, String, SpanKind>? = null
            var submittedAvailability: Availability? = null
            var closed = false
            setContent {
                var reporting by remember { mutableStateOf(false) }
                RunningCoachTheme(ThemeMode.DARK) {
                    SuggestionsReportAction(false, reporting) { reporting = true }
                    if (reporting) {
                        ReportForm(
                            today,
                            null,
                            null,
                            false,
                            { true },
                            { date, note, kind, availability ->
                                submitted = Triple(date, note, kind)
                                submittedAvailability = availability
                                true
                            },
                            {
                                closed = true
                                reporting = false
                            },
                        )
                    }
                }
            }
            onNodeWithText(REPORT_INJURY).performClick()
            onNodeWithText("Start date").assertExists()
            onNodeWithText("Choose a date").performTextInput("2026-12-06")
            onNodeWithText("For example: sore left calf").performTextInput("sore calf")
            onNodeWithText("Report").performClick()
            waitUntil(timeoutMillis = 5_000) { submitted != null && closed }
            assertEquals(Triple(today.minusDays(2), "sore calf", SpanKind.INJURED), submitted)
            assertEquals(Availability.NORMAL, submittedAvailability)
            assertTrue(closed)
        }

    @Test
    fun `reporting an injury through Suggestions reanalyses through the time-off change flow`() =
        runComposeUiTest {
            // As the browser wires them: the time-off holder tells the session's events, and the shell's listener reads
            // the page again.
            val events = AppEvents()
            var changes = 0
            events.subscribe { if (it == AppEvent.TimeOffChanged) changes++ }
            val session = MutableInjuryAnalysisSession()
            // The holder is built before the composition, on a scope the test drives, so its opening analysis lands.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            lateinit var fixture: TimeOffFixture
            lateinit var suggestions: SuggestionsHolder
            try {
                // The time-off fixture's own server saves the injury as a calendar event; the event listener is this test's
                // server, which answers the save and then reports the change, as the browser's wiring does.
                val server = FakeIntervalsServer()
                val event =
                    """{"id":11,"category":"INJURED","start_date_local":"2026-12-06T00:00:00","end_date_local":"2026-12-09T00:00:00","name":"Injured","training_availability":"NORMAL","description":"sore calf","external_id":"runningcoach:injury:v1:active:11"}"""
                server.onJson(HttpMethod.Get, "/athlete/runner/training-plan", body = """{"timezone":"UTC"}""")
                val saved = AtomicBoolean(false)
                server.on(HttpMethod.Get, "/athlete/runner/events") { respondJson(if (saved.get()) "[$event]" else "[]") }
                server.on(HttpMethod.Post, "/athlete/runner/events") { request ->
                    val body = request.bodyText()
                    saved.set(true)
                    respondJson(body.replaceFirst("{", """{"id":11,"""))
                }
                fixture = timeOffFixture(dir, scope, server) { events.emit(AppEvent.TimeOffChanged) }
                suggestions = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    var refresh by remember { mutableIntStateOf(0) }
                    DisposableEffect(events) {
                        val stop =
                            events.subscribe {
                                refresh++
                                if (it == AppEvent.TimeOffChanged) suggestions.markStale()
                            }
                        onDispose { stop() }
                    }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder = suggestions,
                            realign =
                                RealignHolder(
                                    fixture.session,
                                    SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                    SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                    compositionScope,
                                    kotlinx.coroutines.Dispatchers.Default,
                                ),
                            gate = AlwaysReadyPlanHistoryGate,
                            recovery = NoSuggestionsRecovery,
                            lock = LockState(emptyList()),
                            scope = compositionScope,
                            timeOff = fixture.holder,
                        )
                    }
                }

                waitUntil(timeoutMillis = 5_000) { session.analyses == 1 && suggestions.state.value.context != null }
                // As on both platforms before the unification: the header's Report opens the form.
                onNodeWithText("Start date").assertDoesNotExist()
                onNode(hasContentDescription(REPORT_INJURY) or hasText(REPORT_INJURY)).performClick()
                onNodeWithText("Start date").assertExists()
                onNodeWithText("Choose a date").performTextInput("2026-12-06")
                onNodeWithText("For example: sore left calf").performTextInput("sore calf")
                onNodeWithText("Report").performClick()
                waitUntil(timeoutMillis = 5_000) { changes == 1 }
                waitUntil(timeoutMillis = 5_000) { session.analyses == 2 }

                assertEquals(1, changes)
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `a Realign change while the page is shown analyses once, through the page's own reload`() =
        runComposeUiTest {
            val events = AppEvents()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) { events.emit(AppEvent.TimeOffChanged) }
            val session = MutableInjuryAnalysisSession()
            lateinit var suggestions: SuggestionsHolder
            val graph = SessionGraph(fixture.session, WriteRecoveries())
            setContent {
                suggestions =
                    remember { SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate) }
                var refresh by remember { mutableIntStateOf(0) }
                // As the browser's shell follows the session's changes, with the Suggestions page shown.
                DisposableEffect(events) {
                    val stop =
                        events.followOnWeb(
                            { _, _ -> },
                            { suggestions.markStale() },
                            {},
                        ) { refresh++ }
                    onDispose { stop() }
                }
                // The page's own listener marks the analysis out of date, as the shell's does.
                DisposableEffect(events) {
                    val stop = events.subscribe { if (it == AppEvent.RealignChanged) suggestions.markStale() }
                    onDispose { stop() }
                }
                RunningCoachTheme(ThemeMode.DARK) {
                    SuggestionsScreen(
                        holder = suggestions,
                        realign = RealignHolder(fixture.session, graph.analysis, graph.revisions, scope, Dispatchers.Default),
                        gate = AlwaysReadyPlanHistoryGate,
                        recovery = NoSuggestionsRecovery,
                        lock = LockState(emptyList()),
                        scope = scope,
                    )
                }
            }
            waitUntil(timeoutMillis = 5_000) { session.analyses == 1 && suggestions.state.value.context != null }

            runOnIdle { events.emit(AppEvent.RealignChanged) }
            waitUntil(timeoutMillis = 5_000) { session.analyses >= 2 }
            // Long enough, in the clock and in real time, for any second analysis to have started.
            mainClock.advanceTimeBy(SETTLE_MS)
            Thread.sleep(SETTLE_MS)
            waitForIdle()

            assertEquals(2, session.analyses)
            scope.cancel()
            fixture.session.close()
        }

    @Test
    fun `the page header offers Report injury, as on the desktop, and it opens the report form`() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            // The holder is built before the composition, on a scope the test drives, so its opening analysis lands.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            lateinit var fixture: TimeOffFixture
            lateinit var suggestions: SuggestionsHolder
            try {
                fixture = timeOffFixture(dir, scope) {}
                suggestions = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    var reporting by remember { mutableStateOf(false) }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder = suggestions,
                            realign =
                                RealignHolder(
                                    fixture.session,
                                    SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                    SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                    compositionScope,
                                    kotlinx.coroutines.Dispatchers.Default,
                                ),
                            gate = AlwaysReadyPlanHistoryGate,
                            recovery = NoSuggestionsRecovery,
                            lock = LockState(emptyList()),
                            scope = compositionScope,
                            timeOff = fixture.holder,
                        )
                    }
                }

                waitUntil(timeoutMillis = 5_000) { suggestions.state.value.context != null }
                waitForIdle()
                onNodeWithText("Start date").assertDoesNotExist()
                onNode(hasContentDescription(REPORT_INJURY) or hasText(REPORT_INJURY)).performClick()
                onNodeWithText("Start date").assertExists()
                // While the form is open the header has no Report action, so only the form's title names it.
                assertEquals(1, onAllNodesWithText(REPORT_INJURY).fetchSemanticsNodes().size)
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `Suggestions closes its open injury report when new analysis publishes an active injury`() =
        runComposeUiTest {
            val session = MutableInjuryAnalysisSession()
            // The holder is built before the composition, on a scope the test drives, so its opening analysis lands.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            lateinit var fixture: TimeOffFixture
            lateinit var suggestions: SuggestionsHolder
            try {
                fixture = timeOffFixture(dir, scope) {}
                suggestions = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    var reporting by remember { mutableStateOf(true) }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder = suggestions,
                            realign =
                                RealignHolder(
                                    fixture.session,
                                    SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                    SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                    compositionScope,
                                    kotlinx.coroutines.Dispatchers.Default,
                                ),
                            gate = AlwaysReadyPlanHistoryGate,
                            recovery = NoSuggestionsRecovery,
                            lock = LockState(emptyList()),
                            scope = compositionScope,
                            timeOff = fixture.holder,
                        )
                    }
                }

                waitUntil(timeoutMillis = 5_000) { session.analyses == 1 && suggestions.state.value.context != null }
                // The form is open before the first analysis; the header's Report opens it when no injury is active.
                onNodeWithText("Start date").assertDoesNotExist()
                onNode(hasContentDescription(REPORT_INJURY) or hasText(REPORT_INJURY)).performClick()
                onNodeWithText("Start date").assertExists()
                session.activeInjury = InjuryReport(LocalDate(2026, 12, 7), "sore calf", null)
                suggestions.analyse()
                waitUntil(timeoutMillis = 5_000) {
                    suggestions.state.value.context
                        ?.activeInjury != null
                }
                waitForIdle()

                onNodeWithText("Injury or illness since Mon 7 Dec 2026: sore calf").assertExists()
                onNodeWithText("Start date").assertDoesNotExist()
                onNodeWithText("Resolved on").assertDoesNotExist()
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `active injury row opens its bounded resolution form and closes after success`() =
        runComposeUiTest {
            val today = LocalDate(2026, 12, 8)
            val start = today.minusDays(1)
            val active = InjuryReport(start, "sore calf", null)
            var opened by mutableStateOf(false)
            var resolved: LocalDate? = null
            var closed by mutableStateOf(false)
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    ActiveInjuryNotice(active) { opened = true }
                    if (opened) {
                        ResolveForm(
                            active,
                            today,
                            null,
                            null,
                            false,
                            { true },
                            {
                                resolved = it
                                true
                            },
                            { closed = true },
                        )
                    }
                }
            }

            onNodeWithText("Injury or illness since Mon 7 Dec 2026: sore calf").assertExists()
            onNodeWithText("Mark resolved").performClick()
            onNodeWithText("Resolved on").assertExists()
            onNodeWithText("Choose a date").performTextInput("2026-12-08")
            onNodeWithText("Resolve").performClick()
            waitUntil(timeoutMillis = 5_000) { resolved != null && closed }

            assertEquals(today, resolved)
            assertTrue(injuryDateSelectable(start, today, start))
            assertTrue(injuryDateSelectable(today, today, start))
            assertFalse(injuryDateSelectable(start.minusDays(1), today, start))
            assertFalse(injuryDateSelectable(today.plusDays(1), today, start))
        }

    @Test
    fun `Suggestions injury report is disabled when its athlete selection becomes stale`() =
        runComposeUiTest {
            val today = LocalDate(2026, 12, 8)
            var current by mutableStateOf(true)
            var submitted = false
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    ReportForm(
                        today,
                        null,
                        null,
                        false,
                        { current },
                        { _, _, _, _ ->
                            submitted = true
                            true
                        },
                        {},
                    )
                }
            }
            onNodeWithText("Choose a date").performTextInput("2026-12-06")
            current = false
            waitForIdle()
            onNodeWithText("Report").assertIsNotEnabled()
            assertTrue(!submitted)
        }

    @Test
    fun `unsupported and advisory cards explain their missing Accept action`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val unsupported =
                Suggestion("1", "Week", "Source", null, null, null, true, null, null, null, null, "week", SuggestionAction.TrimWeek)
                    .copy(planDiff = listOf(PlanDiffLine("Tuesday", "Easy 5 mi", "Easy 4 mi")))
            val away =
                unsupported.copy(
                    fingerprint = "away",
                    action = SuggestionAction.ReviseForAway(DateStretch(date, date), emptyList(), null),
                    planDiff = listOf(PlanDiffLine("Wednesday", "Tempo", null)),
                )
            val advisory =
                unsupported.copy(
                    fingerprint = "advisory",
                    writable = false,
                    advisoryReason = "This is an outside plan",
                    currentValue = "10",
                    proposedValue = "8",
                    action = null,
                    planDiff = emptyList(),
                )
            val session =
                object : SuggestionsSession {
                    override val selectedAthleteId = MutableStateFlow("runner")
                    override val writes = WriteCoordinator()
                    override val selectionEpoch = 0L
                    override val athleteIds = listOf("runner")
                    override val ownerId = "coach"
                    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())

                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ) = AnalysisContext(
                        emptyList(),
                        1,
                        true,
                        listOf(unsupported, away, advisory),
                        null,
                        false,
                        null,
                        today = date,
                        appliedFolderId = 1,
                    )

                    override suspend fun reject(
                        athleteId: String,
                        fingerprint: String,
                        selectionEpoch: Long,
                    ) = Unit

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun acceptCalendar(
                        suggestion: Suggestion,
                        check: CalendarCheck,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun threshold(
                        athleteId: String,
                        write: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun editGoal(
                        record: PlanRecord,
                        seconds: Int,
                        beforeLayoff: GoalBeforeLayoffRecord?,
                    ): PlanDetailsWriteResult = error("Unexpected write")

                    override suspend fun afterWrite() = Unit

                    override fun log(message: String) = Unit

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            // The holder and the page share the browser's policy, as on the web.
            val holder = SuggestionsHolder(session, scope, BrowserAcceptPolicy, AlwaysReadyPlanHistoryGate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                            athleteName = "runner",
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { shown("Review") }
                openRows()
                // The week card is accepted in the desktop app; the Away card applies its revision here.
                assertEquals(1, onAllNodesWithText(ACCEPT_ON_DESKTOP).fetchSemanticsNodes().size)
                assertTrue(shown("Apply"))
                assertTrue(listOf("Tuesday", "Easy 5 mi", "Easy 4 mi", "Wednesday", "Tempo", REMOVED_WORKOUT).all { shown(it) })
                // For information shows only the advisory cards, as on the desktop.
                onNodeWithText("Show").performScrollTo().performClick()
                openRows()
                onNodeWithText("Accept").assertDoesNotExist()
                assertTrue(shown(INFORMATION_EXTERNAL))
                assertTrue(shown("10 → 8"))
                onNodeWithText("Dismiss").assertExists()
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `pending setup still offers analysis retry`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val session =
                object : SuggestionsSession {
                    override val selectedAthleteId = MutableStateFlow("runner")
                    override val writes = WriteCoordinator()
                    override val selectionEpoch = 0L
                    override val athleteIds = listOf("runner")
                    override val ownerId = "coach"
                    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())

                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ) = AnalysisContext(emptyList(), null, true, emptyList(), null, true, null, today = date)

                    override suspend fun reject(
                        athleteId: String,
                        fingerprint: String,
                        selectionEpoch: Long,
                    ) = Unit

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun acceptCalendar(
                        suggestion: Suggestion,
                        check: CalendarCheck,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun threshold(
                        athleteId: String,
                        write: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun editGoal(
                        record: PlanRecord,
                        seconds: Int,
                        beforeLayoff: GoalBeforeLayoffRecord?,
                    ): PlanDetailsWriteResult = error("Unexpected write")

                    override suspend fun afterWrite() = Unit

                    override fun log(message: String) = Unit

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            // The holder is built before the composition, on a scope the test drives, so its opening analysis lands.
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                            athleteName = "runner",
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) { holder.state.value.context != null }
                waitForIdle()
                onNodeWithText("Analyse again").performClick()
                waitUntil(timeoutMillis = 5_000) { holder.state.value.analysedAt != null }
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `race goal is saved only after editing`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val record = PlanRecord(1, "coach", "runner", "DANIELS", goalTimeSec = 3000)
            var saved: Int? = null
            val session =
                object : SuggestionsSession {
                    override val selectedAthleteId = MutableStateFlow("runner")
                    override val writes = WriteCoordinator()
                    override val selectionEpoch = 0L
                    override val athleteIds = listOf("runner")
                    override val ownerId = "coach"
                    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())

                    override suspend fun reject(
                        athleteId: String,
                        fingerprint: String,
                        selectionEpoch: Long,
                    ) = Unit

                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ) = AnalysisContext(
                        emptyList(),
                        1,
                        true,
                        emptyList(),
                        null,
                        true,
                        null,
                        record = record,
                        today = date,
                        appliedFolderId = 1,
                    )

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected workout write")

                    override suspend fun acceptCalendar(
                        suggestion: Suggestion,
                        check: CalendarCheck,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun threshold(
                        athleteId: String,
                        write: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected threshold write")

                    override suspend fun editGoal(
                        record: PlanRecord,
                        seconds: Int,
                        beforeLayoff: GoalBeforeLayoffRecord?,
                    ): PlanDetailsWriteResult {
                        saved = seconds
                        return PlanDetailsWriteResult.Verified
                    }

                    override suspend fun afterWrite() = Unit

                    override fun log(message: String) = Unit

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            // The holder is built before the composition, on a scope the test drives, so its opening analysis lands.
            val holder = SuggestionsHolder(session, scope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            try {
                setContent {
                    val compositionScope = rememberCoroutineScope()
                    val realign =
                        remember {
                            RealignHolder(
                                fixture.session,
                                SessionGraph(fixture.session, WriteRecoveries()).analysis,
                                SessionGraph(fixture.session, WriteRecoveries()).revisions,
                                compositionScope,
                                Dispatchers.Default,
                            )
                        }
                    RunningCoachTheme(ThemeMode.DARK) {
                        SuggestionsScreen(
                            holder,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            LockState(emptyList()),
                            scope = compositionScope,
                            athleteName = "runner",
                        )
                    }
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(
                        androidx.compose.ui.test
                            .hasText("Edit goal"),
                    ).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Edit goal").performClick()
                onNodeWithText("50:00").performTextClearance()
                onNode(hasSetTextAction()).performTextInput("55:00")
                assertEquals(null, saved)
                onNodeWithText("Save").performClick()
                waitUntil(timeoutMillis = 5_000) { saved != null }
                assertEquals(3300, saved)
            } finally {
                scope.cancel()
                fixture.session.close()
            }
        }

    @Test
    fun `workout edit shows both versions before accepting`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val suggestion =
                Suggestion(
                    "1",
                    "Reduce volume",
                    "Source",
                    1,
                    date,
                    null,
                    true,
                    WorkoutSnapshot("Run", null, "Before workout"),
                    WorkoutSnapshot("Run", null, "After workout"),
                    null,
                    null,
                    "workout",
                    SuggestionAction.WorkoutEdit,
                )
            val context = AcceptContext(1, DanielsMethod(), null, 1, 0, date, emptyList())
            var writes = 0
            var analyses = 0
            val session =
                object : SuggestionsSession {
                    override val selectedAthleteId = MutableStateFlow("runner")
                    override val writes = WriteCoordinator()
                    override val selectionEpoch = 0L
                    override val athleteIds = listOf("runner")
                    override val ownerId = "coach"
                    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())

                    override suspend fun reject(
                        athleteId: String,
                        fingerprint: String,
                        selectionEpoch: Long,
                    ) = Unit

                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ): AnalysisContext {
                        analyses++
                        return AnalysisContext(
                            emptyList(),
                            1,
                            true,
                            listOf(suggestion),
                            context,
                            true,
                            null,
                            today = date,
                            appliedFolderId = 1,
                        )
                    }

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult {
                        writes++
                        return AcceptResult.Stale
                    }

                    override suspend fun acceptCalendar(
                        suggestion: Suggestion,
                        check: CalendarCheck,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun threshold(
                        athleteId: String,
                        write: SuggestionAction.WriteThreshold,
                    ): AcceptResult = error("Unexpected threshold write")

                    override suspend fun afterWrite() = Unit

                    override fun log(message: String) = Unit

                    override fun errorText(error: Exception) = error.message.orEmpty()

                    override suspend fun editGoal(
                        record: PlanRecord,
                        seconds: Int,
                        beforeLayoff: GoalBeforeLayoffRecord?,
                    ): PlanDetailsWriteResult = error("Unexpected goal write")
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            setContent {
                val compositionScope = rememberCoroutineScope()
                val holder =
                    remember {
                        SuggestionsHolder(
                            session,
                            compositionScope,
                            DesktopAcceptPolicy,
                            com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                        )
                    }
                val realign =
                    remember {
                        RealignHolder(
                            fixture.session,
                            SessionGraph(fixture.session, WriteRecoveries()).analysis,
                            SessionGraph(fixture.session, WriteRecoveries()).revisions,
                            compositionScope,
                            Dispatchers.Default,
                        )
                    }
                RunningCoachTheme(ThemeMode.DARK) {
                    SuggestionsScreen(
                        holder,
                        realign,
                        AlwaysReadyPlanHistoryGate,
                        NoSuggestionsRecovery,
                        LockState(emptyList()),
                        scope = compositionScope,
                        athleteName = "runner",
                    )
                }
            }
            waitUntil(timeoutMillis = 5_000) { shown("Review") }
            openRows()
            assertTrue(shown("Before workout"))
            assertTrue(shown("After workout"))
            assertEquals(0, writes)
            // Analyse again runs one analysis, as the page's own reload does on every platform.
            val before = analyses
            onNodeWithText("Analyse again").performClick()
            waitUntil(timeoutMillis = 5_000) { analyses > before }
            onNodeWithText("Accept").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { writes == 1 }
        }

    @Test
    fun `threshold is written only after confirmation`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 7)
            val action = SuggestionAction.WriteThreshold(1, 400.0, AnchorCandidate(AnchorSource.MANUAL, date, 5000.0, 1200.0, null), null)
            val suggestion =
                Suggestion("threshold", "Threshold recommendation", "Source", null, null, null, true, null, null, null, null, "t", action)
            var writes = 0
            val session =
                object : SuggestionsSession {
                    override val selectedAthleteId = MutableStateFlow("runner")
                    override val writes = WriteCoordinator()
                    override val selectionEpoch = 0L
                    override val athleteIds = listOf("runner")
                    override val ownerId = "coach"
                    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())

                    override suspend fun reject(
                        athleteId: String,
                        fingerprint: String,
                        selectionEpoch: Long,
                    ) = Unit

                    override suspend fun analyse(
                        folderId: Long?,
                        method: MethodId?,
                    ) = AnalysisContext(emptyList(), null, true, listOf(suggestion), null, true, null, today = date)

                    override suspend fun accept(
                        suggestion: Suggestion,
                        context: AcceptContext,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected workout write")

                    override suspend fun acceptCalendar(
                        suggestion: Suggestion,
                        check: CalendarCheck,
                        athleteId: String,
                        selectionEpoch: Long,
                    ): AcceptResult = error("Unexpected write")

                    override suspend fun threshold(
                        athleteId: String,
                        write: SuggestionAction.WriteThreshold,
                    ): AcceptResult {
                        writes++
                        return AcceptResult.Stale
                    }

                    override suspend fun editGoal(
                        record: PlanRecord,
                        seconds: Int,
                        beforeLayoff: GoalBeforeLayoffRecord?,
                    ): PlanDetailsWriteResult = error("Unexpected goal write")

                    override suspend fun afterWrite() = Unit

                    override fun log(message: String) = Unit

                    override fun errorText(error: Exception) = error.message.orEmpty()
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val fixture = timeOffFixture(dir, scope) {}
            setContent {
                val compositionScope = rememberCoroutineScope()
                val holder =
                    remember {
                        SuggestionsHolder(
                            session,
                            compositionScope,
                            DesktopAcceptPolicy,
                            com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                        )
                    }
                val realign =
                    remember {
                        RealignHolder(
                            fixture.session,
                            SessionGraph(fixture.session, WriteRecoveries()).analysis,
                            SessionGraph(fixture.session, WriteRecoveries()).revisions,
                            compositionScope,
                            Dispatchers.Default,
                        )
                    }
                RunningCoachTheme(ThemeMode.DARK) {
                    SuggestionsScreen(
                        holder,
                        realign,
                        AlwaysReadyPlanHistoryGate,
                        NoSuggestionsRecovery,
                        LockState(emptyList()),
                        scope = compositionScope,
                        athleteName = "runner",
                    )
                }
            }
            waitUntil(timeoutMillis = 5_000) { shown("Review") }
            openRows()
            onNodeWithText("Accept").performScrollTo().performClick()
            onNodeWithText("Change the Run threshold pace?").assertExists()
            assertEquals(0, writes)
            onNodeWithText("Change threshold").performClick()
            waitUntil(timeoutMillis = 5_000) { writes == 1 }
        }
}

private data class TimeOffFixture(
    val session: AthleteSession,
    val holder: TimeOffHolder,
)

private fun timeOffFixture(
    dir: Path,
    scope: CoroutineScope,
    customServer: FakeIntervalsServer? = null,
    onChanged: () -> Unit,
): TimeOffFixture {
    val server = customServer ?: FakeIntervalsServer()
    server.onJson(HttpMethod.Get, "/athlete/runner/training-plan", body = """{"timezone":"UTC"}""")
    if (customServer == null) server.onJson(HttpMethod.Get, "/athlete/runner/events", body = "[]")
    val preferences = PreferencesStore(dir.resolve("preferences.json")).also { it.save(AppPreferences()) }
    val clock = Clock.fixed(Instant.parse("2026-12-08T08:00:00Z"), ZoneOffset.UTC)
    val services = AppServices({ server.engine }, InMemorySecretStore(), preferences, clock, {}, {})
    val session = AthleteSession(testClient(server), "runner", listOf("runner"), services)
    return TimeOffFixture(session, testTimeOffHolder(session, scope, onChanged))
}

private class MutableInjuryAnalysisSession : SuggestionsSession {
    override val selectedAthleteId = MutableStateFlow("runner")
    private val selectionEvents = MutableSharedFlow<AthleteSelectionChange>(replay = 1, extraBufferCapacity = 8)
    override val selectionChanges = selectionEvents.asSharedFlow()
    override val writes = WriteCoordinator()
    override var selectionEpoch = 0L
        private set(value) {
            field = value
            selectionEvents.tryEmit(AthleteSelectionChange(selectedAthleteId.value, value))
        }
    override val athleteIds = listOf("runner")
    override val ownerId = "coach"
    override val client = com.runningcoach.testing.testClient(FakeIntervalsServer())
    var analyses = 0
    var activeInjury: InjuryReport? = null
    var methodKnown = true
    var contextOverride: AnalysisContext? = null
    var replacement: CreateResult = CreateResult.Failure("preflight", "No replacement configured")
    var revisionResult: CreateResult = CreateResult.Busy
    var revisionGate: CompletableDeferred<Unit>? = null
    var revisionStarted: CompletableDeferred<Unit>? = null

    init {
        selectionEvents.tryEmit(AthleteSelectionChange(selectedAthleteId.value, selectionEpoch))
    }

    fun select(athleteId: String) {
        selectedAthleteId.value = athleteId
        selectionEpoch++
    }

    override suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ): AnalysisContext {
        analyses++
        return contextOverride
            ?: AnalysisContext(emptyList(), 1, methodKnown, emptyList(), null, false, activeInjury, today = LocalDate(2026, 12, 8))
    }

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
        selectionEpoch: Long,
    ) = Unit

    override suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): CreateResult = replacement

    override suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: ReplaceToken?,
    ): CreateResult {
        revisionStarted?.complete(Unit)
        revisionGate?.await()
        return revisionResult
    }

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = error("Unexpected write")

    override suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = error("Unexpected write")

    override suspend fun threshold(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult = error("Unexpected write")

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult = error("Unexpected write")

    override suspend fun afterWrite() = Unit

    override fun log(message: String) = Unit

    override fun errorText(error: Exception) = error.message.orEmpty()
}

private class ComposeFakeHistoryGate(
    override val partialHistory: Boolean,
    private val readyInitially: Boolean = true,
) : PlanHistoryGate {
    private val mutable = MutableStateFlow(PlanHistoryGateState(ready = readyInitially))
    override val state = mutable
    var refreshCalls = 0
        private set

    override suspend fun refresh(athleteId: String) {
        refreshCalls++
        mutable.value = mutable.value.copy(athleteId = athleteId)
    }

    override suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    ) {
        setReady(athleteId)
    }

    fun setReady(athleteId: String) {
        mutable.value = PlanHistoryGateState(athleteId = athleteId, ready = true)
    }
}

private class ShellFakePlanHistoryGate : PlanHistoryGate {
    private val mutable = MutableStateFlow(PlanHistoryGateState(athleteId = "runner", ready = true))
    override val state = mutable
    override val partialHistory = false
    var refreshes = 0
        private set

    override suspend fun refresh(athleteId: String) {
        refreshes++
        mutable.value = PlanHistoryGateState(athleteId = athleteId, ready = true)
    }

    override suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    ) = Unit
}

private open class ShellPendingWrites(
    initial: PendingWritesState = PendingWritesState(),
) : PendingWrites {
    override val state = MutableStateFlow(initial)

    override suspend fun refresh() = Unit

    override suspend fun check(write: PendingWrite) = Unit

    override suspend fun release(write: PendingWrite) = Unit
}

private class ShellWebThreshold :
    ShellPendingWrites(),
    WebThreshold {
    override suspend fun write(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ) = AcceptResult.Busy
}

private const val SETTLE_MS = 500L
