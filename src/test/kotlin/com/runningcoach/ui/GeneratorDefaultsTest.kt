package com.runningcoach.ui

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PostRace
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessNote
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.RunPattern
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.DayOfWeek.MONDAY
import kotlinx.datetime.DayOfWeek.SUNDAY
import kotlinx.datetime.DayOfWeek.THURSDAY
import kotlinx.datetime.DayOfWeek.TUESDAY
import kotlinx.datetime.DayOfWeek.WEDNESDAY
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The plan builder's defaults as [GeneratorDefaults] derives them from a load's inputs, with no I/O: the run pattern
 * from weekday availability or recent runs (SPEC AC 54–60), the race distance's default order with the calendar race
 * and the remembered choice (AC 149–152, 162–166), the plan-type offers after a race and a recovery (AC 129, 130), the
 * untouched rule (AC 189), V_race (AC 127) and the readiness note's figures (AC 160).
 */
class GeneratorDefaultsTest {
    private val today = PlanFixtures.TODAY
    private val start = PlanRequestValidator.defaultStartDate(today)

    /** The recent runs: four a week, Monday to Thursday, the long run on Thursday. */
    private val recent =
        RunPattern(
            4,
            setOf(MONDAY, TUESDAY, WEDNESDAY, THURSDAY).map { kotlinx.datetime.DayOfWeek.valueOf(it.name) }.toSet(),
            kotlinx.datetime.DayOfWeek.THURSDAY,
        )

    /** A week of weekday availability, NORMAL but for [days]. */
    private fun weekdays(vararg days: Pair<DayOfWeek, DayAvailability>): Map<DayOfWeek, DayAvailability> =
        DayOfWeek.entries.associateWith { DayAvailability.NORMAL } + days

    private val off = DayAvailability(Availability.UNAVAILABLE)

    private fun loaded(
        weekdays: Map<DayOfWeek, DayAvailability>? = null,
        pattern: RunPattern? = recent,
        readiness: ReadinessSignals = FIVE_K_SIGNALS,
        upcoming: CalendarEvent? = null,
        choice: RaceDistanceChoiceRecord? = null,
        applied: PlanRecord? = null,
    ) = LoadedInputs(
        today = today.toKotlinLocalDate(),
        settings = AthleteSettings(raceDistanceChoice = choice),
        readiness = readiness,
        weekdays = weekdays,
        pattern = pattern,
        upcomingRace = upcoming,
        appliedRecord = applied,
    )

    private fun apply(
        loaded: LoadedInputs,
        form: GeneratorState = GeneratorState(today = today.toKotlinLocalDate()),
        touched: Set<Prefill> = emptySet(),
    ) = GeneratorDefaults.apply(form, loaded, touched)

    private fun race(
        id: Long,
        distanceM: Double?,
        date: LocalDate = RACE_DATE,
        name: String = "Harbour race",
    ) = CalendarEvent(id, "RACE_A", date.toKotlinLocalDate(), name, null, null, type = "Run", distanceM = distanceM)

    private fun GeneratorState.pattern() = listOf(runsPerWeek, unavailableDays, limitedWeekdays, longRunDay)

    @Test
    fun `a normal resolved calendar report enters generator history and disables regain`() {
        val reportStart = today.minusDays(20).toKotlinLocalDate()
        val resolvedOn = today.minusDays(2).toKotlinLocalDate()
        val event =
            CalendarEvent(
                72,
                "INJURED",
                reportStart,
                "Calf",
                null,
                null,
                lastDate = resolvedOn.minusDays(1),
                trainingAvailability = "NORMAL",
                externalId = InjuryCalendarReport.resolvedId(InjuryCalendarReport.activeId("report-72"), resolvedOn),
            )

        val inputs =
            LoadedInputs.of(
                today.toKotlinLocalDate(),
                AthleteSettings(),
                emptyList(),
                listOf(event),
                today.toKotlinLocalDate(),
                null,
                null,
            )

        assertEquals(reportStart, inputs.reports.single().startDate)
        assertEquals(resolvedOn, inputs.reports.single().resolvedOn)
        assertTrue(inputs.bases.getValue(VolumeUnit.DISTANCE_M).recentInjury)
    }

