package com.runningcoach.ui

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.ReadinessSignal
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.testing.respondJson
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_LONG_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.event
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.DayOfWeek.MONDAY
import kotlinx.datetime.DayOfWeek.SUNDAY
import kotlinx.datetime.DayOfWeek.THURSDAY
import kotlinx.datetime.DayOfWeek.TUESDAY
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The plan builder's defaults as the holder wires them ([GeneratorDefaults] derives them; GeneratorDefaultsTest checks
 * that): the weekday availability reaching the preview (SPEC AC 54–60), the remembered race distance stored for the right
 * athlete and race (AC 162), the readiness note beside a building preview (AC 161), and loads that finish after an edit,
 * for every prefilled field (AC 189, 190).
 */
class GeneratorPrefillTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    /** A profile whose weekdays ([day_of_week] ISO numbers) are as [days] says, each `availability` or `availability:cap`. */
    private fun profile(vararg days: Pair<DayOfWeek, String>): String =
        days.joinToString(",", """{"id":"$OWNER","training_availability":[""", "]}") { (day, value) ->
            val (availability, cap) = value.split(":").let { it[0] to it.getOrNull(1) }
            """{"day_of_week":${day.isoDayNumber},"training_availability":"$availability"""" + (
                cap?.let {
                    ""","max_training_time":$it"""
                } ?: ""
            ) +
                "}"
        }

    private fun race(
        id: Long,
        date: LocalDate,
        name: String,
        distanceM: Double?,
    ) = event(id, "RACE_A", date, name = name, extra = ""","type":"Run"""" + (distanceM?.let { ""","distance":$it""" } ?: ""))

    @Test
    fun `projected fitness and fatigue prefill for the plan start and manual edits win`() =
        runTest {
            bed.athlete(OWNER)
            val firstTarget = bed.start.minusDays(1)
            val nextStart = bed.start.plusDays(7)
            val nextTarget = nextStart.minusDays(1)
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/wellness",
                body =
                    """
                    [{"id":"${bed.today}","ctl":44.0,"atl":50.0},
                     {"id":"$firstTarget","ctl":47.5,"atl":54.5},
                     {"id":"$nextTarget","ctl":49.5,"atl":57.5}]
                    """.trimIndent(),
            )
            val (session, holder) = bed.holder(this)

            holder.load().join()
            val initial = holder.state.value
            assertEquals(47.5, initial.startingFitnessValue)
            assertEquals(54.5, initial.startingFatigueValue)
            assertEquals(firstTarget.toKotlinLocalDate(), initial.startingFitnessDate)
            assertEquals(com.runningcoach.domain.FitnessStartSource.PROJECTED, initial.startingFitnessSource)
            assertEquals(com.runningcoach.domain.FitnessStartSource.PROJECTED, initial.startingFatigueSource)

            holder.setStartDate(nextStart.toKotlinLocalDate())
            assertEquals(49.5, holder.state.value.startingFitnessValue)
            assertEquals(57.5, holder.state.value.startingFatigueValue)
            holder.setStartingFitness("72.5")
            assertEquals(72.5, holder.state.value.startingFitnessValue)
            assertNull(holder.state.value.startingFitnessSource)
            assertEquals(57.5, holder.state.value.startingFatigueValue)

            holder.load().join()
            assertEquals(72.5, holder.state.value.startingFitnessValue, "the manual Fitness value survives reload")
            assertEquals(57.5, holder.state.value.startingFatigueValue, "the untouched Fatigue default refreshes")
            session.close()
        }

    @Test
    fun `AC 54 to 56 a Tuesday off and a Thursday limited to 45 min set the days, keep the runs and move the long run`() =
        runTest {
            // Recent runs: Monday to Thursday, the long run on Thursday.
            bed.athlete(OWNER, profile = profile(TUESDAY to "UNAVAILABLE", THURSDAY to "LIMITED:$LIMIT_SEC"))
            val (session, holder) = bed.holder(this)

            holder.load().join()

            val state = holder.state.value
            assertEquals(setOf(TUESDAY), state.unavailableDays)
            assertEquals(mapOf(THURSDAY to LIMIT_SEC), state.limitedWeekdays)
            assertEquals(RECENT_RUNS, state.runsPerWeek)
            assertEquals(SUNDAY, state.longRunDay, "the recent long-run day is limited, so the last open weekday")
            assertTrue(Prefill.RUN_PATTERN in state.prefilled)
            assertEquals("Limited ≤ 45 min", state.limitedLabel(THURSDAY))
            assertNull(state.limitedLabel(MONDAY))
            bed.fillRace(holder)
            waitForPreview()
            assertEquals(
                mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to LIMIT_SEC),
                assertNotNull(holder.state.value.preview).spec.limitedWeekdays,
            )
            session.close()
        }

    @Test
    fun `AC 56 with no weekday available the long-run day is kept and the runs error shows`() =
        runTest {
            bed.athlete(OWNER, profile = profile(*DayOfWeek.entries.map { it to "UNAVAILABLE" }.toTypedArray()))
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()
            val state = holder.state.value
            assertEquals(DayOfWeek.entries.toSet(), state.unavailableDays)
            assertEquals(SUNDAY, state.longRunDay, "kept as it was")
            assertNotNull(state.fieldErrors[PlanRequestValidator.FIELD_RUNS_PER_WEEK])
            // Prefilled and untouched, the run pattern shows its errors at once, with no field left and no Create pressed.
            val runPattern = setOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK, PlanRequestValidator.FIELD_LONG_RUN_DAY)
            assertTrue(runPattern.none { it in state.formErrors.left } && !state.formErrors.submitted)
            assertEquals(state.fieldErrors.filterKeys { it in runPattern }, state.shownErrors.filterKeys { it in runPattern })
            assertNotNull(state.shownErrors[PlanRequestValidator.FIELD_RUNS_PER_WEEK])
            session.close()
        }

    @Test
    fun `AC 59 and 60 edits win over availability, clearing a limit, and reloads apply neither source`() =
        runTest {
            bed.athlete(OWNER, profile = profile(TUESDAY to "UNAVAILABLE", THURSDAY to "LIMITED"))
            val (session, holder) = bed.holder(this)
            holder.load().join()
            assertEquals("Limited", holder.state.value.limitedLabel(THURSDAY))

            holder.toggleUnavailableDay(THURSDAY)
            assertTrue(THURSDAY in holder.state.value.unavailableDays)
            assertEquals(emptyMap(), holder.state.value.limitedWeekdays)
            holder.toggleUnavailableDay(THURSDAY)
            assertTrue(THURSDAY !in holder.state.value.unavailableDays)
            assertNull(holder.state.value.limitedLabel(THURSDAY))
            assertFalse(Prefill.RUN_PATTERN in holder.state.value.prefilled)

            holder.load().join()
            assertEquals(setOf(TUESDAY), holder.state.value.unavailableDays)
            assertEquals(emptyMap(), holder.state.value.limitedWeekdays, "no source applies after an edit")
            session.close()

            val (other, otherHolder) = bed.holder(this)
            otherHolder.load().join()
            otherHolder.setLongRunDay(THURSDAY)
            assertEquals(THURSDAY to emptyMap<DayOfWeek, Int?>(), otherHolder.state.value.let { it.longRunDay to it.limitedWeekdays })
            other.close()
        }

    private fun race(
        id: Long,
        date: LocalDate,
        name: String,
        distanceM: Double?,
        category: String = "RACE_A",
    ) = event(id, category, date, name = name, extra = ""","type":"Run"""" + (distanceM?.let { ""","distance":$it""" } ?: ""))

    @Test
    fun `AC 162 a picked distance is stored with the calendar race's id for that athlete only, and wins on later loads`() =
        runTest {
            bed.athlete(OWNER, events = "[${race(CALENDAR_ID, bed.raceDate, "City 10K", TEN_K_M)}]")
            bed.athlete(COACHED)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            // The same distance as the calendar's is still a choice (SPEC Edge Cases).
            holder.setRaceDistance(TEN_K_M).join()

            val prefs = bed.store.load()
            assertEquals(RaceDistanceChoiceRecord(TEN_K_M, CALENDAR_ID), prefs.settings(OWNER).raceDistanceChoice)
            assertNull(prefs.settings(COACHED).raceDistanceChoice)
            holder.setRaceDistance(MARATHON_M).join()
            val (later, laterHolder) = bed.holder(this)
            laterHolder.load().join()
            assertEquals(MARATHON_M, laterHolder.state.value.raceDistanceM)
            later.close()
            session.close()
        }

    @Test
    fun `AC 162 a distance picked while the first load reads the calendar is remembered under the race that load finds`() =
        runTest {
            val half = "[${race(CALENDAR_ID, bed.raceDate, "Harbour half", HALF_MARATHON_M)}]"
            val held = GeneratorTestbed.HeldRead()
            bed.athlete(OWNER, skipEvents = true)
            // The third read finds a race no pick was made under.
            val newRace = race(NEW_CALENDAR_ID, bed.raceDate.plusWeeks(2), "Lake half", HALF_MARATHON_M)
            var ordinaryReads = 0
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                if (request.url.parameters["category"] != null) {
                    respondJson("[]")
                } else {
                    when (ordinaryReads++) {
                        0 -> {
                            held.reading.complete(Unit)
                            held.release.await()
                            respondJson(half)
                        }
                        1 -> respondJson(half)
                        else -> respondJson("[$newRace]")
                    }
                }
            }
            val (session, holder) = bed.holder(this)

            val loaded = holder.loadAround(held) { holder.setRaceDistance(TEN_K_M) }
            // The load stores the pick in the background once it knows the race.
            testScheduler.runCurrent()

            assertEquals(
                TEN_K_M to false,
                loaded.raceDistanceM to (Prefill.RACE_DISTANCE in loaded.prefilled),
                "The pending choice was replaced by a calendar response: ${bed.server.requests}",
            )
            assertEquals(
                RaceDistanceChoiceRecord(TEN_K_M, CALENDAR_ID),
                bed.store
                    .load()
                    .settings(OWNER)
                    .raceDistanceChoice,
            )
            // The next session, the same race upcoming: the remembered 10K wins (AC 163).
            val (later, laterHolder) = bed.holder(this)
            laterHolder.load().join()
            assertEquals(TEN_K_M to false, laterHolder.state.value.let { it.raceDistanceM to (Prefill.RACE_DISTANCE in it.prefilled) })
            later.close()
            // A new race re-suggests (AC 164).
            val (next, nextHolder) = bed.holder(this)
            nextHolder.load().join()
            assertEquals(
                HALF_MARATHON_M to true,
                nextHolder.state.value.let { it.raceDistanceM to (Prefill.RACE_DISTANCE in it.prefilled) },
            )
            next.close()
            session.close()
        }

    @Test
    fun `AC 161 the readiness note shows for an unready marathon while the preview builds and Create stays enabled`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            bed.fillRace(holder, MARATHON_M)
            waitForPreview()

            val state = holder.state.value
            val note = assertNotNull(state.readinessNote)
            assertEquals(MARATHON_M, note.distanceM)
            assertIs<PlanValidation.Ok>(state.validation)
            assertNotNull(state.preview)
            assertTrue(state.canWrite)
            assertEquals(emptyMap(), state.fieldErrors)
            assertNotNull(note.completion.instead, "20 mi weeks are short of a marathon in 12 weeks")
            // A 5K fits the weeks: the completion check passes; and no note for a plan without a race.
            holder.setRaceDistance(FIVE_K_M)
            assertNull(assertNotNull(holder.state.value.readinessNote).completion.instead)
            holder.setRaceDistance(MARATHON_M)
            holder.setPlanType(PlanType.BASE)
            assertNull(holder.state.value.readinessNote)
            session.close()
        }

    @Test
    fun `below a distance's tier no goal prefills and the performance line waits for a typed one, completion short or not`() =
        runTest {
            // 20 mi weeks and a 5 mi long run, with a 5K race to predict the goal from.
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            bed.fillRace(holder, MARATHON_M)
            val untyped = holder.state.value
            assertEquals("" to false, untyped.goalTime to (Prefill.GOAL in untyped.prefilled), "under the marathon's tier")
            val note = assertNotNull(untyped.readinessNote)
            assertNotNull(note.completion.instead, "20 mi weeks are short of a marathon in 12 weeks")
            assertNull(note.performance)

            holder.setGoalTime(TYPED_GOAL)
            val typed = assertNotNull(assertNotNull(holder.state.value.readinessNote).performance, "the goal typed")
            assertEquals(listOf(ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN), typed.failures.map { it.signal })
            holder.setGoalTime("")
            assertNull(assertNotNull(holder.state.value.readinessNote).performance, "the goal cleared")
            // A Daniels 5K has no tier: its goal is predicted, and with completion good the performance line shows.
            holder.setRaceDistance(FIVE_K_M)
            assertEquals(emptyList(), assertNotNull(assertNotNull(holder.state.value.readinessNote).performance).failures)
            session.close()
        }

    @Test
    fun `user feedback 2026-12-05 at 6 mi a week a 10K gets no goal and no performance warning until a goal is typed`() =
        runTest {
            bed.athlete(OWNER, weeklyRuns = 3, runMiles = 2.0)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            holder.setRaceDistance(FIVE_K_M)
            assertTrue(Prefill.GOAL in holder.state.value.prefilled, "a Daniels 5K has no tier, so its goal is predicted")

            bed.fillRace(holder, TEN_K_M)
            val untyped = holder.state.value
            assertEquals("" to false, untyped.goalTime to (Prefill.GOAL in untyped.prefilled), "the distance changed")
            val note = assertNotNull(untyped.readinessNote)
            assertNull(note.completion.instead, "a 10K's finishing plan fits the weeks")
            assertNull(note.performance, "no performance warning")

            holder.setRaceDistance(FIVE_K_M)
            assertTrue(Prefill.GOAL in holder.state.value.prefilled)
            holder.setMethod(MethodId.SINGLES)
            assertEquals("" to false, holder.state.value.let { it.goalTime to (Prefill.GOAL in it.prefilled) }, "Singles' 4 h a week")

            holder.setRaceDistance(TEN_K_M)
            holder.setMethod(MethodId.DANIELS)
            holder.setGoalTime(TYPED_GOAL)
            val warned = assertNotNull(assertNotNull(holder.state.value.readinessNote).performance, "a typed goal")
            assertEquals(listOf(ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN), warned.failures.map { it.signal })
            session.close()
        }

    @Test
    fun `before a race date is set the base advice shows for a typed goal, and the dated note replaces it once one is`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            holder.setRaceDistance(MARATHON_M)
            assertNull(holder.state.value.readinessBaseNote, "no goal typed")
            holder.setGoalTime(TYPED_GOAL)
            val undated = holder.state.value
            assertNull(undated.raceDate)
            assertNull(undated.readinessNote)
            assertEquals(
                listOf(ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN),
                assertNotNull(undated.readinessBaseNote).failures.map { it.signal },
            )
            holder.setRaceDate(bed.raceDate.toKotlinLocalDate())
            assertNull(holder.state.value.readinessBaseNote)
            assertNotNull(holder.state.value.readinessNote)
            session.close()
        }

    @Test
    fun `AC 166 a Post-race run defaults to 5K, never the suggestion, and Base and Maintenance carry no race distance`() =
        runTest {
            bed.athlete(OWNER, weeklyRuns = 5, longRunMiles = HALF_LONG_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            assertEquals(HALF_MARATHON_M, holder.state.value.raceDistanceM)
            assertEquals(FIVE_K_M, holder.state.value.postRaceDistanceM)

            holder.setName("Base")
            holder.setPlanType(PlanType.BASE)
            waitForPreview()
            assertIs<PlanGoal.Base>(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.goal)
            session.close()
        }

    /** Each prefilled field's value as the form holds it (SPEC AC 189). */
    private val fieldOf: Map<Prefill, (GeneratorState) -> Any?> =
        mapOf(
            Prefill.RUN_PATTERN to { listOf(it.runsPerWeek, it.unavailableDays, it.limitedWeekdays, it.longRunDay) },
            Prefill.PLAN_TYPE to { it.planType },
            Prefill.DOWN_WEEKS to { it.downWeekEvery },
            Prefill.RACE_DISTANCE to { it.raceDistanceM },
            Prefill.RACE_DATE to { it.raceDate },
            Prefill.NAME to { it.name },
            Prefill.GOAL to { it.goalTime },
            Prefill.STARTING_FITNESS to { it.startingFitness },
            Prefill.STARTING_FATIGUE to { it.startingFatigue },
        )

    /** The user's edit of [field], and the value it leaves on the form as it is before any load. */
    private fun edit(
        field: Prefill,
        holder: GeneratorHolder,
    ): Any? =
        when (field) {
            Prefill.RUN_PATTERN -> holder.toggleUnavailableDay(MONDAY).let { listOf(5, setOf(MONDAY), emptyMap<DayOfWeek, Int?>(), SUNDAY) }
            // Race picked by hand, as it already is: only the touched mark keeps the offer away.
            Prefill.PLAN_TYPE -> holder.setPlanType(PlanType.RACE).let { PlanType.RACE }
            Prefill.DOWN_WEEKS -> holder.setDownWeeks(PICKED_DOWN).let { PICKED_DOWN }
            Prefill.RACE_DISTANCE -> holder.setRaceDistance(TEN_K_M).let { TEN_K_M }
            Prefill.RACE_DATE ->
                bed.raceDate
                    .plusWeeks(1)
                    .toKotlinLocalDate()
                    .also(holder::setRaceDate)
            Prefill.NAME -> holder.setName("").let { "" }
            Prefill.GOAL -> holder.setGoalTime(TYPED_GOAL).let { TYPED_GOAL }
            Prefill.STARTING_FITNESS -> holder.setStartingFitness("72.5").let { "72.5" }
            Prefill.STARTING_FATIGUE -> holder.setStartingFatigue("81.5").let { "81.5" }
        }

    /**
     * The form a load leaves in [testbed], from every prefill source: a profile with Tuesday off and Thursday limited, a
     * calendar half and, for the plan type, the applied Race plan's race 6 days ago (SPEC AC 129). With [edited], [field]
     * is edited while the load reads the calendar, after it read the preferences and runs. The method then switches to
     * Singles, which an untouched Down weeks select follows (AC 85). Returns the form and the edit's value.
     */
    private suspend fun TestScope.loaded(
        testbed: GeneratorTestbed,
        field: Prefill,
        edited: Boolean,
    ): Pair<GeneratorState, Any?> {
        val calendar = "[${race(CALENDAR_ID, testbed.raceDate, "Harbour half", HALF_MARATHON_M)}]"
        val applied = APPLIED_ID.takeIf { field == Prefill.PLAN_TYPE }
        if (applied != null) {
            val race =
                PlanRecord(
                    applied,
                    OWNER,
                    OWNER,
                    MethodId.DANIELS.name,
                    raceDate = "${testbed.today.minusDays(6)}",
                    raceDistanceMeters = TEN_K_M,
                )
            testbed.store.save(AppPreferences(plans = mapOf("$applied" to race)))
        }
        val held = testbed.holdEvents(OWNER, calendar)
        testbed.athlete(
            OWNER,
            runMiles = TIER_RUN_MILES,
            longRunMiles = TIER_LONG_RUN_MILES,
            events = calendar,
            profile = profile(TUESDAY to "UNAVAILABLE", THURSDAY to "LIMITED:$LIMIT_SEC"),
            appliedPlanId = applied,
        )
        val (session, holder) = testbed.holder(this)
        var value: Any? = null
        holder.loadAround(held) { if (edited) value = edit(field, holder) }
        holder.setMethod(MethodId.SINGLES)
        return (holder.state.value to value).also { session.close() }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Prefill::class)
    fun `AC 189 and 190 a field edited while a load reads the calendar keeps the edit, and every other field takes the prefill`(
        field: Prefill,
    ) = runTest {
        val (prefilled, _) = loaded(GeneratorTestbed(dir.resolve("prefilled")), field, edited = false)
        val (edited, value) = loaded(GeneratorTestbed(dir.resolve("edited")), field, edited = true)

        val shown = fieldOf.getValue(field)
        assertEquals(value, shown(edited), "the edit")
        assertTrue(shown(prefilled) != value, "the load would have prefilled ${shown(prefilled)}")
        assertFalse(field in edited.prefilled)
        for (other in Prefill.entries - field) {
            if (other == Prefill.GOAL && field in GOAL_INPUTS) {
                // The goal for the edited plan type, distance or date is still a prediction.
                assertTrue(other in edited.prefilled, "$other")
            } else {
                assertEquals(fieldOf.getValue(other)(prefilled), fieldOf.getValue(other)(edited), "$other")
                assertEquals(other in prefilled.prefilled, other in edited.prefilled, "$other prefilled")
            }
        }
    }

    private companion object {
        const val LIMIT_SEC = 2700
        const val RECENT_RUNS = 4
        const val CALENDAR_ID = 101L
        const val NEW_CALENDAR_ID = 202L
        const val HALF_LONG_MILES = 9.0
        const val APPLIED_ID = 700L
        const val PICKED_DOWN = 5
        const val TYPED_GOAL = "45:00"

        /** The prefilled fields the goal is predicted from. */
        val GOAL_INPUTS = setOf(Prefill.PLAN_TYPE, Prefill.RACE_DISTANCE, Prefill.RACE_DATE)
    }
}
