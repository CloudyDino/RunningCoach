package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.syntheticSuggestion
import com.runningcoach.testing.testClient
import com.runningcoach.ui.DesktopSuggestionsSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** How the Suggestions page and the Dashboard show calendar workouts that are not part of a plan (DOMAIN "Calendar workouts"). */
class CalendarSuggestionsTest {
    @TempDir
    lateinit var dir: Path

    private val today = PlanFixtures.TODAY
    private val check = CalendarCheck(upcoming = 5, unreadable = emptyList(), withPlan = false, analysedSettings = AthleteSettings())
    private val edit =
        syntheticSuggestion(
            ruleId = RuleIds.PACE,
            reason = "Easy Run on Thu 4 Mar asks for 4:30/km, faster than your current easy pace. More.",
            action = SuggestionAction.CalendarEdit,
            before = WorkoutSnapshot("Easy Run", null, "- Easy 8km 4:30/km-4:40/km Pace"),
            after = WorkoutSnapshot("Easy Run", null, "- Easy 8km 5:30/km-6:00/km Pace"),
        ).copy(calendarWorkout = true, change = ProposedChange.REPACE, targetKind = WorkoutKind.EASY)

    @Test
    fun `calendar workout suggestions are grouped and labelled apart from a plan's, and their card says so`() {
        val plan = syntheticSuggestion(ruleId = RuleIds.rule(1), action = SuggestionAction.WorkoutEdit, fingerprint = "plan")

        val sorted = triage(listOf(plan, edit))

        assertEquals(listOf("Volume", CALENDAR_KIND), sorted.groups.map { it.kind })
        assertEquals("Calendar workout · Easy Run on Thu 4 Mar asks for 4:30/km, faster than your current easy pace", rowDetail(edit))
        assertEquals("Run Thursday's easy run at your current paces", cardTitle(edit, Units.KILOMETRES))
        assertEquals(CardButton.ACCEPT, cardButton(edit))
        assertEquals(
            SummaryRow("2 calendar workout changes", "Run Thursday's easy run at your current paces"),
            suggestionSummary(listOf(edit, edit.copy(fingerprint = "b")), null, Units.KILOMETRES).single(),
        )
    }

    @Test
    fun `with no plan the page says the method-specific checks don't apply and names the workouts it couldn't read`() {
        val unread = CalendarEvent(31, CalendarEvent.WORKOUT, today.plusDays(2).toKotlinLocalDate(), "Fartlek", null, null)

        assertEquals(
            "Not part of a plan: method-specific checks don't apply. 5 upcoming calendar workouts checked against your recent " +
                "running: weekly volume, long runs, hard days, time off and paces. Accept edits that calendar workout in place.",
            calendarNoticeText(check),
        )
        assertTrue(calendarNoticeText(check.copy(withPlan = true)).contains("beside your plan count as extra load"))
        assertEquals(null, unreadableText(emptyList()))
        assertEquals(
            "Couldn't read 1 calendar workout, so it was skipped: Fri 5 Mar \"Fartlek\". Give each step a distance or a time " +
                "in intervals.icu to have it checked.",
            unreadableText(listOf(unread)),
        )
    }

    @Test
    fun `an empty list with calendar workouts read says they pass, not that no plan is applied`() {
        assertEquals("Your calendar workouts pass every check for the runs and wellness on record.", noSuggestionsText(false, check))
        assertEquals(
            "The plan and your calendar workouts pass every rule for the runs and wellness on record.",
            noSuggestionsText(true, check.copy(withPlan = true)),
        )
        // Only workouts it could not read leave it saying no plan is applied, as before.
        val unreadOnly =
            check.copy(
                upcoming = 1,
                unreadable = listOf(CalendarEvent(31, CalendarEvent.WORKOUT, today.toKotlinLocalDate(), "Fartlek", null, null)),
            )
        assertEquals(
            "No plan is applied. Create one on the Plan page, and its suggestions show here.",
            noSuggestionsText(false, unreadOnly),
        )

        val analysed =
            AnalysisContext(emptyList(), null, false, emptyList(), null, true, null, today = today.toKotlinLocalDate(), calendar = check)
        assertEquals("Nothing to change in your calendar workouts.", emptySummaryText(SuggestionsState(context = analysed)))
        assertEquals("No plan is applied.", emptySummaryText(SuggestionsState(context = analysed.copy(calendar = null))))
    }