    @Test
    fun `QA-16 a Post-race form with no race day takes the most recent race on record, its distance and the day after it`() {
        val today = LocalDate.of(2026, 12, 5)

        fun run(
            id: String,
            date: LocalDate,
            metres: Double,
            race: Boolean,
        ) = RunActivity(id, date.atTime(8, 0).toKotlinLocalDateTime(), "Run", metres, 5900, 5930, race, null)
        val history =
            listOf(
                run("old", today.minusDays(60), 10_050.0, true),
                run("half", today.minusDays(6), 21_180.0, true),
                run("shake", today.minusDays(2), 4_800.0, false),
            )
        val loaded = LoadedInputs(today = today.toKotlinLocalDate(), historyRuns = history)
        val form = GeneratorState(planType = PlanType.POST_RACE, startDate = today.plusDays(2).toKotlinLocalDate())

        val filled = GeneratorDefaults.withRecentRace(form, loaded)

        assertEquals(today.minusDays(6).toKotlinLocalDate(), filled.postRaceDate)
        assertEquals(HALF_MARATHON_M, filled.postRaceDistanceM)
        assertEquals(today.plusDays(2).toKotlinLocalDate(), filled.startDate, "a start after the race stays")
        val early = GeneratorDefaults.withRecentRace(form.copy(startDate = today.minusDays(7).toKotlinLocalDate()), loaded)
        assertEquals(
            today.plusDays(1).toKotlinLocalDate(),
            early.startDate,
            "a start before the race moves to the day after it, or tomorrow",
        )
        // A race day already set, another plan type, or no race on record leave the form as it is.
        val set = form.copy(postRaceDate = today.minusDays(20).toKotlinLocalDate(), postRaceDistanceM = TEN_K_M)
        assertEquals(set, GeneratorDefaults.withRecentRace(set, loaded))
        assertEquals(form.copy(planType = PlanType.RACE), GeneratorDefaults.withRecentRace(form.copy(planType = PlanType.RACE), loaded))
        assertEquals(form, GeneratorDefaults.withRecentRace(form, loaded.copy(historyRuns = history.filter { !it.race })))
    }

    @Test
    fun `AC 54 to 56 a Tuesday off and a Thursday limited to 45 min set the days, keep the runs and move the long run off Thursday`() {
        val state = apply(loaded(weekdays(TUESDAY to off, THURSDAY to DayAvailability(Availability.LIMITED, LIMIT_SEC))))

        assertEquals(listOf(4, setOf(TUESDAY), mapOf(THURSDAY to LIMIT_SEC), SUNDAY), state.pattern())
        assertTrue(Prefill.RUN_PATTERN in state.prefilled)
        assertEquals("Limited ≤ 45 min", state.limitedLabel(THURSDAY))
        assertNull(state.limitedLabel(MONDAY))
    }

    @Test
    fun `AC 56 the recent long-run day stays when it is available and not limited`() {
        val state = apply(loaded(weekdays(TUESDAY to off)))

        assertEquals(listOf(4, setOf(TUESDAY), emptyMap<DayOfWeek, Int?>(), THURSDAY), state.pattern())
        assertTrue(Prefill.RUN_PATTERN in state.prefilled)
    }

    @Test
    fun `AC 55 and 56 without recent runs the field's runs are capped at the available days and the long run is the last open day`() {
        val thursdayOn = DayOfWeek.entries.drop(3).toSet()

        val capped = apply(loaded(weekdays(*thursdayOn.map { it to off }.toTypedArray()), pattern = null))
        val open = apply(loaded(weekdays(TUESDAY to off), pattern = null))

        assertEquals(listOf(3, thursdayOn, emptyMap<DayOfWeek, Int?>(), WEDNESDAY), capped.pattern())
        assertEquals(listOf(5, setOf(TUESDAY), emptyMap<DayOfWeek, Int?>(), SUNDAY), open.pattern(), "the field's 5 runs fit 6 days")
    }

