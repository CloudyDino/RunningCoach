package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DesktopPlanDetailsRecovery
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.ui.DesktopSuggestionsSession
import com.runningcoach.ui.MoveCalendar.Companion.EVENT_OFFSET
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.MoveCalendar.Companion.PLAN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The calendar and the shared shell's events to a real [SuggestionsHolder] (availability SPEC AC 105, COR-6), on
 * [MoveCalendar]: a confirmed delete, and a settling that changes a deletion, each mark the analysis out of date.
 */
class CalendarSuggestionsWiringTest {
    @TempDir
    lateinit var dir: Path

    private val calendar by lazy { MoveCalendar(dir) }

    /** The shared shell's Suggestions and calendar on one [SessionGraph]. */
    private fun wired(
        session: AthleteSession,
        scope: CoroutineScope,
        reloadBuilder: () -> Unit = {},
    ): Pair<SuggestionsHolder, CalendarHolder> {
        val graph = SessionGraph(session, WriteRecoveries())
        val suggestions =
            SuggestionsHolder(
                DesktopSuggestionsSession(
                    session,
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
        graph.events.followShared(
            { athleteId, folderId -> suggestions.followApplied(athleteId, folderId) },
            suggestions::markStale,
            reloadBuilder,
        ) {}
        return suggestions to
            CalendarHolder(
                AppCalendarSession(session),
                scope,
                GraphCalendarServices(graph),
                DesktopTimeOffSession(session, graph.availability),
                AlwaysReadyCalendarEditGate(),
                NoCalendarRecovery(),
                onDeleted = { graph.events.emit(AppEvent.CalendarEdited) },
                onSpansChanged = { graph.events.emit(AppEvent.SpansChanged) },
                onMoved = { graph.events.emit(AppEvent.CalendarEdited) },
            )
    }

    @Test
    fun `a suggestion written, an Away revision's plan among them, reloads the plan builder without re-marking the analysis`() =
        runTest {
            val session = calendar.session()
            val graph = SessionGraph(session, WriteRecoveries())
            val suggestions =
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        graph.analysis,
                        graph.accept,
                        graph.threshold,
                        graph.planDetails,
                        graph.revisions,
                    ),
                    backgroundScope,
                    DesktopAcceptPolicy,
                    com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                )
            var reloads = 0
            graph.events.followShared(suggestions::followApplied, suggestions::markStale, { reloads++ }) {}

            graph.events.emit(AppEvent.SuggestionWritten)

            assertEquals(1, reloads)
            // The holder analyses again itself after its own writes, so the event must not mark the analysis stale
            // and run a second one.
            assertFalse(suggestions.state.value.stale)
        }

    @Test
    fun `a no-op write gate run emits no event and reloads neither calendar nor dashboard`() =
        runTest {
            val session = calendar.session()
            val graph = SessionGraph(session, WriteRecoveries())
            val calendar =
                CalendarHolder(
                    AppCalendarSession(session),
                    backgroundScope,
                    GraphCalendarServices(graph),
                    DesktopTimeOffSession(session, graph.availability),
                    AlwaysReadyCalendarEditGate(),
                    NoCalendarRecovery(),
                    onDeleted = { graph.events.emit(AppEvent.CalendarEdited) },
                    onSpansChanged = { graph.events.emit(AppEvent.SpansChanged) },
                    onMoved = { graph.events.emit(AppEvent.CalendarEdited) },
                )
            val dashboard = DashboardHolder(session, backgroundScope)
            calendar.refresh().join()
            dashboard.refresh().join()
            settleRequestLog(::runCurrent)
            val reads = calendarFixtureReads()
            var events = 0
            graph.events.subscribe { events++ }

            session.writes.runOrBusy(OWNER, "no-op") { Unit }
            settleRequestLog(::runCurrent)

            assertEquals(reads, calendarFixtureReads())
            assertEquals(0, events)
            session.close()
        }

