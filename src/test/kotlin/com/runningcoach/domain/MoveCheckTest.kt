package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.FOLDER_ID
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.iRep
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.singlesSession
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure move check (move SPEC AC 30–64) on synthetic plans from Mon 7 Dec 2026, the race on Sun 28 Mar 2027. */
class MoveCheckTest {
    private val start = LocalDate.of(2026, 12, 7)
    private val race = LocalDate.of(2027, 3, 28)

    private fun dec(day: Int) = LocalDate.of(2026, 12, day)

    private fun jan(day: Int) = LocalDate.of(2027, 1, day)

    private fun mar(day: Int) = LocalDate.of(2027, 3, day)

    private fun id(date: LocalDate) = ChronoUnit.DAYS.between(start, date) + 1

    /** A workout on [date]; its id is its day plus one, so ids ascend with dates. */
    private fun on(
        date: LocalDate,
        steps: List<StepNode>,
        name: String,
    ): PlanWorkout {
        val day = ChronoUnit.DAYS.between(start, date).toInt()
        return workout(day + 1L, day, steps, name)
    }

    /** A Daniels week from [monday]: T session Tue, easy 5 mi Wed and Fri, easy 4 mi Sat, long 9 mi Sun; Mon and Thu free. */
    private fun danielsWeek(monday: LocalDate) =
        listOf(
            on(monday.plusDays(1), session(2, tRep()), "Threshold"),
            on(monday.plusDays(2), listOf(easyMi(5.0)), "Easy 5 mi"),
            on(monday.plusDays(4), listOf(easyMi(5.0)), "Easy 5 mi"),
            on(monday.plusDays(5), listOf(easyMi(4.0)), "Easy 4 mi"),
            on(monday.plusDays(6), listOf(longMi(9.0)), "Long Run 9 mi"),
        )

    /** A Singles week from [monday]: easy 50 min Mon, sub-T Tue, Thu and Sat, easy 40 min Wed, long 90 min Sun; Fri free. */
    private fun singlesWeek(monday: LocalDate) =
        listOf(
            on(monday, listOf(easyMin(50)), "Easy 50 min"),
            on(monday.plusDays(1), singlesSession(5, 6), "Sub-T Tue"),
            on(monday.plusDays(2), listOf(easyMin(40)), "Easy 40 min"),
            on(monday.plusDays(3), singlesSession(5, 6), "Sub-T Thu"),
            on(monday.plusDays(5), singlesSession(5, 6), "Sub-T Sat"),
            on(monday.plusDays(6), listOf(easyMin(90, StepLabels.LONG)), "Long Run 90 min"),
        )

    private fun classify(
        workouts: List<PlanWorkout>,
        method: TrainingMethod = DANIELS,
        raceDate: LocalDate? = race,
        requestedStart: LocalDate? = null,
    ): AnalysedPlan =
        WorkoutClassifier.classify(
            FolderSnapshot(FOLDER_ID, "Winter", start),
            workouts.sortedBy { it.day },
            method,
            raceDate?.toKotlinLocalDate(),
            requestedStartDate = requestedStart?.toKotlinLocalDate(),
        )