    @Test
    fun `accepting a calendar workout's fix from Suggestions writes that calendar event and analyses again`() =
        runTest {
            val server = FakeIntervalsServer()
            val calendar = LooseCalendar(server, ATHLETE, today)
            val holder = holder(server, calendar)
            holder.analyse().join()
            val fix =
                holder.state
                    .first { it.context != null }
                    .context!!
                    .suggestions
                    .single { it.ruleId == RuleIds.PACE }

            holder.accept(fix).join()
            advanceUntilIdle()

            assertIs<AcceptResult.Success>(holder.state.value.result)
            assertEquals(
                listOf("PUT /athlete/$ATHLETE/events/${LooseCalendar.EVENT_ID}"),
                server.writes().map { "${it.method} ${it.path}" },
            )
            // Analysed again, the re-paced run passes.
            assertTrue(
                holder.state.value.context!!
                    .suggestions
                    .none { it.ruleId == RuleIds.PACE },
            )
        }

    @Test
    fun `accepting a calendar week card from Suggestions writes each of its calendar events and nothing else`() =
        runTest {
            val server = FakeIntervalsServer()
            val calendar = LooseCalendar(server, ATHLETE, today)
            // Five 13 km easy runs next week at the athlete's easy band, far over their recent 40 km.
            calendar.events.clear()
            val monday = mondayOnOrBefore(today).plusWeeks(1)
            listOf(0, 1, 2, 3, 5).forEachIndexed { i, day ->
                calendar.events +=
                    LooseCalendar.Event(WEEK_BASE + i, monday.plusDays(day.toLong()), "Easy Run", "- Easy 13km ${calendar.easyBand} Pace")
            }
            val holder = holder(server, calendar)
            holder.analyse().join()
            val card =
                holder.state
                    .first { it.context != null }
                    .context!!
                    .suggestions
                    .single { it.ruleId == RuleIds.rule(1) && it.action == SuggestionAction.TrimWeek }
            assertTrue(card.calendarWorkout, "$card")
            val edits = card.weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 2, "$edits")

            holder.accept(card).join()
            advanceUntilIdle()

            assertIs<AcceptResult.Success>(holder.state.value.result, "${holder.state.value}")
            assertEquals(
                edits.map { "PUT /athlete/$ATHLETE/events/${it.workoutId}" },
                server.writes().map { "${it.method} ${it.path}" },
            )
            edits.forEach { e -> assertEquals(e.after.text, calendar.events.single { it.id == e.workoutId }.description) }
        }

    private fun TestScope.holder(
        server: FakeIntervalsServer,
        calendar: LooseCalendar,
    ): SuggestionsHolder {
        val store = PreferencesStore(dir.resolve("preferences.json"))
        store.save(store.load().copy(ownerAthleteId = ATHLETE, athletes = mapOf(ATHLETE to calendar.settings)))
        val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        val session = AthleteSession(testClient(server), ATHLETE, listOf(ATHLETE), services)
        return SuggestionsHolder(
            DesktopSuggestionsSession(
                session,
                AnalysisService(session),
                AcceptService(session, VerificationRunner(session)),
                ThresholdWriter(session),
                testPlanDetailsWriter(session),
                RevisionService(session, PlanWriter(session, VerificationRunner(session))),
            ),
            backgroundScope,
            DesktopAcceptPolicy,
            com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
        )
    }

    private companion object {
        const val ATHLETE = "i700002"
        const val WEEK_BASE = 9400L
    }
}