    @Test
    fun `the App translates a holder write into SuggestionWritten for the plan builder`() =
        runTest {
            val session = calendar.session()
            val graph = SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery))
            val desktop =
                DesktopSuggestionsSession(
                    session,
                    graph.analysis,
                    graph.accept,
                    graph.threshold,
                    graph.planDetails,
                    graph.revisions,
                )
            val suggestionsSession =
                object : SuggestionsSession by desktop {
                    override suspend fun analyse(
                        folderId: Long?,
                        method: com.runningcoach.domain.MethodId?,
                    ) = com.runningcoach.app.AnalysisContext(
                        emptyList(),
                        PLAN,
                        true,
                        emptyList(),
                        null,
                        true,
                        null,
                        record = calendar.record(),
                        today =
                            java.time.LocalDate
                                .of(2027, 3, 3)
                                .toKotlinLocalDate(),
                        appliedFolderId = PLAN,
                    )
                }
            val suggestions =
                SuggestionsHolder(suggestionsSession, backgroundScope, DesktopAcceptPolicy, com.runningcoach.ui.AlwaysReadyPlanHistoryGate)
            var builderReloads = 0
            graph.events.followShared(suggestions::followApplied, suggestions::markStale, { builderReloads++ }) {}
            backgroundScope.launch { followSuggestionWrites(suggestions, graph.events) }
            runCurrent()
            suggestions.analyse().join()

            suggestions.setGoal(3_600).join()
            runCurrent()

            assertEquals(1, suggestions.changes.value, "${suggestions.state.value}")
            assertEquals(1, builderReloads)
            assertFalse(suggestions.state.value.stale)
            session.close()
        }

    @Test
    fun `availability AC 105 a delete confirmed on the App's calendar marks the Suggestions analysis out of date`() =
        runTest {
            val session = calendar.session()
            val (suggestions, holder) = wired(session, backgroundScope)
            holder.refresh().join()
            assertFalse(suggestions.state.value.stale)
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            holder.state.first { it.delete?.status == MoveEntryStatus.Enabled }
            holder.openDeleteCheck()!!.join()

            holder.confirmDelete()!!.join()

            assertEquals(
                WORKOUT_DELETED,
                holder.state.value.delete
                    ?.outcome,
            )
            assertTrue(suggestions.state.value.stale)
        }

    @Test
    fun `COR-2 a span saved on the App's calendar reloads the plan builder and marks the Suggestions analysis out of date`() =
        runTest {
            val session = calendar.session()
            var builderReloads = 0
            val (suggestions, holder) = wired(session, backgroundScope) { builderReloads++ }
            holder.refresh().join()
            assertFalse(suggestions.state.value.stale)

            holder.clickDay(LocalDate.of(2027, 3, 20).toKotlinLocalDate())
            holder.spans.save()!!.join()

            assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)
            assertEquals(1, builderReloads)
            assertTrue(suggestions.state.value.stale)
        }

    @Test
    fun `COR-6 a settling as the calendar loads that changes a deletion marks the Suggestions analysis out of date`() =
        runTest {
            // Workout 81's deletion was pending when the app stopped; its event is gone.
            calendar.events.remove(calendar.event(81))
            calendar.storeRecord(
                calendar.record().copy(
                    deletedWorkouts =
                        mapOf(81L to DeletedWorkoutRecord("${calendar.date(3)}", OWNER, EVENT_OFFSET + 81, DeletionState.PENDING)),
                ),
            )
            val session = calendar.session()

            val (suggestions, _) = wired(session, backgroundScope)

            suggestions.state.first { it.stale }
            assertEquals(
                DeletionState.EVENT_REMOVED,
                calendar.store
                    .load()
                    .plans
                    .getValue("$PLAN")
                    .deletedWorkouts
                    .getValue(81)
                    .state,
            )
            assertTrue(calendar.server.writes().isEmpty(), "${calendar.server.writes()}")
        }

    private fun calendarFixtureReads(): List<String> =
        this.calendar.server.requests
            .map { it.path }

    private fun settleRequestLog(advance: () -> Unit) {
        val timeout = System.nanoTime() + 5_000_000_000L
        var observed = calendarFixtureReads()
        var stableSince = System.nanoTime()
        do {
            Thread.sleep(20)
            advance()
            val current = calendarFixtureReads()
            if (current != observed) {
                observed = current
                stableSince = System.nanoTime()
            }
            if (calendar.server.inFlight == 0 &&
                System.nanoTime() - stableSince >= 300_000_000L
            ) {
                return
            }
        } while (System.nanoTime() < timeout)
        error("The calendar request log did not settle")
    }
}
