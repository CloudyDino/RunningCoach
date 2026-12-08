package com.runningcoach.web

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.PENDING_ON_THESE_DAYS
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ThresholdSession
import com.runningcoach.app.WriteAccess
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.HOLIDAY_EVENT
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import com.runningcoach.ui.CalendarSpans
import com.runningcoach.ui.CalendarState
import com.runningcoach.ui.PendingWritesState
import com.runningcoach.ui.SPAN_CHANGED
import com.runningcoach.ui.SPAN_NOT_THERE
import com.runningcoach.ui.TimeOffEntry
import com.runningcoach.ui.TimeOffHolder
import com.runningcoach.ui.timeOffRows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The browser's Time off and threshold writes end to end on the fake upstream, through the production session, holders
 * and recovery lists: each remote write loses its answer, a fresh tab lists it, and it settles only from a read that
 * proves it arrived or after the user's explicit release, never by sending it again.
 */
class BrowserTimeOffTest {
    private val day = LocalDate(2027, 1, 15)

    @Test
    fun createWithLostAnswerSettlesInAFreshTabWithoutAnotherPost() =
        timeOffTest {
            val first = tab()
            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            upstream.script(method = "POST", behavior = Faults.landThenDisconnect())
            spans.spans.save()!!.join()
            val editor = assertNotNull(spans.spans.state.value.editor)
            assertNotNull(editor.unconfirmed)
            assertNotNull(editor.intentId)
            assertTrue(editor.error.orEmpty().contains("may still arrive"), editor.error)
            assertNull(spans.spans.save(), "Save stays blocked until the create is checked")
            assertEquals(1, upstream.landedWrites().size)

            val second = tab()
            second.recovery.refresh()
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            assertTrue(
                second.recovery.state.value.message
                    .orEmpty()
                    .startsWith("Found in intervals.icu"),
            )
            spans.spans.checkAgain()!!.join()
            assertNull(spans.spans.state.value.editor)
            assertEquals(listOf("POST"), upstream.writes().map { it.method })
        }

    @Test
    fun suggestionsInjuryReportUsesJournaledSpanCreateAndRecoversWithoutResending() =
        timeOffTest {
            val first = tab()
            val holder = first.holder()
            holder.load().join()
            val today = first.session.today()
            upstream.script(method = "POST", behavior = Faults.landThenDisconnect())

            holder.reportInjury(today.minus(1, DateTimeUnit.DAY), "Synthetic calf", today, SpanKind.INJURED).join()

            val editor = assertNotNull(holder.spans.state.value.editor)
            assertNotNull(editor.unconfirmed)
            assertTrue(editor.error.orEmpty().contains("may still arrive"), editor.error)
            assertTrue(stored().injuryReports.isEmpty())
            assertEquals(1, upstream.landedWrites().size)

            val second = tab()
            val reloaded = second.holder()
            second.recovery.refresh()
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            assertEquals(1, upstream.landedWrites().size, "Recovery checks the existing event; it does not POST again.")
            reloaded.load().join()
            assertTrue(
                reloaded.state.value.events
                    .any { it.kind == SpanKind.INJURED && it.note == "Synthetic calf" },
            )
            assertTrue(stored().injuryReports.isEmpty())
        }

    @Test
    fun createThatNeverArrivedIsResentOnlyAfterTheUserReleasesIt() =
        timeOffTest {
            val first = tab()
            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            upstream.script(method = "POST", behavior = Faults.transportFailure())
            spans.spans.save()!!.join()
            assertNotNull(
                spans.spans.state.value.editor
                    ?.unconfirmed,
            )

            val second = tab()
            second.recovery.refresh()
            val pending =
                second.recovery.state.value.pending
                    .single()
            assertTrue(pending.create)
            assertEquals(RUNNER, pending.athleteId)
            assertTrue(pending.label.startsWith("Adding Holiday"), pending.label)
            second.recovery.check(pending)
            assertEquals(1, second.recovery.state.value.pending.size)
            spans.spans.checkAgain()!!.join()
            assertNotNull(
                spans.spans.state.value.editor
                    ?.unconfirmed,
                "A read alone never frees the create",
            )

            second.recovery.release(pending)
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            val said =
                second.recovery.state.value.message
                    .orEmpty()
            assertTrue(said.contains("add it again") && said.contains("could still arrive"), said)
            assertEquals(1, upstream.writes().size)

            spans.spans.checkAgain()!!.join()
            assertEquals(
                SPAN_NOT_THERE,
                spans.spans.state.value.editor
                    ?.notice,
            )
            spans.spans.save()!!.join()
            assertNull(spans.spans.state.value.editor)
            assertEquals(listOf("POST", "POST"), upstream.writes().map { it.method })
            assertEquals(1, upstream.landedWrites().size)
        }

