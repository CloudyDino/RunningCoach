package com.runningcoach.app

import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.leaves
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.LooseCalendar.Put
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import com.runningcoach.testing.weekCards
import com.runningcoach.ui.DisplayHolder
import com.runningcoach.ui.DisplayStore
import com.runningcoach.ui.SavedDisplay
import com.runningcoach.ui.Units
import com.runningcoach.ui.followDisplayUnits
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An athlete with workouts an outside AI tool put on the calendar (DOMAIN "Calendar workouts"): the analysis checks
 * them, with no plan or beside the applied one, and Accept edits that one calendar event, nothing else, or refuses and
 * restores as the plan's in-place Accept does. Synthetic athletes only.
 */
class CalendarWorkoutsServiceTest {
    @TempDir
    lateinit var dir: Path

    private var server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }
    private val nextMonday = mondayOnOrBefore(today).plusWeeks(1)
    private lateinit var calendar: LooseCalendar
    private lateinit var session: AthleteSession

    /** A calendar on a fresh intervals.icu, which the next analysis reads: no route or request of the last one is kept. */
    private fun fresh(plan: LooseCalendar.Plan? = null): LooseCalendar {
        server = FakeIntervalsServer()
        return LooseCalendar(server, OWNER, today, plan = plan)
    }

    private suspend fun TestScope.analyse(
        cal: LooseCalendar = fresh(),
        units: String = "MILES",
        plans: Map<String, PlanRecord> = emptyMap(),
        folderId: Long? = null,
    ): AnalysisContext {
        calendar = cal
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to cal.settings), plans = plans) }
        session = session(if (units == "KILOMETRES") DistanceUnit.KM else DistanceUnit.MI)
        return AnalysisService(session).analyse(folderId, null)
    }

    /** A session showing distances in [unit]; none until the app knows it when null. */
    private fun TestScope.session(unit: DistanceUnit?): AthleteSession {
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        return AthleteSession(testClient(server), OWNER, listOf(OWNER), services, displayUnit = unit)
    }

    private fun accept() = AcceptService(session, VerificationRunner(session))

    private fun pace(context: AnalysisContext): Suggestion =
        context.suggestions.single { it.ruleId == RuleIds.PACE && it.targetWorkoutId == LooseCalendar.EVENT_ID }

    private fun writes() = server.writes().map { "${it.method} ${it.path}" }

    private suspend fun acceptPace(context: AnalysisContext): AcceptResult =
        accept().acceptCalendar(pace(context), checkNotNull(context.calendar))

    @Test
    fun `with no plan applied the calendar workouts are checked, and the fix is a calendar edit labelled as such`() =
        runTest {
            val context = analyse()

            assertNull(context.folderId)
            val check = assertNotNull(context.calendar)
            assertEquals(1, check.upcoming)
            assertEquals(false, check.withPlan)
            val suggestion = pace(context)
            assertTrue(suggestion.calendarWorkout && suggestion.writable, suggestion.reason)
            assertEquals(SuggestionAction.CalendarEdit, suggestion.action)
            assertEquals(ProposedChange.REPACE, suggestion.change)
            assertEquals(LooseCalendar.EVENT_ID, suggestion.targetWorkoutId)
        }

    @Test
    fun `T9 with no plan the reasons are in the display unit, and the edited line keeps its own unit`() =
        runTest {
            val miles = pace(analyse())
            assertTrue("asks for 7:15/mi" in miles.reason && "/mi-" in miles.reason, miles.reason)

            val km = pace(analyse(units = "KILOMETRES"))
            assertTrue("asks for 4:30/km" in km.reason && "/km-" in km.reason, km.reason)
            // The athlete wrote kilometres: whatever the display unit, the edit keeps them.
            assertTrue(checkNotNull(miles.after).text.contains("8km") && "/km-" in miles.after!!.text, miles.after!!.text)
        }

    @Test
    fun `a metric owner with no units chosen gets the reasons and the edit written in kilometres, as the app shows them`() =
        runTest {
            server = FakeIntervalsServer()
            calendar = LooseCalendar(server, OWNER, today, measurementPreference = "meters")
            store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to calendar.settings)) }
            session = session(unit = null)
            val display = DisplayHolder(NoDisplayChosen, backgroundScope)
            backgroundScope.launch { followDisplayUnits(session, display) {} }

            val context = AnalysisService(session).analyse(null, null)

            assertEquals(Units.KILOMETRES, display.state.value.units)
            val fix = pace(context)
            assertTrue("asks for 4:30/km" in fix.reason && "/mi" !in fix.reason, fix.reason)
            assertIs<AcceptResult.Success>(acceptPace(context))
            val written = calendar.sent.single().third
            assertTrue("/km" in written && "/mi" !in written, written)
        }

    @Test
    fun `RR2-1 a calendar event's single pace target, decoded as intervals icu sends it, is read and quoted as stated`() =
        runTest {
            val json =
                """{"id":1,"category":"WORKOUT","type":"Run","start_date_local":"2027-03-09T00:00:00","name":"Easy Run",""" +
                    """"workout_doc":{"steps":[{"text":"Easy","distance":8000.0,"pace":{"value":300,"units":"secs/km"}}]}}"""
            val step =
                DtoMapping
                    .event(IntervalsJson.decodeFromString<EventDto>(json))
                    .doc
                    ?.leaves()
                    ?.single()
            assertEquals(300 * METERS_PER_MILE / 1000, checkNotNull(step?.statedPace), 1e-9)

            // The fake calendar serves the same shape for a single pace, so the analysis reads it through DtoMapping.event.
            val cal = fresh().apply { event.description = "- Easy 8km 4:30/km Pace" }
            val fix = pace(analyse(cal, units = "KILOMETRES"))
            assertTrue("asks for 4:30/km," in fix.reason, fix.reason)
        }

    @Test
    fun `Accept PUTs the target calendar event's name and text alone, reads it back, and leaves the event beside it alone`() =
        runTest {
            // A second loose run on the same day, as fast, so a wrong lookup by day or by first event would show.
            // Listed first, so reading the day's first event instead of the target's id would edit it.
            val cal = fresh().apply { events.add(0, LooseCalendar.Event(OTHER_ID, event.date, "Easy Run", LooseCalendar.FAST_EASY)) }
            val context = analyse(cal)

            val result = assertIs<AcceptResult.Success>(acceptPace(context))

            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${LooseCalendar.EVENT_ID}")), result.written)
            assertEquals(listOf("PUT /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}"), writes())
            assertEquals(setOf("name", "description"), Json.parseToJsonElement(server.writes().single().body).jsonObject.keys)
            // The note and the line's own amount are kept; only the pace changes.
            assertEquals("Easy, conversational.\n\n- Easy 8km ${cal.easyBand} Pace intensity=active", cal.event.description)
            assertEquals(LooseCalendar.FAST_EASY, cal.events.single { it.id == OTHER_ID }.description)
            // Each GET of the Accept read only the event's own day.
            val reads = server.requests.filter { it.method == "GET" && it.path.endsWith("/events") }.takeLast(2)
            reads.forEach { assertEquals(cal.event.date.toString() to cal.event.date.toString(), it.query["oldest"] to it.query["newest"]) }
        }

    @Test
    fun `T3 an event changed in intervals icu since the analysis is refused as stale with nothing written`() =
        runTest {
            val changes: List<Pair<String, (LooseCalendar) -> Unit>> =
                listOf(
                    "text" to { c -> c.event.description = c.event.description!!.replace("8km", "10km") },
                    "renamed" to { c -> c.event.name = "Easy Run (moved)" },
                    "linked to a plan" to { c -> c.event.planFolderId = 7 },
                    "moved to another day" to { c -> c.event.date = c.event.date.plusDays(1) },
                    "made a ride" to { c -> c.event.type = "Ride" },
                    "deleted" to { c -> c.events.removeIf { it.id == LooseCalendar.EVENT_ID } },
                )
            for ((what, change) in changes) {
                val context = analyse()
                change(calendar)
                assertEquals(AcceptResult.Stale, acceptPace(context), what)
                assertEquals(emptyList(), writes(), what)
            }
        }

    @Test
    fun `settings changed since the analysis make the Accept stale`() =
        runTest {
            val context = analyse()
            store.update { p -> p.withAthlete(OWNER) { it.copy(volumeCeilingMeters = 30_000.0) } }

            assertEquals(AcceptResult.Stale, acceptPace(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `T2 an advisory, a plan edit, a past-dated card and an unread calendar are refused with nothing written`() =
        runTest {
            val context = analyse()
            val check = checkNotNull(context.calendar)
            val fix = pace(context)

            val advisory = assertIs<AcceptResult.NotWritable>(accept().acceptCalendar(fix.copy(writable = false), check))
            val planEdit =
                assertIs<AcceptResult.NotWritable>(accept().acceptCalendar(fix.copy(action = SuggestionAction.WorkoutEdit), check))
            val past =
                assertIs<AcceptResult.NotWritable>(
                    accept().acceptCalendar(fix.copy(targetDate = today.minusDays(1).toKotlinLocalDate()), check),
                )
            calendar.gets += { false }
            val unread = assertIs<AcceptResult.NotWritable>(accept().acceptCalendar(fix, check))

            assertEquals("the suggestion is advisory only", advisory.reason)
            assertEquals("the suggestion is advisory only", planEdit.reason)
            assertEquals(AcceptService.PAST_WORKOUT_REASON, past.reason)
            assertEquals(AcceptService.CALENDAR_UNREAD_REASON, unread.reason)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `T2 a second Accept while the first holds the athlete's write lock is Busy and sends nothing`() =
        runTest {
            val context = analyse()
            calendar.releasePut = CompletableDeferred()
            val release = checkNotNull(calendar.releasePut)

            val first = async { acceptPace(context) }
            calendar.putStarted.await()
            val sentBefore = server.requests.size
            val second = acceptPace(context)
            val sentDuring = server.requests.size
            release.complete(Unit)

            assertEquals(AcceptResult.Busy, second)
            assertEquals(sentBefore, sentDuring)
            assertIs<AcceptResult.Success>(first.await())
            assertEquals(1, calendar.sent.size)
        }

    @Test
    fun `T1 a PUT rejected outright is a failure with nothing restored, nothing written and nothing uncertain`() =
        runTest {
            val context = analyse()
            calendar.puts += Put.REJECT

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertEquals(1, calendar.sent.size)
            assertEquals(emptyList(), result.written)
            assertEquals(emptyList(), result.uncertain)
            assertEquals(LooseCalendar.FAST_EASY, calendar.event.description)
        }

    @Test
    fun `T1 T16 a PUT failing after it landed is restored to the text before, and so is one whose answers were lost`() =
        runTest {
            for (outcome in listOf(Put.FAIL_APPLIED, Put.LOST_APPLIED)) {
                val context = analyse()
                val before = checkNotNull(pace(context).before).text
                calendar.failEveryAttempt(outcome)

                val result = assertIs<AcceptResult.Failure>(acceptPace(context))

                assertTrue("Restored calendar event ${LooseCalendar.EVENT_ID}" in result.message, "$outcome ${result.message}")
                assertEquals(before, calendar.event.description, "$outcome")
                assertEquals(before, calendar.sent.last().third, "$outcome")
                assertEquals(emptyList(), result.written, "$outcome")
                assertEquals(emptyList(), result.uncertain, "$outcome")
            }
        }

    @Test
    fun `T1 T16 a PUT that failed without landing leaves the event, still holding its text, unrestored`() =
        runTest {
            val context = analyse()
            calendar.failEveryAttempt(Put.FAIL_IGNORED)

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertTrue("still held the text before the edit" in result.message, result.message)
            assertTrue(calendar.sent.all { it.third != LooseCalendar.FAST_EASY }, "no restore PUT")
            assertEquals(emptyList(), result.written)
            assertEquals(emptyList(), result.uncertain)
        }

    @Test
    fun `T1 an event changed or linked to a plan before the restore is left as it is and listed as written`() =
        runTest {
            val changes: List<(LooseCalendar) -> Unit> =
                listOf({ it.event.description = "Changed by the athlete" }, { it.event.planFolderId = 7 })
            for (change in changes) {
                val context = analyse()
                calendar.failEveryAttempt(Put.FAIL_APPLIED)
                calendar.gets += { true }
                calendar.gets += {
                    change(it)
                    true
                }

                val result = assertIs<AcceptResult.Failure>(acceptPace(context))

                assertTrue("was changed in intervals.icu since this Accept wrote it" in result.message, result.message)
                assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${LooseCalendar.EVENT_ID}")), result.written)
                assertEquals(MAX_ATTEMPTS, calendar.sent.size, "no restore PUT")
            }
        }

    @Test
    fun `T1 a restore PUT that fails leaves the edit listed as written`() =
        runTest {
            val context = analyse()
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            calendar.puts += Put.REJECT

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertTrue("Restoring calendar event ${LooseCalendar.EVENT_ID} failed" in result.message, result.message)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${LooseCalendar.EVENT_ID}")), result.written)
            assertEquals(emptyList(), result.uncertain)
        }

    @Test
    fun `T1 a restore read that fails leaves the event uncertain, not restored`() =
        runTest {
            val context = analyse()
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            calendar.gets += { true }
            calendar.gets += { false }

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${LooseCalendar.EVENT_ID}")), result.uncertain)
            assertEquals(emptyList(), result.written)
            assertEquals(MAX_ATTEMPTS, calendar.sent.size)
        }

    @Test
    fun `T1 a read-back GET that fails leaves the written event listed and unverified`() =
        runTest {
            val context = analyse()
            calendar.gets += { true }
            calendar.gets += { false }

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertTrue("unverified" in result.message, result.message)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${LooseCalendar.EVENT_ID}")), result.written)
            assertEquals(1, calendar.sent.size)
        }

    @Test
    fun `T16 a read-back that does not hold the edit is not restored over what intervals icu holds`() =
        runTest {
            val context = analyse()
            calendar.puts += Put.IGNORED

            val result = assertIs<AcceptResult.Failure>(acceptPace(context))

            assertTrue("did not read back as written" in result.message, result.message)
            assertEquals(1, calendar.sent.size)
            assertEquals(emptyList(), result.written)
            assertEquals(emptyList(), result.uncertain)
        }

    @Test
    fun `T1 an Accept cancelled during its PUT restores the event before it ends`() =
        runTest {
            val context = analyse()
            val before = checkNotNull(pace(context).before).text
            calendar.releasePut = CompletableDeferred()

            val pending = async { acceptPace(context) }
            calendar.putStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(2, calendar.sent.size)
            assertEquals(before, calendar.event.description)
            assertTrue(OWNER !in session.writes.inFlight.value)
        }

    @Test
    fun `T13 beside the applied plan both are analysed, merged in display order, and Accept edits only the loose event`() =
        runTest {
            // The plan's Sunday long run is far past the recent longest run: the plan's own advisory.
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 20))
            val context = analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record()))

            assertEquals(PLAN_ID, context.folderId)
            assertEquals(true, context.calendar?.withPlan)
            assertTrue(context.suggestions.any { !it.calendarWorkout } && context.suggestions.any { it.calendarWorkout })
            assertEquals(context.suggestions.sortedWith(RulesEngine.displayOrder), context.suggestions)
            // Nothing about the plan's own workouts is a calendar suggestion.
            assertTrue(
                context.suggestions.filter { it.calendarWorkout }.all {
                    it.targetWorkoutId == null ||
                        it.targetWorkoutId == LooseCalendar.EVENT_ID
                },
            )

            assertIs<AcceptResult.Success>(acceptPace(context))
            assertEquals(listOf("PUT /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}"), writes())
        }

    @Test
    fun `T13 a folder picked that is not the applied plan is analysed alone, without the calendar workouts`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 12), otherFolder = OTHER_FOLDER)
            val context = analyse(fresh(plan), folderId = OTHER_FOLDER)

            assertEquals(OTHER_FOLDER, context.folderId)
            assertNull(context.calendar)
            assertTrue(context.suggestions.none { it.calendarWorkout })
        }

    @Test
    fun `T13 a week after the plan ends is held to the plan's effective ceiling, its stored peak with no override`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 12))
            val cal =
                fresh(plan).apply {
                    events.removeIf { it.id == LooseCalendar.EVENT_ID }
                    events += looseWeek(nextMonday.plusWeeks(1))
                }
            val context = analyse(cal, plans = mapOf("$PLAN_ID" to record().copy(peakCeiling = 30_000.0)))

            val trims = context.suggestions.filter { it.calendarWorkout && it.ruleId == RuleIds.rule(1) }
            assertTrue(trims.isNotEmpty())
            assertTrue(trims.all { "30.0 km ceiling" in it.reason }, trims.joinToString { it.reason })
        }

    @Test
    fun `LC-3 beside a generated plan a loose run is cut only by what it adds to the plan's own level, never by history`() =
        runTest {
            // A 52 km plan week at its stored level, 12 km above the 40 km the athlete's history walks to, and a 5 km loose run.
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 16))
            val cal = fresh(plan).apply { looseEasyMonday(this) }
            val context = analyse(cal, plans = mapOf("$PLAN_ID" to record(levelKm = 52)))

            val trim = context.suggestions.single { it.calendarWorkout && it.ruleId == RuleIds.rule(1) }
            assertEquals(listOf(LooseCalendar.EVENT_ID), trim.weekEdits.map { it.workoutId })
            assertTrue("has 57.0 km scheduled, 5.0 km over the 52.0 km your plan allows that week" in trim.reason, trim.reason)
            // The plan's own analysis passes its week.
            assertEquals(emptyList(), context.suggestions.filter { !it.calendarWorkout }.weekCards())
        }

    @Test
    fun `LC-3 a loose run beside a plan week below its level is not cut`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 16))
            val cal = fresh(plan).apply { looseEasyMonday(this) }
            val context = analyse(cal, plans = mapOf("$PLAN_ID" to record(levelKm = 58).copy(peakCeiling = 60_000.0)))

            assertTrue(
                context.suggestions.none { it.calendarWorkout && it.ruleId == RuleIds.rule(1) },
                "${context.suggestions.map { it.reason }}",
            )
        }

    @Test
    fun `RR-4 beside an external plan each week is held to its ceiling or its walked rise, whichever is lower`() =
        runTest {
            // A 42 km external plan week; the athlete's history of 40 km walks to a rise of 40 km plus 5 one-mile steps.
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 6))
            val external = record().copy(origin = PlanOrigin.EXTERNAL)

            val capped =
                analyse(
                    fresh(plan).apply { looseEasyMonday(this) },
                    plans =
                        mapOf(
                            "$PLAN_ID" to external.copy(peakCeiling = 45_000.0),
                        ),
                )
            val risen =
                analyse(
                    fresh(plan).apply {
                        looseEasyMonday(this)
                        event.description = "- Easy 8km $easyBand Pace"
                    },
                    plans = mapOf("$PLAN_ID" to external.copy(peakCeiling = 60_000.0)),
                )

            val ceilingTrim = capped.suggestions.single { it.calendarWorkout && it.ruleId == RuleIds.rule(1) }
            val riseTrim = risen.suggestions.single { it.calendarWorkout && it.ruleId == RuleIds.rule(1) }
            assertTrue("2.0 km over the 45.0 km your plan allows that week" in ceilingTrim.reason, ceilingTrim.reason)
            assertTrue("2.0 km over the 48.0 km your plan allows that week" in riseTrim.reason, riseTrim.reason)
        }

    @Test
    fun `RR-4 beside a Post-race plan, which rule 1 holds to nothing, a week is held to its own planned volume`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, planWeek(longKm = 6))
            val postRace = record().copy(planType = PlanType.POST_RACE.name, peakCeiling = 90_000.0)

            val context = analyse(fresh(plan).apply { looseEasyMonday(this) }, plans = mapOf("$PLAN_ID" to postRace))

            val trim = context.suggestions.single { it.calendarWorkout && it.ruleId == RuleIds.rule(1) }
            assertTrue("5.0 km over the 42.0 km your plan allows that week" in trim.reason, trim.reason)
        }

    /** [cal]'s loose run moved to Monday as 5 km of easy running at the athlete's own easy band. */
    private fun looseEasyMonday(cal: LooseCalendar) {
        cal.event.date = nextMonday
        cal.event.description = "- Easy 5km ${cal.easyBand} Pace"
    }

    /** A 52 km plan week from [nextMonday] (36 km and a [longKm] km Sunday long run), labelled as the app writes plans. */
    private fun planWeek(longKm: Int): List<Triple<Int, String, String>> {
        val e = "5:44/km-6:22/km"
        return listOf(
            Triple(1, "Easy 10 km", "- easy 10km $e Pace"),
            Triple(2, "Threshold", "- warm up 2km $e Pace\n- T 6km 4:40/km-4:48/km Pace\n- cool down 2km $e Pace"),
            Triple(3, "Easy 8 km", "- easy 8km $e Pace"),
            Triple(5, "Easy 8 km", "- easy 8km $e Pace"),
            Triple(6, "Long run", "- long ${longKm}km $e Pace"),
        )
    }

    /** Five loose easy runs, 40 km in all, in the week from [monday]. */
    private fun looseWeek(monday: LocalDate): List<LooseCalendar.Event> =
        listOf(1 to 8, 2 to 8, 3 to 8, 5 to 8, 6 to 8).mapIndexed { i, (day, km) ->
            LooseCalendar.Event(LOOSE_BASE + i, monday.plusDays(day.toLong()), "Easy Run", "- Easy ${km}km 5:44/km-6:22/km Pace")
        }

    private fun record(levelKm: Int? = null) =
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
            levels = levelKm?.let { WeekLevelsRecord(it * 1000.0, listOf(it * 1000.0)) },
        )

    private companion object {
        const val OWNER = "i700001"
        const val OTHER_ID = 9101L
        const val PLAN_ID = 7L
        const val OTHER_FOLDER = 8L
        const val LOOSE_BASE = 9300L
        const val MAX_ATTEMPTS = IntervalsClient.MAX_ATTEMPTS
    }

    /** A device with no display choices saved. */
    private object NoDisplayChosen : DisplayStore {
        override val place = "here"

        override fun load() = SavedDisplay()

        override suspend fun save(
            units: Units?,
            theme: ThemeMode,
            formDisplay: com.runningcoach.ui.FormDisplay,
        ) = Unit
    }
}
