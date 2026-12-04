package com.runningcoach.ui

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessNote
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.GeneratorTestbed.Companion.event
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The plan builder's defaults, asserted on the holder: the run pattern from intervals.icu weekday availability (SPEC
 * AC 54–60), the race distance's default order with the calendar race and the remembered choice (AC 149–152, 162–166),
 * the readiness note (AC 161) and loads finishing after an edit (AC 190).
 */
class GeneratorDefaultsTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    /** A profile whose weekdays ([day_of_week] ISO numbers) are as [days] says, each `availability` or `availability:cap`. */
    private fun profile(vararg days: Pair<DayOfWeek, String>): String =
        days.joinToString(",", """{"id":"$OWNER","training_availability":[""", "]}") { (day, value) ->
            val (availability, cap) = value.split(":").let { it[0] to it.getOrNull(1) }
            """{"day_of_week":${day.value},"training_availability":"$availability"""" + (
                cap?.let {
                    ""","max_training_time":$it"""
                } ?: ""
            ) +
                "}"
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
            assertEquals(GeneratorHolder.AVAILABILITY_HELP, state.prefillHelp[Prefill.RUN_PATTERN])
            assertEquals("Limited ≤ 45 min", state.limitedLabel(THURSDAY))
            assertNull(state.limitedLabel(MONDAY))
            bed.fillRace(holder)
            holder.previewNow().join()
            assertEquals(mapOf(THURSDAY to LIMIT_SEC), assertNotNull(holder.state.value.preview).spec.limitedWeekdays)
            session.close()
        }

    @Test
    fun `AC 55 and 56 runs are capped at the available days, and with none available the runs error shows`() =
        runTest {
            val thursdayOn = DayOfWeek.entries.drop(3).toSet()
            bed.athlete(OWNER, profile = profile(*thursdayOn.map { it to "UNAVAILABLE" }.toTypedArray()))
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val capped = holder.state.value
            assertEquals(listOf(3, thursdayOn, DayOfWeek.WEDNESDAY), listOf(capped.runsPerWeek, capped.unavailableDays, capped.longRunDay))
            session.close()

            // A testbed of its own, so the fake serves this profile and no preferences are shared.
            val closed = GeneratorTestbed(dir.resolve("closed"))
            closed.athlete(OWNER, profile = profile(*DayOfWeek.entries.map { it to "UNAVAILABLE" }.toTypedArray()))
            val (closedSession, closedHolder) = closed.holder(this)
            closedHolder.load().join()
            closed.fillRace(closedHolder)
            closedHolder.previewNow().join()
            val state = closedHolder.state.value
            assertEquals(DayOfWeek.entries.toSet(), state.unavailableDays)
            assertEquals(SUNDAY, state.longRunDay, "kept as it was")
            assertNotNull(state.fieldErrors[PlanRequestValidator.FIELD_RUNS_PER_WEEK])
            closedSession.close()
        }

    @Test
    fun `AC 57 a missing profile or an all-normal week keeps the recent run pattern`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val recent = holder.state.value
            assertEquals(GeneratorHolder.RUN_PATTERN_HELP, recent.prefillHelp[Prefill.RUN_PATTERN])
            assertEquals(emptyMap(), recent.limitedWeekdays)
            assertEquals(THURSDAY, recent.longRunDay)
            session.close()

            val normal = GeneratorTestbed(dir.resolve("normal"))
            normal.athlete(OWNER, profile = profile(TUESDAY to "NORMAL"))
            val (normalSession, normalHolder) = normal.holder(this)
            normalHolder.load().join()
            assertEquals(
                listOf(recent.runsPerWeek, recent.unavailableDays, recent.longRunDay, GeneratorHolder.RUN_PATTERN_HELP),
                normalHolder.state.value.let {
                    listOf(
                        it.runsPerWeek,
                        it.unavailableDays,
                        it.longRunDay,
                        it.prefillHelp[Prefill.RUN_PATTERN],
                    )
                },
            )
            normalSession.close()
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
            assertNull(holder.state.value.prefillHelp[Prefill.RUN_PATTERN])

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
    fun `AC 149 to 152 with no calendar race or choice the suggestion applies, and a RACE_A sets distance, date and name`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val suggested = holder.state.value
            assertEquals(FIVE_K_M, suggested.raceDistanceM, "20 mi a week with a 5 mi long run")
            assertNull(suggested.prefillHelp[Prefill.RACE_DISTANCE])
            assertNull(suggested.raceDate)
            session.close()

            val withRace = GeneratorTestbed(dir.resolve("withRace"))
            withRace.athlete(OWNER, events = "[${race(CALENDAR_ID, bed.raceDate, "City 10K", TEN_K_M)}]")
            val (calendar, calendarHolder) = withRace.holder(this)
            calendarHolder.load().join()
            val state = calendarHolder.state.value
            assertEquals(listOf(TEN_K_M, bed.raceDate, "City 10K"), listOf(state.raceDistanceM, state.raceDate, state.name))
            assertEquals(
                List(3) { GeneratorHolder.CALENDAR_HELP },
                listOf(state.prefillHelp[Prefill.RACE_DISTANCE], state.prefillHelp[Prefill.RACE_DATE], state.prefillHelp[Prefill.NAME]),
            )
            calendar.close()
        }

    @Test
    fun `AC 163 the remembered 10K wins over a half suggestion while the calendar race is the one it was chosen under`() =
        runTest {
            bed.store.save(
                AppPreferences(
                    athletes =
                        mapOf(
                            OWNER to AthleteSettings(raceDistanceChoice = RaceDistanceChoiceRecord(TEN_K_M, CALENDAR_ID)),
                        ),
                ),
            )
            bed.athlete(
                OWNER,
                weeklyRuns = 5,
                longRunMiles = HALF_LONG_MILES,
                events = "[${race(CALENDAR_ID, bed.raceDate, "Spring race", null)}]",
            )
            val (session, holder) = bed.holder(this)

            holder.load().join()

            assertEquals(TEN_K_M, holder.state.value.raceDistanceM)
            assertEquals(bed.raceDate, holder.state.value.raceDate, "the date still comes from the calendar")
            session.close()
            // The same athlete with no choice is suggested the half.
            bed.store.save(AppPreferences())
            val (fresh, freshHolder) = bed.holder(this)
            freshHolder.load().join()
            assertEquals(HALF_MARATHON_M, freshHolder.state.value.raceDistanceM)
            fresh.close()
        }

    @Test
    fun `AC 164 a new RACE_A with a half's distance replaces the remembered 10K, with its date and the calendar help`() =
        runTest {
            bed.store.save(
                AppPreferences(
                    athletes =
                        mapOf(
                            OWNER to AthleteSettings(raceDistanceChoice = RaceDistanceChoiceRecord(TEN_K_M, CALENDAR_ID)),
                        ),
                ),
            )
            val newRace = bed.raceDate.plusWeeks(2)
            bed.athlete(OWNER, events = "[${race(NEW_CALENDAR_ID, newRace, "Harbour half", HALF_MARATHON_M)}]")
            val (session, holder) = bed.holder(this)

            holder.load().join()

            val state = holder.state.value
            assertEquals(listOf(HALF_MARATHON_M, newRace), listOf(state.raceDistanceM, state.raceDate))
            assertEquals(GeneratorHolder.CALENDAR_HELP, state.prefillHelp[Prefill.RACE_DISTANCE])
            session.close()
        }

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
            val held = bed.holdEvents(OWNER, half)
            bed.athlete(OWNER, events = half)
            // The third read finds a race no pick was made under.
            val newRace = race(NEW_CALENDAR_ID, bed.raceDate.plusWeeks(2), "Lake half", HALF_MARATHON_M)
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[$newRace]")
            val (session, holder) = bed.holder(this)

            val loaded = holder.loadAround(held) { holder.setRaceDistance(TEN_K_M) }
            // The load stores the pick in the background once it knows the race.
            testScheduler.runCurrent()

            assertEquals(TEN_K_M to null, loaded.raceDistanceM to loaded.prefillHelp[Prefill.RACE_DISTANCE])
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
            assertEquals(TEN_K_M to null, laterHolder.state.value.let { it.raceDistanceM to it.prefillHelp[Prefill.RACE_DISTANCE] })
            later.close()
            // A new race re-suggests (AC 164).
            val (next, nextHolder) = bed.holder(this)
            nextHolder.load().join()
            assertEquals(
                HALF_MARATHON_M to GeneratorHolder.CALENDAR_HELP,
                nextHolder.state.value.let { it.raceDistanceM to it.prefillHelp[Prefill.RACE_DISTANCE] },
            )
            next.close()
            session.close()
        }

    @Test
    fun `AC 190 a load finishing after the user picks 10K keeps 10K, though it carries a calendar half`() =
        runTest {
            bed.athlete(OWNER, events = "[${race(CALENDAR_ID, bed.raceDate, "Harbour half", HALF_MARATHON_M)}]")
            val (session, holder) = bed.holder(this)

            val load = holder.load()
            holder.setRaceDistance(TEN_K_M)
            load.join()

            assertEquals(TEN_K_M, holder.state.value.raceDistanceM)
            assertNull(holder.state.value.prefillHelp[Prefill.RACE_DISTANCE])
            assertEquals(bed.raceDate, holder.state.value.raceDate, "the untouched date still comes from the calendar")
            session.close()
        }

    @Test
    fun `AC 161 the readiness note shows for an unready marathon while the preview builds and Create stays enabled`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            bed.fillRace(holder, MARATHON_M)
            holder.previewNow().join()

            val state = holder.state.value
            val note = assertNotNull(state.readinessNote)
            assertEquals(MARATHON_M, note.distanceM)
            assertIs<PlanValidation.Ok>(state.validation)
            assertNotNull(state.preview)
            assertTrue(state.canWrite)
            assertEquals(emptyMap(), state.fieldErrors)
            // A 5K needs no more than the athlete has: no note; and none for a plan without a race.
            holder.setRaceDistance(FIVE_K_M)
            assertNull(holder.state.value.readinessNote)
            holder.setRaceDistance(MARATHON_M)
            holder.setPlanType(PlanType.BASE)
            assertNull(holder.state.value.readinessNote)
            session.close()
        }

    @Test
    fun `AC 160 the note's figures read in the display unit, one decimal for the athlete and whole thresholds`() {
        val signals = ReadinessSignals(15 * METERS_PER_MILE, 6 * METERS_PER_MILE, 4, null, RaceReadiness.HISTORY_WEEKS)
        val note: ReadinessNote = assertNotNull(RaceReadiness.note(MARATHON_M, signals, MethodId.DANIELS, AC_160_START, AC_160_RACE))
        val units = Units.MILES

        val message = note.message(units::readinessValue, units::readinessThreshold) { distanceLabel(it, units).lowercase() }

        listOf(
            "6.0 mi",
            "15.0 mi",
            "25 mi",
            "11 mi",
            "12 weeks",
            "5k",
            "8 Aug 2027",
        ).forEach { assertTrue(it in message, "'$it' in '$message'") }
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
            holder.previewNow().join()
            assertIs<PlanGoal.Base>(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.goal)
            session.close()
        }

    private companion object {
        const val LIMIT_SEC = 2700
        const val RECENT_RUNS = 4
        const val CALENDAR_ID = 101L
        const val NEW_CALENDAR_ID = 202L
        const val HALF_LONG_MILES = 9.0
        val AC_160_START: LocalDate = LocalDate.of(2027, 3, 8)
        val AC_160_RACE: LocalDate = LocalDate.of(2027, 5, 30)
    }
}