    @Test
    fun createFoundChangedOutsideRunningCoachSettlesForReview() =
        timeOffTest {
            val first = tab()
            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            upstream.script(method = "POST", behavior = Faults.landThenDisconnect())
            spans.spans.save()!!.join()
            assertNotNull(
                spans.spans.state.value.editor
                    ?.unconfirmed,
            )
            assertNotNull(
                spans.spans.state.value.editor
                    ?.externalId,
            )
            val eventId =
                upstream.state
                    .eventsOf(RUNNER)
                    .single { it.externalId != null }
                    .id
            upstream.edit { it.editEvent(RUNNER, eventId) { event -> event.copy(name = "Renamed elsewhere") } }

            val second = tab()
            second.recovery.refresh()
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            assertEquals(1, second.changes)
            assertTrue(
                second.recovery.state.value.message
                    .orEmpty()
                    .startsWith("Found in intervals.icu, but it was changed outside RunningCoach"),
                second.recovery.state.value.message,
            )

            spans.spans.checkAgain()!!.join()
            val editor = assertNotNull(spans.spans.state.value.editor)
            assertNull(editor.unconfirmed)
            assertEquals(SPAN_CHANGED, editor.notice)
            assertEquals(eventId, editor.shown?.eventId)
            assertEquals("Renamed elsewhere", editor.shown?.name)
            assertEquals(listOf("POST"), upstream.writes().map { it.method })
        }

    @Test
    fun aStaleListedCreateSettledElsewhereIsFoundByItsKeyAndNeverOfferedAgain() =
        timeOffTest {
            val first = tab()
            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            upstream.script(method = "POST", behavior = Faults.landThenDisconnect())
            spans.spans.save()!!.join()
            // Tab A lists the create while its read fails, so it stays listed there.
            upstream.script(method = "GET", route = "/athlete/$RUNNER/events.*", behavior = Faults.status(403))
            first.recovery.refresh()
            val stale =
                first.recovery.state.value.pending
                    .single()
            val eventId =
                upstream.state
                    .eventsOf(RUNNER)
                    .single { it.externalId != null }
                    .id
            upstream.edit { it.editEvent(RUNNER, eventId) { event -> event.copy(name = "Renamed elsewhere") } }
            tab().recovery.refresh()

            first.recovery.check(stale)
            val said =
                first.recovery.state.value.message
                    .orEmpty()
            assertTrue(said.startsWith("Found in intervals.icu, but it was changed outside RunningCoach"), said)
            assertTrue("add it again" !in said, said)
            assertTrue(
                first.recovery.state.value.pending
                    .isEmpty(),
            )
            assertEquals(listOf("POST"), upstream.writes().map { it.method })
        }

    @Test
    fun theEditorsOwnCheckAgainSettlingAChangedCreateRefreshesThePendingList() =
        timeOffTest {
            val first = tab()
            var changes = 0
            val spans = CalendarSpans(first.session, first.scope) { changes++ }
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            upstream.script(method = "POST", behavior = Faults.landThenDisconnect())
            spans.spans.save()!!.join()
            val before = changes
            val eventId =
                upstream.state
                    .eventsOf(RUNNER)
                    .single { it.externalId != null }
                    .id
            upstream.edit { it.editEvent(RUNNER, eventId) { event -> event.copy(name = "Renamed elsewhere") } }
            spans.spans.checkAgain()!!.join()
            assertEquals(
                SPAN_CHANGED,
                spans.spans.state.value.editor
                    ?.notice,
            )
            assertEquals(before + 1, changes)
            first.recovery.refresh()
            assertTrue(
                first.recovery.state.value.pending
                    .isEmpty(),
            )
        }

