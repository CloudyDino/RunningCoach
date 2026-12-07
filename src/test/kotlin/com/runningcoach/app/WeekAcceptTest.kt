package com.runningcoach.app

import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.LooseCalendar.Put
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Rule 1's week card's one Accept (DOMAIN "§6 rule 1"): every workout it changes written in date order, checked first and
 * read back, and on any failure, lost answer, read-back mismatch or cancellation the ones already written restored, the
 * last first, each only while it still holds its edit. On calendar workouts and on the applied plan. Synthetic athletes.
 */
class WeekAcceptTest {
    @TempDir
    lateinit var dir: Path

    private var server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }
    private val nextMonday = mondayOnOrBefore(today).plusWeeks(1)
    private lateinit var calendar: LooseCalendar
    private lateinit var session: AthleteSession

    /**
     * A calendar of five 13 km loose easy runs next week, 65 km against the athlete's recent 40 km, at their own easy band,
     * or, with [plan], that plan applied and no loose run.
     */
    private fun fresh(plan: LooseCalendar.Plan? = null): LooseCalendar {
        server = FakeIntervalsServer()
        val cal = LooseCalendar(server, OWNER, today, plan = plan)
        cal.events.removeIf { it.id == LooseCalendar.EVENT_ID }
        if (plan == null) {
            listOf(0, 1, 2, 3, 5).forEachIndexed { i, day ->
                cal.events +=
                    LooseCalendar.Event(LOOSE_BASE + i, nextMonday.plusDays(day.toLong()), "Easy Run", "- Easy 13km ${cal.easyBand} Pace")
            }
        }
        return cal
    }

    private suspend fun TestScope.analyse(
        cal: LooseCalendar = fresh(),
        units: String = "KILOMETRES",
        plans: Map<String, PlanRecord> = emptyMap(),
    ): AnalysisContext {
        calendar = cal
        store.update {
            it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to cal.settings), display = DisplayPrefs(units = units), plans = plans)
        }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        return AnalysisService(session).analyse(null, null)
    }

    private fun accept() = AcceptService(session, VerificationRunner(session))

    private fun weekCard(context: AnalysisContext): Suggestion =
        context.suggestions.single { it.ruleId == RuleIds.rule(1) && it.action == SuggestionAction.TrimWeek }

    private suspend fun acceptWeek(context: AnalysisContext): AcceptResult =
        accept().acceptCalendar(weekCard(context), checkNotNull(context.calendar))

    private fun writes() = server.writes().map { "${it.method} ${it.path}" }

    private fun event(id: Long) = calendar.events.single { it.id == id }

    @Test
    fun `a calendar week card writes every event it changes in date order, reads them back, and touches no other`() =
        runTest {
            val context = analyse()
            val card = weekCard(context)
            val edits = card.weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 2 && edits.all { it.writable }, "${card.weekEdits}")

            val result = assertIs<AcceptResult.Success>(acceptWeek(context))

            assertEquals(edits.map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.written)
            assertEquals(edits.map { "PUT /athlete/$OWNER/events/${it.workoutId}" }, writes())
            edits.forEach { assertEquals(it.after.text, event(it.workoutId).description) }
        }

    @Test
    fun `a calendar week card with any event changed since the analysis is stale and writes none`() =
        runTest {
            val context = analyse()
            val last = weekCard(context).weekEdits.maxBy { it.date }
            event(last.workoutId).description = "Changed by the athlete"

            assertEquals(AcceptResult.Stale, acceptWeek(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a PUT refused partway restores the events written before it, the last first, and lists them as restored`() =
        runTest {
            val context = analyse()
            val (first, second, third) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.OK, Put.REJECT)

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals(
                listOf(first.workoutId, second.workoutId, third.workoutId, second.workoutId, first.workoutId),
                calendar.sent.map { it.first },
            )
            assertEquals(listOf(second, first).map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.restored)
            assertEquals(emptyList(), result.written)
            assertEquals(emptyList(), result.uncertain)
            listOf(first, second, third).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
        }

    @Test
    fun `an event changed in intervals icu before its restore is left as it is and listed as written`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.OK, Put.REJECT)
            // The check before writing, the second event's restore read, then the first's, which finds it changed.
            calendar.gets += { true }
            calendar.gets += { true }
            calendar.gets += {
                it.events.single { e -> e.id == first.workoutId }.description = "Changed by the athlete"
                true
            }

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertTrue("was changed in intervals.icu since this Accept wrote it" in result.message, result.message)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${first.workoutId}")), result.written)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${second.workoutId}")), result.restored)
            assertEquals("Changed by the athlete", event(first.workoutId).description)
        }

    @Test
    fun `a PUT whose answer was lost after it landed is restored with those before it`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += Put.OK
            calendar.failEveryAttempt(Put.LOST_APPLIED)

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals(listOf(second, first).map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.restored)
            listOf(first, second).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
        }

    @Test
    fun `a read-back that differs restores every event written, the last first`() =
        runTest {
            val context = analyse()
            val edits = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += Put.OK
            calendar.puts += Put.IGNORED

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertTrue("did not read back as written" in result.message, result.message)
            edits.forEach { assertEquals(it.before.text, event(it.workoutId).description) }
            // The second, which never took the edit, still holds its text and gets no restore PUT.
            assertEquals(
                edits.reversed().map { it.workoutId }.filterNot { it == edits[1].workoutId },
                calendar.sent.drop(edits.size).map { it.first },
            )
        }

    @Test
    fun `an Accept cancelled during a later PUT restores that event and those before it before it ends`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.holdPutNumber = 2
            calendar.releasePut = CompletableDeferred()

            val pending = async { acceptWeek(context) }
            calendar.putStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(listOf(first.workoutId, second.workoutId, second.workoutId, first.workoutId), calendar.sent.map { it.first })
            listOf(first, second).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
            assertTrue(OWNER !in session.writes.inFlight.value)
        }

    @Test
    fun `in miles the calendar card keeps easy runs to 2 mi, and in kilometres to 3 km`() =
        runTest {
            for ((units, floor) in listOf("MILES" to 2 * 1609.344, "KILOMETRES" to 3000.0)) {
                val card = weekCard(analyse(units = units))
                card.weekEdits.forEach { assertTrue(it.volumeAfter >= floor - 1e-6, "$units $it") }
                assertTrue(card.title!!.endsWith(if (units == "MILES") "mi allowed" else "km allowed"), "${card.title}")
            }
        }

    @Test
    fun `a plan week card edits each workout in place with its event, in date order, and restores them the last first`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK)
            val context = analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record()))
            val card = context.suggestions.single { !it.calendarWorkout && it.action == SuggestionAction.TrimWeek }
            val edits = card.weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 2 && edits.all { it.writable }, "$card")
            val eventOf = { workoutId: Long -> calendar.events.single { it.planWorkoutId == workoutId }.id }

            val written = accept().accept(card, checkNotNull(context.accept), OWNER)

            assertTrue(written is AcceptResult.Success || written is AcceptResult.VerificationFailed, "$written")
            assertEquals(
                edits.flatMap {
                    listOf(
                        "PUT /athlete/$OWNER/workouts/${it.workoutId}",
                        "PUT /athlete/$OWNER/events/${eventOf(it.workoutId)}",
                    )
                },
                writes(),
            )
            edits.forEach { assertEquals(it.after.text, calendar.workoutText(it.workoutId)) }

            // Analysed again from the plan as written before, the second event PUT is refused: the second workout, then
            // the first event and workout, are restored.
            val again = analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record()))
            val retry = again.suggestions.single { !it.calendarWorkout && it.action == SuggestionAction.TrimWeek }
            val (one, two) = retry.weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.REJECT)

            val failed = assertIs<AcceptResult.Failure>(accept().accept(retry, checkNotNull(again.accept), OWNER))

            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/${one.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(one.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${two.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(two.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${two.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(one.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${one.workoutId}",
                ),
                writes(),
            )
            listOf(one, two).forEach { assertEquals(it.before.text, calendar.workoutText(it.workoutId)) }
            assertTrue(WrittenObject(WrittenObject.WORKOUT, "${one.workoutId}") in failed.restored, "$failed")
        }

    private fun record() =
        PlanRecord(
            folderId = PLAN_ID,
            ownerId = OWNER,
            athleteId = OWNER,
            method = MethodId.DANIELS.name,
            origin = PlanOrigin.GENERATED,
            planType = PlanType.BASE.name,
            runsPerWeek = 5,
            distanceUnit = "KM",
            walksCounted = false,
            levels = WeekLevelsRecord(LEVEL_M, listOf(LEVEL_M)),
        )

    private companion object {
        const val OWNER = "i700002"
        const val PLAN_ID = 7L
        const val LOOSE_BASE = 9400L
        const val LEVEL_M = 36_000.0

        /** A 46 km plan week, labelled as the app writes plans: 26 km easy, a threshold session and a 14 km long run. */
        val PLAN_WEEK =
            listOf(
                Triple(1, "Easy 10 km", "- easy 10km 5:44/km-6:22/km Pace"),
                Triple(
                    2,
                    "Threshold",
                    "- warm up 2km 5:44/km-6:22/km Pace\n- T 6km 4:40/km-4:48/km Pace\n- cool down 2km 5:44/km-6:22/km Pace",
                ),
                Triple(3, "Easy 8 km", "- easy 8km 5:44/km-6:22/km Pace"),
                Triple(5, "Easy 8 km", "- easy 8km 5:44/km-6:22/km Pace"),
                Triple(6, "Long run", "- long 14km 5:44/km-6:22/km Pace"),
            )
    }
}