    /** [week] for each of the 15 weeks before race week, then a race week holding only the 10K on Sun 28 Mar 2027. */
    private fun racePlan(
        method: TrainingMethod = DANIELS,
        week: (LocalDate) -> List<PlanWorkout> = ::danielsWeek,
        extra: List<PlanWorkout> = emptyList(),
    ): AnalysedPlan {
        val raceStep = LeafStep(StepLabels.RACE, null, TEN_K_M, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        val workouts = (0L until RACE_WEEK).flatMap { week(start.plusWeeks(it)) } + on(race, listOf(raceStep), "Race 10K") + extra
        return classify(workouts, method, requestedStart = start)
    }

    // Levels no week reaches, so rule 1 judges only the ceiling.
    private val noRise = WeekLevels(UNREACHED, List(RACE_WEEK.toInt() + 1) { UNREACHED })

    // The 10K taper the plan was built with, as its record stores it.
    private val intent = PlanIntent(taperWeeks = DANIELS.taperShape(TEN_K_M, mi(28.0)).weeks, levels = noRise)

    private fun input(
        plan: AnalysedPlan,
        source: LocalDate,
        destination: LocalDate,
        today: LocalDate = start,
    ) = MoveCheckInput(
        plan = plan,
        sourceWorkoutId = id(source),
        destination = destination.toKotlinLocalDate(),
        today = today.toKotlinLocalDate(),
        timeZoneValid = true,
        completedRunToday = false,
        calendarSpans = emptyList(),
        raceEvents = emptyList(),
        raceDate = race.toKotlinLocalDate(),
        intent = intent,
        external = false,
        runsPerWeek = 5,
        effectiveCeiling = null,
        // A run the day before the plan longer than any of its runs, so the spike guard holds none of them until a test
        // gives its own recent runs.
        basis =
            ProgressionBasis(
                recentRuns = listOf(RunVolume(start.minusDays(1).toKotlinLocalDate(), 100 * METERS_PER_MILE)),
            ),
    )

    private fun check(input: MoveCheckInput) = MoveCheck.check(input)

    private fun MoveCheckResult.labels() = violations.map { it.label }

    private fun span(
        kind: SpanKind,
        date: LocalDate,
        availability: Availability = Availability.UNAVAILABLE,
        name: String = "",
        note: String? = null,
        capSec: Int? = null,
        canTrainSports: List<String>? = null,
    ) = CalendarSpan(1, kind, date, date, name, note, availability, capSec, canTrainSports)

    @Test
    fun `AC 30 a destination or source before today is a hard block`() {
        val plan = racePlan()

        assertEquals(listOf("Dates before today can't be changed."), check(input(plan, dec(16), dec(10), today = dec(14))).hardBlocks)
        assertEquals(listOf("Dates before today can't be changed."), check(input(plan, dec(9), dec(17), today = dec(14))).hardBlocks)
    }

    @Test
    fun `AC 31 and 38 today is a destination and a source until the athlete has run today`() {
        val plan = racePlan()
        val ranToday = "You've already run today; today's workout stays."

        assertEquals(emptyList(), check(input(plan, dec(9), dec(7))).hardBlocks)
        assertEquals(listOf(ranToday), check(input(plan, dec(9), dec(7)).copy(completedRunToday = true)).hardBlocks)
        assertEquals(emptyList(), check(input(plan, dec(9), dec(10), today = dec(9))).hardBlocks)
        assertEquals(listOf(ranToday), check(input(plan, dec(9), dec(10), today = dec(9)).copy(completedRunToday = true)).hardBlocks)
    }

    @Test
    fun `AC 32 and 33 a lead-in workout moves within the lead-in or into full week 1, never before the requested start`() {
        val workouts =
            listOf(
                on(dec(10), listOf(easyMi(4.0)), "Easy 4 mi"),
                on(dec(12), listOf(easyMi(4.0)), "Easy 4 mi"),
                on(dec(15), listOf(easyMi(5.0)), "Easy 5 mi"),
                on(dec(20), listOf(longMi(8.0)), "Long Run 8 mi"),
            )
        val plan = classify(workouts, raceDate = null, requestedStart = dec(9))
        val base = { source: LocalDate, destination: LocalDate ->
            input(plan, source, destination).copy(raceDate = null, intent = PlanIntent(PlanType.BASE))
        }

        assertEquals(listOf("Before the plan's start (Wed 9 Dec 2026)"), check(base(dec(10), dec(8))).hardBlocks)
        assertEquals(emptyList(), check(base(dec(10), dec(11))).hardBlocks)
        assertEquals(emptyList(), check(base(dec(12), dec(14))).hardBlocks)
        // AC 34: a plan without a race ends on its last workout.
        assertEquals(listOf("After the plan's end (Sun 20 Dec 2026)"), check(base(dec(15), dec(21))).hardBlocks)
    }

    @Test
    fun `a long run moved past its 30-day reference to after a short run breaks the spike guard, and moved back does not`() {
        // A 6 mi run the day before the plan covers the 7 mi long run on 13 Dec. Moved to 8 Jan, 33 days on, only the
        // 3 mi run of 6 Jan is in the 30 days before it, and 7 mi is over its 3.9 mi limit.
        val workouts =
            listOf(
                on(dec(7), listOf(easyMi(3.0)), "Easy 3 mi"),
                on(dec(13), listOf(longMi(7.0)), "Long Run 7 mi"),
                on(jan(6), listOf(easyMi(3.0)), "Easy 3 mi"),
                on(jan(10), listOf(easyMi(3.0)), "Easy 3 mi"),
            )
        val plan = classify(workouts, raceDate = null, requestedStart = start)
        val move = { destination: LocalDate ->
            check(
                input(plan, dec(13), destination).copy(
                    raceDate = null,
                    intent = PlanIntent(PlanType.BASE),
                    basis = ProgressionBasis(recentRuns = listOf(RunVolume(dec(6).toKotlinLocalDate(), mi(6.0)))),
                ),
            )
        }

        val spike = move(jan(8)).violations.single { it.label == Rule.R9.checkName }
        assertEquals(jan(4), spike.weekMonday?.toJavaLocalDate())
        assertTrue(Rule.R9.checkName !in move(dec(12)).labels())
    }

    @Test
    fun `an in-progress plan's runs before today count toward the spike guard of a moved run`() {
        // The check reads no activities and the record stores no recent runs: the 7 mi long run of 13 Dec, before today,
        // stands in for what was run, so the 7.5 mi long run moved from 20 to 21 Dec is within its 9.1 mi limit, not
        // over 1.3 times the 4 mi run of 19 Dec.
        val workouts =
            listOf(
                on(dec(8), listOf(easyMi(3.0)), "Easy 3 mi"),
                on(dec(13), listOf(longMi(7.0)), "Long Run 7 mi"),
                on(dec(16), listOf(easyMi(3.0)), "Easy 3 mi"),
                on(dec(19), listOf(easyMi(4.0)), "Easy 4 mi"),
                on(dec(20), listOf(longMi(7.5)), "Long Run 7.5 mi"),
                on(dec(23), listOf(easyMi(3.0)), "Easy 3 mi"),
            )
        val plan = classify(workouts, raceDate = null, requestedStart = start)
        val moved =
            check(
                input(plan, dec(20), dec(21), today = dec(16)).copy(
                    raceDate = null,
                    intent = PlanIntent(PlanType.BASE),
                    basis = ProgressionBasis(),
                ),
            )

        assertTrue(Rule.R9.checkName !in moved.labels(), moved.labels().toString())
    }

    @Test
    fun `AC 34 to 36 the race plan ends on race day, which is fixed, as is every RACE_A, RACE_B and RACE_C day`() {
        val plan = racePlan()

        assertEquals(listOf("After the plan's end (Sun 28 Mar 2027)"), check(input(plan, mar(20), mar(29))).hardBlocks)
        assertEquals(listOf("The race is fixed."), check(input(plan, mar(20), race)).hardBlocks)
        assertEquals(listOf("The race is fixed."), check(input(plan, race, mar(25))).hardBlocks)
        val tuneUp = CalendarEvent(5, "RACE_B", dec(17).toKotlinLocalDate(), "Half tune-up", null, null)
        assertEquals(listOf("Race day (Half tune-up)"), check(input(plan, dec(16), dec(17)).copy(raceEvents = listOf(tuneUp))).hardBlocks)
    }

    @Test
    fun `AC 37 a day already holding two workouts is a hard block and lays out no plan`() {
        val doubled =
            listOf(
                PlanWorkout(9001, FOLDER_ID, 3, "AM", null, WorkoutDoc(listOf(easyMi(3.0)))),
                PlanWorkout(9002, FOLDER_ID, 3, "PM", null, WorkoutDoc(listOf(easyMi(3.0)))),
            )

        val result = check(input(racePlan(extra = doubled), dec(9), dec(10)))

        assertEquals(listOf("That day has more than one workout; choose another day."), result.hardBlocks)
        assertNull(result.resultingPlan)
    }

    @Test
    fun `an unknown time zone, a workout not in the plan or a folder without a start is a hard block, never a throw`() {
        val plan = racePlan()

        val noZone = check(input(plan, dec(9), dec(10)).copy(timeZoneValid = false))
        assertEquals(listOf("Set your time zone in intervals.icu to move workouts."), noZone.hardBlocks)
        assertNull(noZone.resultingPlan)
        assertEquals(listOf("That workout is not in this plan."), check(input(plan, dec(9), dec(10)).copy(sourceWorkoutId = 1)).hardBlocks)
        val noStart = plan.copy(folder = plan.folder.copy(startDate = null))
        assertEquals(listOf("This plan's folder has no start date."), check(input(noStart, dec(9), dec(10))).hardBlocks)
    }

    @Test
    fun `AC 39 to 41 an UNAVAILABLE away period or span is an unavailable day, named by its note, and NORMAL is nothing`() {
        val plan = racePlan()
        val move = input(plan, dec(16), dec(17))

        val ski = check(move.copy(calendarSpans = listOf(span(SpanKind.AWAY, dec(17), note = "Ski trip")))).violations.single()
        assertEquals("Unavailable day", ski.label)
        assertTrue("Ski trip" in ski.reason && "Thu 17 Dec 2026" in ski.reason, ski.reason)
        val away = check(move.copy(calendarSpans = listOf(span(SpanKind.AWAY, dec(17))))).violations.single()
        assertTrue("Away" in away.reason, away.reason)
        val flu = check(move.copy(calendarSpans = listOf(span(SpanKind.SICK, dec(17), name = "Flu")))).violations.single()
        assertEquals("Unavailable day", flu.label)
        assertTrue("Flu" in flu.reason, flu.reason)
        val ride = span(SpanKind.HOLIDAY, dec(17), Availability.LIMITED, "Bike tour", canTrainSports = listOf("Ride"))
        assertEquals(listOf("Unavailable day"), check(move.copy(calendarSpans = listOf(ride))).labels())
        val normal = span(SpanKind.HOLIDAY, dec(17), Availability.NORMAL, "Home")
        assertEquals(emptyList(), check(move.copy(calendarSpans = listOf(normal))).violations)
    }

    @Test
    fun `AC 42 a session or long run onto a dated limited span or a stored limited weekday is a limited day`() {
        val plan = racePlan()
        val limited = listOf(span(SpanKind.HOLIDAY, dec(17), Availability.LIMITED, "Trip", capSec = 3600))

        assertEquals(listOf("Limited day"), check(input(plan, dec(15), dec(17)).copy(calendarSpans = limited)).labels())
        assertEquals(listOf("Limited day"), check(input(plan, dec(20), dec(17)).copy(calendarSpans = limited)).labels())
        val thursdays = intent.copy(limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to null))
        assertEquals(listOf("Limited day"), check(input(plan, dec(15), dec(17)).copy(intent = thursdays)).labels())
    }