    @Test
    fun aCreateOverAPendingChangeSaysTheChangeIsPending() =
        timeOffTest {
            val first = tab()
            val holder = first.holder()
            holder.load().join()
            holder.edit(holder.row { it is TimeOffEntry.Event && it.span.eventId == HOLIDAY_EVENT })
            holder.spans.setNote("Synthetic change")
            upstream.script(method = "PUT", behavior = Faults.landThenFail(502))
            holder.spans.save()!!.join()

            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(LocalDate(2026, 12, 25))
            spans.spans.save()!!.join()
            assertEquals(
                PENDING_ON_THESE_DAYS,
                spans.spans.state.value.editor
                    ?.error,
            )
            assertEquals(listOf("PUT"), upstream.writes().map { it.method })
        }

    @Test
    fun aBrowserWithNoRecordListsNothingPendingAndRecordsItsFirstWrite() =
        timeOffTest(null) {
            val first = tab()
            first.recovery.refresh()
            assertEquals(PendingWritesState(), first.recovery.state.value)
            val threshold = first.threshold()
            threshold.refresh()
            assertEquals(PendingWritesState(), threshold.state.value)
            val spans = CalendarSpans(first.session, first.scope) {}
            spans.calendarLoaded(CalendarState(today = TODAY))
            spans.clickDay(day)
            spans.spans.save()!!.join()
            assertNull(
                spans.spans.state.value.editor,
                spans.spans.state.value.editor
                    ?.error,
            )
            assertEquals(listOf("POST"), upstream.writes().map { it.method })
            stored()
        }

    @Test
    fun editWithLostAnswerStaysBlockedUntilReleased() =
        timeOffTest {
            val first = tab()
            val holder = first.holder()
            holder.load().join()
            holder.edit(holder.row { it is TimeOffEntry.Event && it.span.eventId == HOLIDAY_EVENT })
            holder.spans.setNote("Synthetic change")
            upstream.script(method = "PUT", behavior = Faults.landThenFail(502))
            holder.spans.save()!!.join()
            assertNotNull(
                holder.spans.state.value.editor
                    ?.error,
            )
            assertEquals(1, upstream.landedWrites().size)

            val second = tab()
            second.recovery.refresh()
            val pending =
                second.recovery.state.value.pending
                    .single()
            assertTrue(pending.label.startsWith("Changing Holiday"), pending.label)
            holder.spans.save()!!.join()
            second.recovery.check(pending)
            assertEquals(1, second.recovery.state.value.pending.size)
            assertEquals(1, upstream.writes().size, "No second PUT while the first may still arrive")

            second.recovery.release(pending)
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            assertTrue(
                second.recovery.state.value.message
                    .orEmpty()
                    .startsWith("Released. intervals.icu shows the change."),
            )
            assertEquals(1, second.changes)
            second.recovery.refresh()
            assertTrue(
                second.recovery.state.value.message
                    .orEmpty()
                    .contains("could still arrive"),
                "The refresh a release sets off keeps its warning",
            )
            second.recovery.refresh()
            assertNull(second.recovery.state.value.message, "Later refreshes don't repeat it")
            assertEquals(1, upstream.writes().size)
        }

    @Test
    fun deleteWithLostAnswerStaysBlockedUntilReleased() =
        timeOffTest {
            val holder = tab().holder()
            holder.load().join()
            holder.delete(holder.row { it is TimeOffEntry.Event && it.span.eventId == HOLIDAY_EVENT })
            upstream.script(method = "DELETE", behavior = Faults.landThenDisconnect())
            holder.spans.confirmRemoval()!!.join()
            assertNull(holder.spans.state.value.removal)
            assertTrue(
                holder.state.value.notice
                    .orEmpty()
                    .contains("may still arrive"),
                holder.state.value.notice,
            )

            val second = tab()
            second.recovery.refresh()
            val pending =
                second.recovery.state.value.pending
                    .single()
            assertTrue(pending.label.startsWith("Deleting Holiday"), pending.label)
            second.recovery.release(pending)
            assertTrue(
                second.recovery.state.value.pending
                    .isEmpty(),
            )
            assertTrue(
                second.recovery.state.value.message
                    .orEmpty()
                    .startsWith("Released. The entry is gone"),
            )
            assertEquals(listOf("DELETE"), upstream.writes().map { it.method })
        }