    @Test
    fun `AC 56 with no weekday available the days are all off and the long-run day keeps its value`() {
        val form = GeneratorState(today = today.toKotlinLocalDate(), longRunDay = MONDAY)

        val state = apply(loaded(weekdays(*DayOfWeek.entries.map { it to off }.toTypedArray())), form)

        assertEquals(listOf(4, DayOfWeek.entries.toSet(), emptyMap<DayOfWeek, Int?>(), MONDAY), state.pattern())
    }

    @Test
    fun `AC 57 no profile or an all-normal week takes the recent run pattern`() {
        for (weekdays in listOf(null, weekdays())) {
            val state = apply(loaded(weekdays))

            assertEquals(
                listOf(4, setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY, SUNDAY), emptyMap<DayOfWeek, Int?>(), THURSDAY),
                state.pattern(),
            )
            assertTrue(Prefill.RUN_PATTERN in state.prefilled)
        }
        assertEquals(
            GeneratorState(today = today.toKotlinLocalDate()).pattern(),
            apply(loaded(pattern = null)).pattern(),
            "no source: as it is",
        )
    }

    @Test
    fun `recent-run prefill stays within the validator's runs-per-week range`() {
        val low = apply(loaded(pattern = recent.copy(runsPerWeek = 2)))
        val high = apply(loaded(pattern = recent.copy(runsPerWeek = 9)))

        assertEquals(PlanRequestValidator.RUNS_PER_WEEK.first, low.runsPerWeek)
        assertEquals(PlanRequestValidator.RUNS_PER_WEEK.last, high.runsPerWeek)
    }

    @Test
    fun `availability with fewer days keeps the minimum and reports the available-day conflict`() {
        val openDays = setOf(MONDAY, WEDNESDAY)
        val weekdays =
            weekdays(
                *DayOfWeek.entries
                    .filter { it !in openDays }
                    .map { it to off }
                    .toTypedArray(),
            )

        val state = apply(loaded(weekdays, pattern = null))

        assertEquals(PlanRequestValidator.RUNS_PER_WEEK.first, state.runsPerWeek)
        assertEquals(openDays, DayOfWeek.entries.toSet() - state.unavailableDays)
        val request =
            PlanFixtures
                .request(
                    DanielsMethod(),
                    runsPerWeek = state.runsPerWeek,
                    unavailableDays =
                        state.unavailableDays.map { java.time.DayOfWeek.valueOf(it.name) }.toSet(),
                    longRunDay = java.time.DayOfWeek.WEDNESDAY,
                )
        val error =
            assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request))
                .errors
                .single { it.field == PlanRequestValidator.FIELD_RUNS_PER_WEEK }
        assertEquals("Runs per week (3) exceeds the 2 weekdays not marked unavailable.", error.message)
    }

    @Test
    fun `AC 149 to 152 with no calendar race or choice the suggestion applies, unmarked`() {
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(HALF_SIGNALS), "the fixture")

        for ((signals, suggested) in listOf(FIVE_K_SIGNALS to FIVE_K_M, HALF_SIGNALS to HALF_MARATHON_M)) {
            val state = apply(loaded(readiness = signals), GeneratorState(today = today.toKotlinLocalDate(), raceDistanceM = MARATHON_M))

            assertEquals(suggested, state.raceDistanceM)
            assertEquals(null to "", state.raceDate to state.name)
            assertEquals(
                emptySet(),
                state.prefilled - setOf(Prefill.RUN_PATTERN, Prefill.GOAL),
            )
        }
    }

    @Test
    fun `AC 152 a RACE_A sets the distance, the date and a blank name, each saying so, and a name already set stays`() {
        val calendar = loaded(upcoming = race(CALENDAR_ID, TEN_K_M), readiness = HALF_SIGNALS)

        val blank = apply(calendar)
        val named = apply(calendar, GeneratorState(today = today.toKotlinLocalDate(), name = "Mine"))

        assertEquals(
            listOf(TEN_K_M, RACE_DATE.toKotlinLocalDate(), "Harbour race"),
            listOf(blank.raceDistanceM, blank.raceDate, blank.name),
        )
        val calendarFields = listOf(Prefill.RACE_DISTANCE, Prefill.RACE_DATE, Prefill.NAME)
        assertTrue(blank.prefilled.containsAll(calendarFields))
        assertFalse(blank.autoNamed, "the calendar's name, not the default")
        assertEquals("Mine" to false, named.name to (Prefill.NAME in named.prefilled))
    }

    @Test
    fun `AC 151 and 163 a calendar race with no usable distance sets the date, and the remembered 10K wins over a half suggestion`() {
        val state =
            apply(
                loaded(
                    upcoming = race(CALENDAR_ID, null),
                    choice = RaceDistanceChoiceRecord(TEN_K_M, CALENDAR_ID),
                    readiness = HALF_SIGNALS,
                ),
            )

        assertEquals(TEN_K_M to RACE_DATE.toKotlinLocalDate(), state.raceDistanceM to state.raceDate)
        assertFalse(Prefill.RACE_DISTANCE in state.prefilled, "the distance is the choice, not the calendar's")
        assertTrue(Prefill.RACE_DATE in state.prefilled)
        val unremembered = apply(loaded(upcoming = race(CALENDAR_ID, null), readiness = HALF_SIGNALS))
        assertEquals(HALF_MARATHON_M to false, unremembered.raceDistanceM to (Prefill.RACE_DISTANCE in unremembered.prefilled))
    }

    @Test
    fun `AC 162 a choice made under the upcoming race wins over that race's own distance, and a new race replaces it (AC 164)`() {
        val choice = RaceDistanceChoiceRecord(MARATHON_M, CALENDAR_ID)

        val same = apply(loaded(upcoming = race(CALENDAR_ID, TEN_K_M), choice = choice))
        val new = apply(loaded(upcoming = race(NEW_CALENDAR_ID, HALF_MARATHON_M), choice = choice))

        assertEquals(MARATHON_M to false, same.raceDistanceM to (Prefill.RACE_DISTANCE in same.prefilled))
        assertEquals(HALF_MARATHON_M to true, new.raceDistanceM to (Prefill.RACE_DISTANCE in new.prefilled))
    }

    /** Each prefilled field's value, but the plan type, which [GeneratorDefaults.withPlanTypeOffer] is checked for below. */
    private val fieldOf: Map<Prefill, (GeneratorState) -> Any?> =
        mapOf(
            Prefill.RUN_PATTERN to { it.pattern() },
            Prefill.DOWN_WEEKS to { it.downWeekEvery },
            Prefill.RACE_DISTANCE to { it.raceDistanceM },
            Prefill.RACE_DATE to { it.raceDate },
            Prefill.NAME to { it.name },
            Prefill.GOAL to { it.goalTime },
        )

    @ParameterizedTest(name = "{0}")
    @EnumSource(Prefill::class, names = ["PLAN_TYPE"], mode = EnumSource.Mode.EXCLUDE)
    fun `AC 189 a load writes only the untouched fields, marked prefilled, leaving a touched one as set`(field: Prefill) {
        // Every field set to something no prefill gives.
        val form =
            GeneratorState(
                today = today.toKotlinLocalDate(),
                startDate = start.toKotlinLocalDate(),
                selectedAnchor = PlanFixtures.FIVE_K_ANCHOR,
                runsPerWeek = 6,
                downWeekEvery = 5,
                raceDistanceM = MARATHON_M,
                raceDate = RACE_DATE.plusWeeks(1).toKotlinLocalDate(),
                goalTime = "3:30:00",
                prefilled = setOf(field),
            )
        // At every tier, so the goal is predicted for any distance (user feedback 2026-12-05).
        val loaded = loaded(weekdays(TUESDAY to off), readiness = TIER_SIGNALS, upcoming = race(CALENDAR_ID, TEN_K_M))

        val untouched = apply(loaded, form)
        val touched = apply(loaded, form, setOf(field))

        for ((other, value) in fieldOf) assertNotEquals(value(form), value(untouched), "$other is prefilled while untouched")
        assertEquals(fieldOf.getValue(field)(form), fieldOf.getValue(field)(touched), "$field as set")
        assertTrue(field in touched.prefilled, "left as it was")
        for ((other, value) in fieldOf - field) {
            if (other == Prefill.GOAL && field in setOf(Prefill.RACE_DISTANCE, Prefill.RACE_DATE)) {
                // The goal is predicted for the distance and date as set: still a prediction.
                assertTrue(other in touched.prefilled, "$other")
            } else {
                assertEquals(value(untouched), value(touched), "$other")
            }
        }
    }

    /** The applied Race plan's record, its 10K [daysAgo] days before today. */
    private fun appliedRace(daysAgo: Long) =
        PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name, raceDate = "${today.minusDays(daysAgo)}", raceDistanceMeters = TEN_K_M)

    @ParameterizedTest(name = "a 10K {0} days ago: {1}")
    @CsvSource("0, RACE", "1, POST_RACE", "6, POST_RACE", "7, RACE")
    fun `AC 129 Post-race recovery is offered 1 to L - 1 days after the applied plan's race`(
        daysAgo: Long,
        expected: PlanType,
    ) {
        val state = apply(loaded(applied = appliedRace(daysAgo)))

        assertEquals(expected, state.planType)
        if (expected == PlanType.POST_RACE) {
            assertEquals(today.minusDays(daysAgo).toKotlinLocalDate() to TEN_K_M, state.postRaceDate to state.postRaceDistanceM)
            assertEquals(today.plusDays(1).toKotlinLocalDate(), state.startDate)
            assertTrue(Prefill.PLAN_TYPE in state.prefilled)
        } else {
            assertEquals(start.toKotlinLocalDate() to false, state.startDate to (Prefill.PLAN_TYPE in state.prefilled))
        }
    }

    @Test
    fun `AC 129 and 130 a touched plan type, or one already not Race, gets no offer and no hand-off`() {
        val race = loaded(applied = appliedRace(OFFER_DAYS))
        val recovery = loaded(applied = appliedRecovery(0, null))

        assertEquals(PlanType.BASE, apply(race, GeneratorState(today = today.toKotlinLocalDate(), planType = PlanType.BASE)).planType)
        assertEquals(PlanType.RACE, apply(race, touched = setOf(Prefill.PLAN_TYPE)).planType)
        assertNull(apply(recovery, touched = setOf(Prefill.PLAN_TYPE)).handOff)
        assertNotNull(apply(recovery).handOff)
    }

    /** The applied Post-race plan's record for a 10K whose last recovery day is [lastDayFromToday] days from today. */
    private fun appliedRecovery(
        lastDayFromToday: Long,
        method: MethodId?,
    ): PlanRecord {
        val raceDate = today.plusDays(lastDayFromToday).minusDays(PostRace.recoveryDays(TEN_K_M).toLong())
        return PlanRecord(
            APPLIED_ID,
            OWNER,
            OWNER,
            method?.name.orEmpty(),
            raceDate = "$raceDate",
            raceDistanceMeters = TEN_K_M,
            planType = PlanType.POST_RACE.name,
            postRaceVolume = V_RACE_SEC,
        )
    }

    @ParameterizedTest(name = "last recovery day {0} days from today: offered {1}")
    @CsvSource("-8, false", "-7, true", "0, true", "7, true", "8, false")
    fun `AC 130 the hand-off shows within 7 days either side of the last recovery day, with the recovery's method`(
        lastDayFromToday: Long,
        offered: Boolean,
    ) {
        val last = today.plusDays(lastDayFromToday)

        val notice = apply(loaded(applied = appliedRecovery(lastDayFromToday, MethodId.SINGLES))).handOff

        val expected =
            HandOffNotice(
                last.toKotlinLocalDate(),
                maxOf(last, today).plusDays(1).toKotlinLocalDate(),
                V_RACE_SEC,
                MethodId.SINGLES,
            ).takeIf {
                offered
            }
        assertEquals(expected, notice)
        // A record without its method hands off in the form's.
        assertEquals(MethodId.DANIELS.takeIf { offered }, apply(loaded(applied = appliedRecovery(lastDayFromToday, null))).handOff?.method)
    }

    @Test
    fun `AC 127 V_race falls back to the applied Race plan's current volume in its own unit only`() {
        val record =
            PlanRecord(
                APPLIED_ID,
                OWNER,
                OWNER,
                MethodId.DANIELS.name,
                raceDate = "${today.minusDays(2)}",
                basis = ProgressionBasisRecord(RECORD_VOLUME_M),
            )
        val noRuns = LoadedInputs(today = today.toKotlinLocalDate(), appliedRecord = record)

        assertEquals(RECORD_VOLUME_M, GeneratorDefaults.vRace(today.minusDays(2).toKotlinLocalDate(), VolumeUnit.DISTANCE_M, noRuns))
        assertNull(
            GeneratorDefaults.vRace(today.minusDays(2).toKotlinLocalDate(), VolumeUnit.TIME_SEC, noRuns),
            "a distance record has no time V_race",
        )
        val recovery = noRuns.copy(appliedRecord = record.copy(planType = PlanType.POST_RACE.name))
        assertNull(GeneratorDefaults.vRace(today.minusDays(2).toKotlinLocalDate(), VolumeUnit.DISTANCE_M, recovery), "only a Race plan's")
    }

    @Test
    fun `AC 160 the note's figures read in the display unit, one decimal for the athlete and whole thresholds`() {
        val signals = ReadinessSignals(15 * METERS_PER_MILE, 6 * METERS_PER_MILE, 4, null, RaceReadiness.HISTORY_WEEKS)
        val note: ReadinessNote =
            RaceReadiness.note(
                MARATHON_M,
                signals,
                MethodId.DANIELS,
                AC_160_START.toKotlinLocalDate(),
                AC_160_RACE.toKotlinLocalDate(),
                goalSet = true,
            )
        val units = Units.MILES

        val message =
            note.lines(units::readinessValue, units::readinessThreshold) { distanceLabel(it, units).lowercase() }.joinToString(" ") {
                it.text
            }

        listOf(
            "6.0 mi",
            "15.0 mi",
            "25 mi",
            "11 mi",
            "18 weeks and you have 12",
            "10k",
            "11 Jul 2027",
        ).forEach { assertTrue(it in message, "'$it' in '$message'") }
    }

    private companion object {
        const val OWNER = "i900061"
        const val LIMIT_SEC = 2700
        const val CALENDAR_ID = 101L
        const val NEW_CALENDAR_ID = 202L
        const val APPLIED_ID = 700L
        const val OFFER_DAYS = 6L
        const val V_RACE_SEC = 9000.0
        const val RECORD_VOLUME_M = 32_000.0
        val RACE_DATE: LocalDate = LocalDate.of(2027, 5, 29)

        /** No signal at all: every threshold misses, so the suggestion is 5K. */
        val FIVE_K_SIGNALS = ReadinessSignals(null, null, null, null, 0)

        /** 29 mi a week over 5 runs, a 9 mi long run, 26 weeks of running: a half marathon, not a marathon. */
        val HALF_SIGNALS = ReadinessSignals(29 * METERS_PER_MILE, 9 * METERS_PER_MILE, 5, 29 * 540.0, RaceReadiness.HISTORY_WEEKS)

        /** 40 mi a week over 5 runs in 8 h, a 13 mi long run, 26 weeks of running: every distance's tier, for either method. */
        val TIER_SIGNALS = ReadinessSignals(40 * METERS_PER_MILE, 13 * METERS_PER_MILE, 5, 8 * 3600.0, RaceReadiness.HISTORY_WEEKS)
        val AC_160_START: LocalDate = LocalDate.of(2027, 3, 8)
        val AC_160_RACE: LocalDate = LocalDate.of(2027, 5, 30)
    }
}