    @Test
    fun `AC 43 and 44 an easy run onto a limited day breaks only a cap, sized in the method's unit`() {
        val plan = classify((0L until 2).flatMap { singlesWeek(start.plusWeeks(it)) }, SINGLES, raceDate = null)
        val capped = listOf(span(SpanKind.HOLIDAY, dec(11), Availability.LIMITED, "Trip", capSec = 45 * SECONDS_PER_MINUTE))
        val uncapped = listOf(span(SpanKind.HOLIDAY, dec(11), Availability.LIMITED, "Trip"))
        val singles = { source: LocalDate, spans: List<CalendarSpan> ->
            input(plan, source, dec(11)).copy(raceDate = null, intent = PlanIntent(PlanType.BASE), runsPerWeek = 6, calendarSpans = spans)
        }

        val over = check(singles(dec(7), capped)).violations.single()
        assertEquals("Limited day", over.label)
        assertTrue("45 min" in over.reason, over.reason)
        assertEquals(emptyList(), check(singles(dec(9), capped)).violations)
        assertEquals(emptyList(), check(singles(dec(7), uncapped)).violations)
    }

    @Test
    fun `AC 45 to 48 a moved session or long run next to another, across Sunday to Monday, is back-to-back`() {
        val plan = racePlan()

        // The week-3 session onto Mon 14 Dec: after Sun 13's long run and before Tue 15's session.
        val both = check(input(plan, dec(22), dec(14))).violations.filter { it.label == "Back-to-back hard days" }
        assertEquals(2, both.size)
        assertTrue("Long Run 9 mi on Sun 13 Dec 2026" in both[0].reason, both[0].reason)
        assertTrue("Threshold on Tue 15 Dec 2026" in both[1].reason, both[1].reason)
        // The long run of Sun 13 Dec onto Mon 14 Dec: before Tue 15's session.
        val long = check(input(plan, dec(13), dec(14))).violations.filter { it.label == "Back-to-back hard days" }
        assertEquals(listOf("Long Run 9 mi on Mon 14 Dec 2026 and Threshold on Tue 15 Dec 2026"), long.map { it.reason })
    }

    @Test
    fun `AC 49 and 50 adjacency of workouts that did not move, and an easy run moved next to a hard day, are never reported`() {
        val singles = classify((0L until 2).flatMap { singlesWeek(start.plusWeeks(it)) }, SINGLES, raceDate = null)
        val swap = input(singles, dec(7), dec(9)).copy(raceDate = null, intent = PlanIntent(PlanType.BASE), runsPerWeek = 6)

        assertEquals(emptyList(), check(swap).violations)
        assertEquals(emptyList(), check(input(racePlan(), dec(16), dec(14))).violations)
    }

    @Test
    fun `AC 51 and 56 a session into a week at its quality maximum lists the rule-table violation for that week`() {
        // The 10K peaks the week before race week, so the moved session also lifts its week above the peak (rule 5).
        val violation = check(input(racePlan(), dec(22), dec(17))).violations.filterNot { it.label.startsWith("Volume peaks") }.single()

        assertEquals("No more quality sessions than the week allows", violation.label)
        assertEquals(dec(14), violation.weekMonday?.toJavaLocalDate())
        assertTrue("Mon 14 Dec 2026" in violation.reason, violation.reason)
    }

    @Test
    fun `QA-22 a rule-table violation's line names its week and the figures behind it`() {
        val violation = check(input(racePlan(), dec(22), dec(17))).violations.filterNot { it.label.startsWith("Volume peaks") }.single()
        assertTrue(Regex("""\d""").containsMatchIn(violation.reason.removePrefix("In the week of Mon 14 Dec 2026")), violation.reason)

        assertEquals("In the week of Mon 14 Dec 2026", MoveCheck.violationLine(dec(14).toKotlinLocalDate(), emptyList()))
        assertEquals("Across the plan's weeks", MoveCheck.violationLine(null, emptyList()))
        assertEquals(
            "Week of Mon 8 Feb plans 48.2 mi, over the 37.5 mi ceiling",
            MoveCheck.violationLine(
                dec(14).toKotlinLocalDate(),
                listOf("Week of Mon 8 Feb plans 48.2 mi, over the 37.5 mi ceiling: the easy runs share the cut"),
            ),
        )
    }

    @Test
    fun `AC 57 a rule the current plan already breaks in that week lists no violation`() {
        val second = on(dec(14), session(2, tRep()), "Second session")

        assertEquals(emptyList(), check(input(racePlan(extra = listOf(second)), dec(22), dec(17))).violations)
    }

    @Test
    fun `AC 56 and 57 a rule already broken in one week still lists the move's new finding of that rule in another week`() {
        // The week of Mon 14 Dec already holds two sessions; Tue 29 Dec's session moves into the week of Mon 21 Dec.
        val second = on(dec(14), session(2, tRep()), "Second session")
        val quality = Rule.R6.checkName

        val result = check(input(racePlan(extra = listOf(second)), dec(29), dec(24)))

        assertEquals(listOf(dec(21)), result.violations.filter { it.label == quality }.map { it.weekMonday?.toJavaLocalDate() })
    }