    @Test
    fun awayPeriodsAreAddedChangedAndDeletedInThisBrowserOnly() =
        timeOffTest(
            AppPreferences(
                ownerAthleteId = COACH,
                athletes = mapOf(RUNNER to AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("2027-02-01", "2027-02-05", id = "a1")))),
            ),
        ) {
            val holder = tab().holder()
            holder.away.load().join()
            holder.edit(holder.row { it is TimeOffEntry.Away })
            holder.away.setNote("Synthetic trip")
            holder.away.save().join()
            assertEquals("Synthetic trip", stored().awayPeriods.single().note)

            holder.away.startAdd()
            holder.away.setFirst(LocalDate(2027, 3, 1))
            holder.away.setLast(LocalDate(2027, 3, 2))
            withQuotaExceeded { holder.away.save().join() }
            assertNotNull(holder.away.state.value.error)
            assertEquals(1, stored().awayPeriods.size, "A failed save changes nothing")
            holder.away.save().join()
            assertEquals(2, stored().awayPeriods.size)

            val reloaded = tab().holder()
            reloaded.away.load().join()
            reloaded.delete(reloaded.row { it is TimeOffEntry.Away && it.row.span.note == "Synthetic trip" })
            reloaded.confirmRemoval().join()
            assertEquals(listOf("2027-03-01"), stored().awayPeriods.map { it.first })
            assertTrue(upstream.writes().isEmpty())
        }

    @Test
    fun injuryReportsAreAddedChangedAndDeletedInThisBrowserOnly() =
        timeOffTest(null) {
            val first = tab()
            first.session.updateAthleteSettings(RUNNER) {
                it.copy(injuryReports = listOf(InjuryReportRecord("2026-11-20", "Synthetic calf")))
            }
            assertEquals("Synthetic calf", stored().injuryReports.single().note)

            val holder = tab().holder()
            holder.load().join()
            holder.edit(holder.row { it is TimeOffEntry.Report })
            holder.setReportNote("Synthetic calf, easing")
            holder.setReportResolved(LocalDate(2026, 12, 1))
            withStorageUnavailable { holder.saveReport().join() }
            assertNotNull(holder.state.value.error)
            assertEquals("Synthetic calf", stored().injuryReports.single().note)
            holder.saveReport().join()
            assertEquals(InjuryReportRecord("2026-11-20", "Synthetic calf, easing", "2026-12-01"), stored().injuryReports.single())

            holder.delete(holder.row { it is TimeOffEntry.Report })
            holder.confirmRemoval().join()
            assertTrue(stored().injuryReports.isEmpty())
            assertTrue(upstream.writes().isEmpty())
        }

    @Test
    fun thresholdChangeWithLostAnswerBlocksItsRecordAndAthleteSettingsUntilReleased() =
        timeOffTest {
            val first = tab()
            val threshold = first.threshold()
            upstream.script(method = "PUT", behavior = Faults.landThenDisconnect())
            val result = assertIs<AcceptResult.Failure>(threshold.write(RUNNER, thresholdAction))
            assertTrue(result.message.contains("may still arrive"), result.message)
            assertEquals(1, upstream.landedWrites().size)

            val second = tab()
            val reloaded = second.threshold()
            reloaded.refresh()
            val pending =
                reloaded.state.value.pending
                    .single()
            assertEquals(RUNNER, pending.athleteId)
            assertEquals(thresholdAction.tPaceSecPerMi, assertNotNull(pending.paceSecPerMi), 0.001)
            assertIs<AcceptResult.NotWritable>(reloaded.write(RUNNER, thresholdAction))
            assertFailsWith<PreferencesException> { second.session.updateAthleteSettings(RUNNER) { it } }
            reloaded.check(pending)
            assertEquals(1, reloaded.state.value.pending.size)
            assertEquals(1, upstream.writes().size)

            second.select(COACH)
            reloaded.release(pending)
            assertEquals(1, reloaded.state.value.pending.size, "Another athlete's change is released only once selected")
            assertEquals("Switch to this athlete to check it.", reloaded.state.value.message)
            second.select(RUNNER)

            reloaded.release(pending)
            assertTrue(
                reloaded.state.value.pending
                    .isEmpty(),
            )
            assertTrue(
                reloaded.state.value.message
                    .orEmpty()
                    .contains("could still arrive"),
            )
            second.session.updateAthleteSettings(RUNNER) { it }
            assertEquals(1, upstream.writes().size)
        }

    private val thresholdAction =
        SuggestionAction.WriteThreshold(
            RUN_SETTINGS + 1,
            400.0,
            AnchorCandidate(AnchorSource.MANUAL, LocalDate(2026, 12, 1), 10_000.0, 2_500.0, null),
            METERS_PER_MILE / 4.0,
        )

    private inner class TimeOffTab(
        private val harness: WriteHarness,
        val scope: CoroutineScope,
    ) {
        private val now = { Instant.parse("2026-12-07T18:00:00Z") }
        val client = IntervalsClient(harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})

        fun select(athleteId: String) = reads.select(athleteId)

        private val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC }).also { it.select(RUNNER) }
        private val store = BrowserPreferencesStore(harness.databaseName)
        private val calendar = BrowserCalendarSession(client, reads, store, now)
        private val journal = BrowserWriteJournal(harness.databaseName, COACH)
        private val record = BrowserRecordPresence(harness.databaseName, COACH)
        val session = BrowserTimeOffSession(calendar, reads, store, journal, record) { it.message.orEmpty() }
        var changes = 0
        val recovery = BrowserSpanRecovery(session) { changes++ }

        fun holder() = TimeOffHolder(session, scope)

        fun threshold() =
            BrowserThreshold(
                object : ThresholdSession {
                    override val client = this@TimeOffTab.client
                    override val writes: WriteAccess = BrowserWriteCoordinator(COACH)

                    override suspend fun currentThresholdAnchor(athleteId: String) = thresholdAction.anchor
                },
                { listOf(COACH, RUNNER) },
                { reads.selectedAthleteId.value },
                journal,
                record,
            )
    }

    private fun timeOffTest(
        seed: AppPreferences? = AppPreferences(ownerAthleteId = COACH),
        block: suspend TimeOffScenario.() -> Unit,
    ) = runHarnessTest {
        initializeTimeZones()
        withWriteHarness {
            seed?.let { seedPreferences(it) }
            val scenario = TimeOffScenario(this)
            try {
                scenario.block()
            } finally {
                scenario.close()
            }
        }
    }

    private inner class TimeOffScenario(
        private val harness: WriteHarness,
    ) {
        val upstream get() = harness.upstream
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val opened = mutableListOf<TimeOffTab>()

        fun tab() = TimeOffTab(harness, scope).also { opened += it }

        suspend fun stored(): AthleteSettings =
            assertNotNull(
                BrowserPreferencesStore(harness.databaseName)
                    .load(COACH, setOf(PreferenceResources.athlete(RUNNER))),
            ).preferences.settings(RUNNER)

        suspend fun <T> withQuotaExceeded(block: suspend () -> T) = harness.withQuotaExceeded(block)

        suspend fun <T> withStorageUnavailable(block: suspend () -> T) = harness.withStorageUnavailable(block)

        fun close() {
            scope.cancel()
            opened.forEach { it.client.close() }
        }
    }

    private fun TimeOffHolder.row(matches: (TimeOffEntry) -> Boolean) =
        timeOffRows(state.value.events, away.state.value.rows, state.value.reports).first { matches(it.entry) }
}