    @Test
    fun `AC 51 a Singles week allows two sessions at up to 5 runs a week and three at 6, judged at each boundary`() {
        // Two sub-T sessions a week (Tue, Thu); Tue 15 Dec's moves onto Sat 12 Dec's easy run, a third in that week.
        val week = { monday: LocalDate ->
            singlesWeek(monday).map { if (it.name == "Sub-T Sat") on(monday.plusDays(5), listOf(easyMin(50)), "Easy 50 min") else it }
        }
        val plan = classify((0L until 3).flatMap { week(start.plusWeeks(it)) }, SINGLES, raceDate = null)
        val base = input(plan, dec(15), dec(12)).copy(raceDate = null, intent = PlanIntent(PlanType.BASE, levels = noRise))
        val move = { runs: Int -> check(base.copy(runsPerWeek = runs)) }
        val quality = Rule.R6.checkName

        assertEquals(listOf(dec(7)), move(5).violations.filter { it.label == quality }.map { it.weekMonday?.toJavaLocalDate() })
        assertEquals(emptyList(), move(6).violations.filter { it.label == quality })
    }

    @Test
    fun `AC 56 an easy run moved out of a week that lifts its session over the zone cap lists the quality-cap rule for that week`() {
        // 2.5 mi at T in a 27.5 mi week is 9.1%; without Wed 16 Dec's 5 mi run it is 11.1%, over Daniels' 10% cap.
        val week = { monday: LocalDate ->
            danielsWeek(monday).map { if (it.name == "Threshold") it.copy(doc = WorkoutDoc(session(2, tRep(1.25)))) else it }
        }

        val result = check(input(racePlan(week = week), dec(16), dec(24)))

        assertEquals(listOf(dec(14)), result.violations.filter { it.label == Rule.R3.checkName }.map { it.weekMonday?.toJavaLocalDate() })
    }

    @Test
    fun `AC 56 an interval session moved into the three weeks before race week lists the no-interval rule for that week`() {
        // Thu 25 Feb's I session, in the fourth week before race week, onto the free Thu 4 Mar, in the third.
        val intervals = on(LocalDate.of(2027, 2, 25), session(4, iRep()), "Intervals")

        val result = check(input(racePlan(extra = listOf(intervals)), LocalDate.of(2027, 2, 25), mar(4)))

        assertEquals(listOf(mar(1)), result.violations.filter { it.label == Rule.R4.checkName }.map { it.weekMonday?.toJavaLocalDate() })
    }

    @Test
    fun `a folder starting on a Thursday keys its week volumes and rule-table violations by the same calendar Mondays`() {
        val thursday = dec(10)
        val external = { date: LocalDate, steps: List<StepNode>, name: String ->
            val day = ChronoUnit.DAYS.between(thursday, date).toInt()
            workout(day + 1L, day, steps, name)
        }
        val workouts =
            listOf(
                external(dec(14), listOf(easyMi(5.0)), "Easy 5 mi"),
                external(dec(15), listOf(easyMi(5.0)), "Easy 5 mi"),
                external(dec(20), listOf(longMi(9.0)), "Long Run 9 mi"),
                external(dec(22), listOf(easyMi(5.0)), "Easy 5 mi"),
                external(dec(28), listOf(easyMi(5.0)), "Easy 5 mi"),
            )
        val plan = WorkoutClassifier.classify(FolderSnapshot(FOLDER_ID, "External", thursday), workouts, DANIELS, null)
        // Tue 22 Dec's run onto Wed 16 Dec lifts the folder week from Thu 10 Dec to 15 mi, over its 14 mi ceiling.
        val move =
            input(plan, dec(22), dec(16)).copy(
                sourceWorkoutId = ChronoUnit.DAYS.between(thursday, dec(22)) + 1,
                raceDate = null,
                intent = PlanIntent.NONE,
                external = true,
                effectiveCeiling = mi(14.0),
                basis = ProgressionBasis(mi(40.0), recentLongestRun = mi(12.0)),
            )

        val result = check(move)

        // Mon 14 to Sun 20 Dec holds 19 mi, then 24; Mon 21 to Sun 27 Dec 5 mi, then none.
        assertEquals(listOf(dec(14), dec(21)), result.weekVolumes.map { it.monday.toJavaLocalDate() })
        val expected = listOf(mi(19.0), mi(24.0), mi(5.0), 0.0)
        expected.zip(result.weekVolumes.flatMap { listOf(it.before, it.after) }).forEach { (e, a) -> assertEquals(e, a, 1e-6) }
        val ceiling = result.violations.filter { it.label == Rule.R1.checkName }.map { it.weekMonday?.toJavaLocalDate() }
        assertEquals(listOf(dec(14)), ceiling)
        assertTrue(ceiling.all { monday -> result.weekVolumes.any { it.monday.toJavaLocalDate() == monday } })
    }

    @Test
    fun `AC 52 and 63 a session into a stored down week is a down-week violation, but not for an external plan`() {
        val downWeek1 = intent.copy(downWeekIndexes = setOf(1), limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to null))
        val move = input(racePlan(), dec(22), dec(17)).copy(intent = downWeek1)

        assertEquals(listOf("Limited day", "Down week"), check(move).labels().filter { it != Rule.R6.checkName })
        assertEquals(emptyList(), check(move.copy(external = true)).labels().filter { it != Rule.R6.checkName })
    }

    @Test
    fun `AC 53 a Daniels session within 4 days of the race is in the race taper, at 4 days it is not`() {
        val plan = racePlan()

        assertTrue("Race taper" in check(input(plan, mar(16), mar(25))).labels())
        assertFalse("Race taper" in check(input(plan, mar(16), mar(24))).labels())
    }

    @Test
    fun `AC 54 a Singles session the day before the race is in the race taper, 2 days before it is not`() {
        val plan = racePlan(SINGLES, ::singlesWeek)
        val singles = { destination: LocalDate -> input(plan, mar(16), destination).copy(runsPerWeek = 6) }

        assertTrue("Race taper" in check(singles(mar(27))).labels())
        assertFalse("Race taper" in check(singles(mar(26))).labels())
    }

    @Test
    fun `AC 55 a long run within 6 days of the race is in the race taper, at 6 days it is not`() {
        val plan = racePlan()

        assertTrue("Race taper" in check(input(plan, mar(21), mar(23))).labels())
        assertFalse("Race taper" in check(input(plan, mar(21), mar(22))).labels())
    }

    @Test
    fun `a Singles 5K's long run 2 days before the race is outside the race taper, as its race week keeps it, the day before it is not`() {
        val plan = racePlan(SINGLES, ::singlesWeek)
        val singles = { distanceM: Double, destination: LocalDate ->
            input(plan, mar(21), destination).copy(runsPerWeek = 6, intent = intent.copy(raceWeek = SINGLES.raceWeek(distanceM)))
        }

        assertFalse("Race taper" in check(singles(FIVE_K_M, mar(26))).labels())
        assertTrue("Race taper" in check(singles(FIVE_K_M, mar(27))).labels())
        // A 10K's race week keeps no long run, so the method's 6 days hold.
        assertTrue("Race taper" in check(singles(TEN_K_M, mar(26))).labels())
    }

    /** Daniels weeks as [weeks] lists their runs: Tue, Wed and Fri easy runs, then the Sun long run, last. */
    private fun weeks(vararg weeks: List<Double>): AnalysedPlan =
        classify(
            weeks.flatMapIndexed { w, runs ->
                val monday = start.plusWeeks(w.toLong())
                val easyDays = listOf(1L, 2L, 4L)
                runs.dropLast(1).mapIndexed { i, miles -> on(monday.plusDays(easyDays[i]), listOf(easyMi(miles)), "Easy") } +
                    on(monday.plusDays(6), listOf(longMi(runs.last())), "Long Run")
            },
            raceDate = null,
        )

    private fun baseInput(
        plan: AnalysedPlan,
        source: LocalDate,
        destination: LocalDate,
    ) = input(plan, source, destination).copy(raceDate = null, intent = PlanIntent(PlanType.BASE, levels = noRise))

    private val longRunShare = "Long run within its share of each week"

    @Test
    fun `AC 58 a week left with too short a share for its long run, its exceptions used, lists the long-run rule for that week`() {
        // Weeks 0 and 2 already take both exceptions; week 3 is long 10 mi with easy 8, 6 and 6 mi.
        val plan = weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))

        // Fri 1 Jan's 6 mi run into Thu 7 Jan's week.
        val share = check(baseInput(plan, jan(1), jan(7))).violations.filter { it.label == longRunShare }

        assertEquals(listOf(dec(28)), share.map { it.weekMonday?.toJavaLocalDate() })
    }

    @Test
    fun `AC 59 a swap that ends a two-run week's even split lists the long-run rule for that week`() {
        val plan = weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(5.0, 5.0), listOf(4.0, 5.0))

        // Tue 29 Dec's 5 mi easy run swaps with Tue 5 Jan's 4 mi one.
        val share = check(baseInput(plan, dec(29), jan(5))).violations.filter { it.label == longRunShare }

        assertEquals(listOf(dec(28)), share.map { it.weekMonday?.toJavaLocalDate() })
    }

    /** The deletion of [date]'s workout from [plan], checked as [baseInput] checks a move. */
    private fun deletion(
        plan: AnalysedPlan,
        date: LocalDate,
        today: LocalDate = start,
    ): DeleteCheckInput {
        val move = baseInput(plan, date, date)
        return DeleteCheckInput(plan, id(date), today.toKotlinLocalDate(), false, null, move.intent, false, 5, null, ProgressionBasis())
    }

    @Test
    fun `availability AC 88 to 90 a deletion shows its week's volume with and without it, and each rule finding new without it`() {
        val plan = weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))

        // Fri 1 Jan's 6 mi run, as AC 58's move takes it out of the week of Mon 28 Dec.
        val result = DeleteCheck.check(deletion(plan, jan(1)))

        assertEquals(emptyList(), result.hardBlocks)
        assertEquals(MoveWeekVolume(dec(28).toKotlinLocalDate(), mi(30.0), mi(24.0)), result.weekVolume)
        val share = result.violations.single { it.label == longRunShare }
        assertEquals(dec(28), share.weekMonday?.toJavaLocalDate())
        assertEquals(Rule.R2.violation, share.problem)
        // Stored once accepted for a workout the finding is about, which stays in the plan.
        assertEquals(1, share.workoutIds.size)
        assertTrue(share.workoutIds.single() in share.targets && share.workoutIds.single() != id(jan(1)))
        // Week 0 already breaks the share, so leaving its 3 mi run out adds no finding there.
        assertEquals(
            emptyList(),
            DeleteCheck.check(deletion(plan, dec(8))).violations.filter { it.weekMonday == dec(7).toKotlinLocalDate() },
        )
    }

    @Test
    fun `availability AC 110 the next analysis raises no suggestion for a finding a deletion accepted, while its workouts stay`() {
        // Week 3 takes the second long-run exception at 24 mi, so week 4 rises from it within the build-rise cap and only
        // rule 2 speaks for its long run (a rule 1 week card for a steeper rise would cut that long run itself).
        val plan =
            weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(6.0, 8.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))
        val deleted = id(jan(1))
        val share = DeleteCheck.check(deletion(plan, jan(1))).violations.single { it.label == longRunShare }
        // As WorkoutDeleteService stores it: for its slot, on its date, with the reason "Deleted workout".
        val without = classify(plan.workouts.map { it.workout }.filterNot { it.id == deleted }, raceDate = null)
        val dates = without.workouts.associate { it.workout.id to it.date }
        val accepted =
            share.workoutIds.map { slot ->
                AcceptedDeviation(slot, dates.getValue(slot), share.label, share.weekMonday, PlanDeviations.DELETION_REASON, share.targets)
            }
        val analysis =
            AnalysisInput(
                today = start.toKotlinLocalDate(),
                plan = without,
                methodKnown = true,
                runsPerWeek = 5,
                volumeCeiling = null,
                activities = emptyList(),
                activitiesFrom = start.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                planIntent = PlanIntent(PlanType.BASE, levels = noRise),
            )
        val inWeek = { input: AnalysisInput ->
            RulesEngine.analyse(input).filter { it.ruleId == Rule.R2.id && it.targetWorkoutId in share.targets.keys }
        }

        assertTrue(inWeek(analysis).isNotEmpty(), "unaccepted, the finding is a suggestion")
        assertEquals(emptyList(), inWeek(analysis.copy(acceptedDeviations = accepted)))
        // The deleted workout's date is a rest day of the plan read: nothing is planned there.
        assertTrue(without.workouts.none { it.date == jan(1).toKotlinLocalDate() })
    }

    @Test
    fun `availability AC 80, 81 and 97 the race, a past workout and today's after today's run are blocked`() {
        val plan = racePlan()

        assertEquals(
            listOf(MoveCheck.RACE_FIXED),
            DeleteCheck.check(deletion(plan, race).copy(raceDate = race.toKotlinLocalDate())).hardBlocks,
        )
        assertEquals(listOf(MoveCheck.PAST), DeleteCheck.check(deletion(plan, dec(9), today = dec(10))).hardBlocks)
        val today = deletion(plan, dec(9), today = dec(9))
        assertEquals(emptyList(), DeleteCheck.check(today).hardBlocks)
        assertEquals(listOf(MoveCheck.RAN_TODAY), DeleteCheck.check(today.copy(completedRunToday = true)).hardBlocks)
        assertEquals(listOf(MoveCheck.NOT_IN_PLAN), DeleteCheck.check(deletion(plan, dec(7))).hardBlocks)
    }

    @Test
    fun `AC 60 and 64 a run moved into a week up to its stored ceiling lists the ceiling rule for that week, external plans too`() {
        val plan = weeks(listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0))
        val ceilingRule = "Weekly volume within the ceiling and the safe build rate"
        // Fri 18 Dec's 4 mi run into Thu 10 Dec's week, which plans 28 mi under a 30 mi ceiling.
        val move = baseInput(plan, dec(18), dec(10)).copy(effectiveCeiling = mi(30.0))

        assertEquals(listOf(dec(7)), check(move).violations.filter { it.label == ceilingRule }.map { it.weekMonday?.toJavaLocalDate() })
        val external = move.copy(external = true, intent = PlanIntent.NONE, basis = ProgressionBasis(mi(40.0), recentLongestRun = mi(12.0)))
        assertEquals(listOf(dec(7)), check(external).violations.filter { it.label == ceilingRule }.map { it.weekMonday?.toJavaLocalDate() })
        assertEquals(emptyList(), check(move.copy(effectiveCeiling = mi(33.0))).violations.filter { it.label == ceilingRule })
    }

    @Test
    fun `user feedback 2026-12-05 the volume rule's warning names the limit the move breaks, its stored label the check`() {
        val plan = weeks(listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0))
        // Fri 18 Dec's 4 mi run into Thu 10 Dec's 28 mi week: 32 mi, over a 30 mi ceiling and over 28 mi levels.
        val move = baseInput(plan, dec(18), dec(10))
        val levels = WeekLevels(mi(28.0), List(RACE_WEEK.toInt() + 1) { mi(28.0) })
        val held = move.intent.copy(levels = levels)
        val volume = { input: MoveCheckInput -> check(input).violations.single { it.label == Rule.R1.checkName } }

        assertEquals("Weekly volume above the ceiling", volume(move.copy(effectiveCeiling = mi(30.0))).problem)
        assertEquals("Weekly volume above the safe build rate", volume(move.copy(intent = held)).problem)
        assertEquals(
            "Weekly volume above the ceiling and the safe build rate",
            volume(move.copy(intent = held, effectiveCeiling = mi(30.0))).problem,
        )
        // Every other warning says its problem too: the long-run share's (AC 58's move), and a move check's own label as it is.
        val sharePlan =
            weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))
        val share = check(baseInput(sharePlan, jan(1), jan(7)))
        assertTrue(share.violations.any { it.label == longRunShare })
        assertEquals(
            share.violations.map { if (it.label == longRunShare) Rule.R2.violation else it.label },
            share.violations.map { it.problem },
        )
    }

    @Test
    fun `a move into a week over its ceiling quotes the week card's problem alone and covers every workout the card changes`() {
        val plan = weeks(listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0), listOf(8.0, 7.0, 4.0, 9.0))
        val volume =
            check(baseInput(plan, dec(18), dec(10)).copy(effectiveCeiling = mi(30.0))).violations.single {
                it.label ==
                    Rule.R1.checkName
            }

        // The card's problem: its scheduled volume and how far over; never the changes it proposes, which the warning
        // does not show (review WT-9).
        assertTrue("scheduled, 2.0 mi over the 30.0 mi ceiling" in volume.reason, volume.reason)
        listOf("changes below", "change below", "Easy runs are cut first", "bringing the week").forEach {
            assertTrue(it !in volume.reason, volume.reason)
        }
        // Each workout of the moved week the card would change is one the deviation answers for.
        val moved =
            plan.workouts
                .filter { it.weekIndex == 0 && it.date != dec(18).toKotlinLocalDate() }
                .map { it.workout.id }
                .toSet() +
                plan.workouts
                    .single { it.date == dec(18).toKotlinLocalDate() }
                    .workout.id
        assertTrue(volume.targets.keys.isNotEmpty() && moved.containsAll(volume.targets.keys), "${volume.targets} of $moved")
    }

    @Test
    fun `user feedback 2026-12-05 a stored deviation's rule check name reads as its problem, any other label as it is`() {
        assertTrue(Rule.entries.filter { it.checkName != null }.all { it.violation != null && it.violation != it.checkName })
        assertEquals("Weekly volume above its limits", Rule.problemOf(checkNotNull(Rule.R1.checkName)))
        assertEquals("Long run over its share of the week", Rule.problemOf(longRunShare))
        // QA-22: rule 5's keeps its taper, as the move preview's tag words it.
        assertEquals(Rule.R5.violation(intent), Rule.problemOf(checkNotNull(Rule.R5.checkName(intent))), "rule 5's, for its taper")
        assertEquals(Rule.R5.violation, Rule.problemOf(checkNotNull(Rule.R5.checkName)), "rule 5's generic check name")
        assertEquals("Back-to-back hard days", Rule.problemOf("Back-to-back hard days"))
    }

    @Test
    fun `AC 61 a swap keeps both slots and exchanges their sessions, each checked at its receiving slot's date`() {
        val plan = racePlan()
        val away = listOf(span(SpanKind.AWAY, dec(15), note = "Work trip"))

        val result = check(input(plan, dec(15), dec(19)).copy(calendarSpans = away))

        assertEquals(
            listOf(
                MoveChange(id(dec(15)), id(dec(19)), "Threshold", dec(15).toKotlinLocalDate(), dec(19).toKotlinLocalDate()),
                MoveChange(id(dec(19)), id(dec(15)), "Easy 4 mi", dec(19).toKotlinLocalDate(), dec(15).toKotlinLocalDate()),
            ),
            result.changes,
        )
        val slots = assertNotNull(result.resultingPlan).workouts.associateBy { it.workout.id }
        assertEquals(dec(15) to "Easy 4 mi", slots.getValue(id(dec(15))).let { it.date.toJavaLocalDate() to it.workout.name })
        assertEquals(dec(19) to WorkoutKind.QUALITY, slots.getValue(id(dec(19))).let { it.date.toJavaLocalDate() to it.kind })
        // The easy run receives Tue 15's away day; the session receives Sat 19, next to Sun 20's long run.
        assertEquals(listOf("Unavailable day", "Back-to-back hard days"), result.labels())
        assertTrue("Easy 4 mi" in result.violations[0].reason, result.violations[0].reason)
        assertEquals(emptyList(), result.hardBlocks)
        // Each concerns the session in its receiving slot, whose record stores it once accepted (AC 110, 111).
        assertEquals(listOf(setOf(id(dec(15))), setOf(id(dec(19)))), result.violations.map { it.workoutIds })
    }

    @Test
    fun `AC 110 a rule-table violation concerns the moved sessions in its week, or every moved session when none lands there`() {
        val plan = weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))

        // Fri 1 Jan's 6 mi run leaves the week of Mon 28 Dec for Thu 7 Jan's: no moved session lands in the source week.
        val share = check(baseInput(plan, jan(1), jan(7))).violations.single { it.label == longRunShare }

        assertEquals(setOf(id(jan(1))), share.workoutIds)
    }

    @Test
    fun `move C COR-2 a rule-table violation targets the workout its rule's finding is about, here the week's long run`() {
        val plan = weeks(listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(3.0, 10.0), listOf(8.0, 6.0, 6.0, 10.0), listOf(8.0, 10.0))

        // Fri 1 Jan's 6 mi run leaves the week of Mon 28 Dec, whose Sun 3 Jan long run is then over its share.
        val share = check(baseInput(plan, jan(1), jan(7))).violations.single { it.label == longRunShare }

        assertEquals(mapOf(id(jan(3)) to jan(3).toKotlinLocalDate()), share.targets)
        // An availability violation targets nothing beyond its moved session.
        val away = listOf(span(SpanKind.AWAY, jan(7), note = "Work trip"))
        val unavailable = check(baseInput(plan, jan(1), jan(7)).copy(calendarSpans = away)).violations.first()
        assertEquals("Unavailable day" to emptyMap(), unavailable.label to unavailable.targets)
    }

    @Test
    fun `AC 62 an external plan keeps the dated limited span and spacing checks`() {
        val limited = listOf(span(SpanKind.HOLIDAY, dec(14), Availability.LIMITED, "Trip"))

        val result = check(input(racePlan(), dec(22), dec(14)).copy(external = true, intent = PlanIntent.NONE, calendarSpans = limited))

        assertEquals(listOf("Limited day", "Back-to-back hard days", "Back-to-back hard days"), result.labels().take(3))
    }

    @Test
    fun `AC 24 each week a moved session leaves or enters has its volume before and after`() {
        val plan = racePlan()

        val result = check(input(plan, dec(22), dec(17)))

        val session = plan.workouts.single { it.workout.id == id(dec(22)) }.volume
        assertEquals(listOf(dec(14), dec(21)), result.weekVolumes.map { it.monday.toJavaLocalDate() })
        val (into, from) = result.weekVolumes
        assertEquals(plan.weekVolume(1), into.before, 1e-9)
        assertEquals(plan.weekVolume(1) + session, into.after, 1e-9)
        assertEquals(plan.weekVolume(2) - session, from.after, 1e-9)
        assertEquals(
            listOf(MoveChange(id(dec(22)), id(dec(22)), "Threshold", dec(22).toKotlinLocalDate(), dec(17).toKotlinLocalDate())),
            result.changes,
        )
    }

    @Test
    fun `the peak check reads the plan's stored taper by race distance, not a fixed number of weeks`() {
        // A half on Sun 10 Jan 2027 tapers one week before race week (DanielsMethod.taperShape), so it peaks in week 2.
        val half = jan(10)
        val raceStep = LeafStep(StepLabels.RACE, null, HALF_MARATHON_M, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        val build = weeks(listOf(5.0, 5.0, 4.0, 6.0), listOf(6.0, 5.0, 4.0, 7.0), listOf(6.0, 6.0, 4.0, 8.0), listOf(5.0, 5.0, 4.0, 6.0))
        val plan =
            classify(
                build.workouts.map { it.workout } + on(half.minusDays(5), listOf(easyMi(4.0)), "Easy") +
                    on(half, listOf(raceStep), "Race half"),
                raceDate = half,
            )
        val taper = DANIELS.taperShape(HALF_MARATHON_M, mi(24.0))
        val stored = PlanIntent(taperWeeks = taper.weeks, levels = noRise)
        // Wed 23 Dec's 6 mi run into Thu 31 Dec's week, after the peak.
        val move = input(plan, dec(23), dec(31)).copy(raceDate = half.toKotlinLocalDate(), intent = stored)

        val peak = check(move).violations.filter { it.label.startsWith("Volume peaks") }

        assertEquals(1, taper.weeks)
        assertEquals(listOf("Volume peaks 2 weeks out, then falls every week"), peak.map { it.label })
        assertNull(peak.single().weekMonday)
        // Read with no stated taper, as an external plan is, week 2 already out-builds its peak, so the move breaks nothing new.
        val unstated = move.copy(intent = stored.copy(taperWeeks = null))
        assertEquals(emptyList(), check(unstated).violations.filter { it.label.startsWith("Volume peaks") })
    }

    @Test
    fun `availability COR-2 a deletion's finding on the plan as a whole is stored for a workout it keeps, and its card does not return`() {
        // The half of the peak check above, peaking in the week of Mon 21 Dec (24 mi).
        val half = jan(10)
        val raceStep = LeafStep(StepLabels.RACE, null, HALF_MARATHON_M, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        val build = weeks(listOf(5.0, 5.0, 4.0, 6.0), listOf(6.0, 5.0, 4.0, 7.0), listOf(6.0, 6.0, 4.0, 8.0), listOf(5.0, 5.0, 4.0, 6.0))
        val workouts =
            build.workouts.map { it.workout } + on(half.minusDays(5), listOf(easyMi(4.0)), "Easy") + on(half, listOf(raceStep), "Race half")
        val plan = classify(workouts, raceDate = half)
        val stored = PlanIntent(taperWeeks = DANIELS.taperShape(HALF_MARATHON_M, mi(24.0)).weeks, levels = noRise)
        // Sun 27 Dec's 8 mi long run: its week falls below the weeks either side of it.
        val deleted = id(dec(27))

        val result =
            DeleteCheck.check(
                DeleteCheckInput(
                    plan,
                    deleted,
                    start.toKotlinLocalDate(),
                    false,
                    half.toKotlinLocalDate(),
                    stored,
                    false,
                    5,
                    null,
                    ProgressionBasis(),
                ),
            )

        val peak = result.violations.single { Rule.namesPeakCheck(it.label) }
        assertNull(peak.weekMonday)
        assertEquals(emptyMap(), peak.targets)
        // Stored for the plan's next workout after the deleted one, which stays in the plan.
        assertEquals(setOf(id(dec(29))), peak.workoutIds)

        // The plan as read once deleted, with that finding accepted as the deletion stores it (AC 110).
        val without = classify(workouts.filterNot { it.id == deleted }, raceDate = half)
        val accepted = AcceptedDeviation(id(dec(29)), dec(29), peak.label, null, PlanDeviations.DELETION_REASON)
        val analysis =
            AnalysisInput(
                today = start.toKotlinLocalDate(),
                plan = without,
                methodKnown = true,
                runsPerWeek = 5,
                volumeCeiling = null,
                activities = emptyList(),
                activitiesFrom = start.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = half.toKotlinLocalDate(),
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                planBasis = ProgressionBasis(),
                planIntent = stored,
            )
        assertEquals(1, RulesEngine.analyse(analysis).count { it.ruleId == Rule.R5.id })
        assertEquals(
            emptyList(),
            RulesEngine.analyse(analysis.copy(acceptedDeviations = listOf(accepted))).filter { it.ruleId == Rule.R5.id },
        )
        // Once that workout leaves its date the deviation lapses, and the card returns.
        val moved = AcceptedDeviation(id(dec(29)), dec(30), peak.label, null, PlanDeviations.DELETION_REASON)
        assertEquals(1, RulesEngine.analyse(analysis.copy(acceptedDeviations = listOf(moved))).count { it.ruleId == Rule.R5.id })
    }

    @ParameterizedTest(name = "{0} {1} m over {2} runs, race on {3}")
    @CsvSource(
        "DANIELS, 5000.0, 5, SATURDAY",
        "DANIELS, 10000.0, 5, SATURDAY",
        "SINGLES, 5000.0, 7, SATURDAY",
        "SINGLES, 10000.0, 7, SATURDAY",
        "SINGLES, 21097.5, 6, SUNDAY",
    )
    fun `a generated race week's session moved inside the race's quality window is the race taper, and no rule-table check moves`(
        id: MethodId,
        raceDistanceM: Double,
        runs: Int,
        raceDay: DayOfWeek,
    ) {
        val method = methodFor(id)
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = runs,
                raceDistanceM = raceDistanceM,
                raceDay = raceDay,
                currentVolume = PlanFixtures.athleteVolume(method),
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val generated = PlanFixtures.planAt(request, PlanFixtures.GENEROUS_CEILING)
        val spec = generated.spec
        val raceDate = checkNotNull(spec.raceDate?.toJavaLocalDate())
        val plan =
            WorkoutClassifier.classify(
                generated.previewFolder,
                generated.written(),
                method,
                generated.bands,
                raceDate.toKotlinLocalDate(),
                spec.startDate,
            )
        val move = { source: ClassifiedWorkout, destination: LocalDate ->
            MoveCheck.check(
                MoveCheckInput(
                    plan = plan,
                    sourceWorkoutId = source.workout.id,
                    destination = destination.toKotlinLocalDate(),
                    today = PlanFixtures.TODAY.toKotlinLocalDate(),
                    timeZoneValid = true,
                    completedRunToday = false,
                    calendarSpans = emptyList(),
                    raceEvents = emptyList(),
                    raceDate = raceDate.toKotlinLocalDate(),
                    intent = generated.intent,
                    external = false,
                    runsPerWeek = spec.runsPerWeek,
                    effectiveCeiling = spec.volumeCeiling,
                    basis = spec.basis,
                ),
            )
        }
        val ruleTable = Rule.entries.mapNotNull { it.checkName(generated.intent) }
        val sessions = plan.workouts.filter { it.weekIndex == spec.weeks - 1 && it.kind == WorkoutKind.QUALITY }
        val window = method.qualityMinDaysBeforeRace

        assertTrue(sessions.isNotEmpty(), "race week carries a session: ${plan.workouts.filter { it.weekIndex == spec.weeks - 1 }}")
        val raceWeekDays =
            (1L..6L).map { raceDate.minusDays(it) }.filter {
                weekIndexFrom(spec.folderStart.toJavaLocalDate(), it) ==
                    spec.weeks - 1
            }
        for (session in sessions) {
            for (day in raceWeekDays - session.date.toJavaLocalDate()) {
                // Its week keeps its volume and sessions, so no rule-table check moves: only the window judges the day.
                val result = move(session, day)
                val inWindow = ChronoUnit.DAYS.between(day, raceDate) < window
                assertEquals(inWindow, "Race taper" in result.labels(), "${session.workout.name} to $day: ${result.violations}")
                assertTrue(result.labels().none { it in ruleTable }, "${session.workout.name} to $day: ${result.violations}")
                assertEquals(emptyList(), result.hardBlocks, "${session.workout.name} to $day")
            }
        }
    }

    /**
     * QA-4's plan: a 27.6 mi a week runner's 13-week Daniels 10K on Sat 6 Mar 2027 at the default ceiling, running Tue,
     * Wed, Thu, Sat and Sun with down weeks every 4th week, and the move of its week [from]'s long run to the Monday of
     * week [from] + 1, judged as the calendar judges a move on the plan's first day. Its peak weeks already read back a
     * hair over the ceiling, which once hid the move's real excess (QA-3).
     */
    private fun qa4Move(from: Int): Pair<MoveCheckResult, GeneratedPlan> {
        val base =
            PlanFixtures.request(
                DANIELS,
                weeks = 13,
                runsPerWeek = 5,
                unavailableDays = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
                ceiling = null,
                currentVolume = mi(27.55),
                recentLongestRun = mi(8.0),
                downWeekEvery = 3,
            )
        val generated = PlanGenerator.generate(PlanFixtures.spec(base.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(base))))
        val spec = generated.spec
        val raceDate = checkNotNull(spec.raceDate?.toJavaLocalDate())
        // Read back as intervals.icu holds it, at the text's whole-second paces, so its peak weeks sit a hair over the ceiling.
        val written = generated.written().map { it.copy(doc = WorkoutDoc(PlanFixtures.atWirePaces(checkNotNull(it.doc).steps))) }
        val plan =
            WorkoutClassifier.classify(
                generated.previewFolder,
                written,
                DANIELS,
                generated.bands,
                raceDate.toKotlinLocalDate(),
                spec.startDate,
            )
        val long = plan.workouts.single { it.weekIndex == from && it.kind == WorkoutKind.LONG }
        val input =
            MoveCheckInput(
                plan = plan,
                sourceWorkoutId = long.workout.id,
                destination =
                    spec.folderStart
                        .toJavaLocalDate()
                        .plusWeeks(from + 1L)
                        .toKotlinLocalDate(),
                today = spec.folderStart,
                timeZoneValid = true,
                completedRunToday = false,
                calendarSpans = emptyList(),
                raceEvents = emptyList(),
                raceDate = raceDate.toKotlinLocalDate(),
                intent = generated.intent,
                external = false,
                runsPerWeek = spec.runsPerWeek,
                effectiveCeiling = spec.volumeCeiling,
                basis = spec.basis,
            )
        return MoveCheck.check(input) to generated
    }

    @Test
    fun `QA-4 a peak week's long run moved onto the next peak week's Monday is flagged above the ceiling`() {
        val (_, generated) = qa4Move(0)
        val ceiling = checkNotNull(generated.spec.volumeCeiling)
        val peak = (0 until generated.spec.weeks - 1).first { w -> generated.weekVolume(w) > ceiling - mi(0.5) }

        val (result, _) = qa4Move(peak)

        val volume = result.violations.single { it.label == Rule.R1.checkName }
        assertEquals(
            generated.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(peak + 1L),
            volume.weekMonday?.toJavaLocalDate(),
        )
        assertTrue("ceiling" in volume.problem, volume.problem)
    }

    @Test
    fun `QA-4 a long run moved into a down week, making it bigger than the build weeks around it, is above the safe build rate`() {
        val (_, generated) = qa4Move(0)
        val down = generated.intent.downWeekIndexes.min()

        val (result, _) = qa4Move(down - 1)

        val volume = result.violations.single { it.label == Rule.R1.checkName }
        assertEquals(
            generated.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(down.toLong()),
            volume.weekMonday?.toJavaLocalDate(),
        )
        assertEquals("Weekly volume above the safe build rate", volume.problem)
    }

    private companion object {
        const val RACE_WEEK = 15L
        const val UNREACHED = 1e9
    }
}
