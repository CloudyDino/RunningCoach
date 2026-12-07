package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Calendar workouts that are not part of a plan, as an outside AI tool puts a week of them on the calendar, read as an
 * ad-hoc schedule and checked against the athlete's recent running (DOMAIN "Calendar workouts"). Synthetic athlete only.
 */
class CalendarWorkoutsTest {
    private val today = PlanFixtures.TODAY
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val nextMonday = mondayOnOrBefore(today).plusWeeks(1)

    // Six weeks of 40 km: 6, 8, 6 and 8 km easy and a 12 km long run on Sunday.
    private val history: List<RunActivity> =
        (1..HISTORY_WEEKS).flatMap { w ->
            val monday = mondayOnOrBefore(today).minusWeeks(w.toLong())
            listOf(1 to 6.0, 2 to 8.0, 3 to 6.0, 5 to 8.0, 6 to 12.0).map { (day, km) -> run(monday.plusDays(day.toLong()), km) }
        }
    private val basis = Analytics.volumeBasis(history, today, VolumeUnit.DISTANCE_M, emptyList(), emptyList())

    @Test
    fun `a reasonable AI-style week within the athlete's recent running gets no suggestions`() {
        val (schedule, suggestions) = analyse(reasonableWeek())

        assertEquals(5, schedule.upcoming)
        assertEquals(emptyList(), schedule.unreadable)
        assertEquals(emptyList(), suggestions.map { it.reason })
    }

    @Test
    fun `a week far above the recent 40 km has its easy runs trimmed, each an Accept of that calendar workout`() {
        val week =
            reasonableWeek() +
                listOf(
                    event(20, day(DayOfWeek.MONDAY), "Easy Run", easy(10.0)),
                    event(21, day(DayOfWeek.FRIDAY), "Easy Run", easy(8.0)),
                )

        val trims = analyse(week).second.filter { it.ruleId == RuleIds.rule(1) && it.change == ProposedChange.TRIM }

        assertTrue(trims.isNotEmpty())
        trims.forEach {
            assertTrue(it.writable && it.calendarWorkout, "$it")
            assertEquals(SuggestionAction.CalendarEdit, it.action)
            assertEquals(WorkoutKind.EASY, it.targetKind)
        }
    }

    @Test
    fun `an easy run with no pace target, as by heart rate, is never rewritten, so its trim is advisory`() {
        val week =
            reasonableWeek() +
                listOf(
                    event(20, day(DayOfWeek.MONDAY), "Easy Run", "- Easy 10km"),
                    event(21, day(DayOfWeek.FRIDAY), "Easy Run", easy(8.0)),
                )

        val trims = analyse(week).second.filter { it.ruleId == RuleIds.rule(1) && it.change == ProposedChange.TRIM }

        assertTrue(trims.any { it.targetWorkoutId == 20L && !it.writable }, "$trims")
        assertTrue(trims.any { it.targetWorkoutId == 21L && it.writable }, "$trims")
    }

    @Test
    fun `back-to-back hard days turn the later session into easy running of the same duration`() {
        val week = reasonableWeek().filterNot { it.id == 3L } + event(3, day(DayOfWeek.THURSDAY), "Threshold Run", session(4.0))

        val hard = analyse(week).second.single { it.ruleId == RuleIds.HARD_DAYS }

        assertEquals(3L, hard.targetWorkoutId)
        assertEquals(ProposedChange.RUN_EASY, hard.change)
        assertTrue(hard.writable, hard.reason)
        assertEquals(1, hard.after?.steps?.size)
    }

    @Test
    fun `a long run past the recent longest run plus one step is shortened to that limit`() {
        val week = reasonableWeek().filterNot { it.id == 5L } + event(5, day(DayOfWeek.SUNDAY), "Long Run", easy(20.0, "Long"))

        val cut = analyse(week).second.first { it.ruleId == RuleIds.rule(1) && it.change == ProposedChange.SHORTEN }

        assertEquals(5L, cut.targetWorkoutId)
        assertTrue(cut.writable, cut.reason)
        // The 12 km recent longest run plus one mile.
        assertTrue(checkNotNull(cut.afterVolume) <= 12_000.0 + METERS_PER_MILE, "${cut.afterVolume}")
    }

    @Test
    fun `a run on an unavailable away day gets an advisory to take it off the calendar`() {
        val saturday = day(DayOfWeek.SATURDAY)
        val away = CalendarSpan(-1, SpanKind.AWAY, saturday, saturday, "", "Wedding", Availability.UNAVAILABLE)

        val advisory = analyse(reasonableWeek(), spans = listOf(away)).second.single { it.ruleId == RuleIds.AWAY }

        assertTrue(formatShortDate(saturday) in advisory.reason, advisory.reason)
        assertTrue(!advisory.writable && advisory.calendarWorkout)
        assertTrue("your away period" in advisory.reason, advisory.reason)
    }

    @Test
    fun `easy running paced far faster than the current easy band is re-paced to it`() {
        val fast = "- Easy 8km 4:30/km-4:40/km Pace"
        val week = reasonableWeek().filterNot { it.id == 1L } + event(1, day(DayOfWeek.TUESDAY), "Easy Run", fast)

        val pace = analyse(week).second.single { it.ruleId == RuleIds.PACE }

        assertEquals(1L, pace.targetWorkoutId)
        assertEquals(ProposedChange.REPACE, pace.change)
        assertTrue(pace.writable, pace.reason)
        assertEquals(bands.e, (pace.after?.steps?.single() as LeafStep).pace)
        // Without a current fitness the paces are not judged.
        assertTrue(analyse(week, vdot = null).second.none { it.ruleId == RuleIds.PACE })
    }

    @Test
    fun `a workout whose steps cannot be read is reported and skipped, never guessed at, and notes, races and rides are not read`() {
        val unread = event(30, day(DayOfWeek.FRIDAY), "Fartlek", "Run by feel for 40 minutes with surges.")
        val noAmount = event(31, day(DayOfWeek.MONDAY), "Strides", null).copy(doc = WorkoutDoc(listOf(leaf())))
        val others =
            listOf(
                event(32, day(DayOfWeek.FRIDAY), "Bike", easy(30.0), type = "Ride"),
                event(33, day(DayOfWeek.SATURDAY), "Club 10K", null).copy(category = CalendarEvent.RACE_A),
                event(34, day(DayOfWeek.MONDAY), "Stretch", "Mobility").copy(category = "NOTE"),
            )

        val (schedule, suggestions) = analyse(reasonableWeek() + unread + noAmount + others)

        assertEquals(listOf(30L, 31L), schedule.unreadable.map { it.id }.sorted())
        assertEquals(7, schedule.upcoming)
        assertTrue(schedule.plan.workouts.none { it.workout.id in setOf(30L, 31L, 32L, 33L, 34L) })
        assertEquals(emptyList(), suggestions.map { it.reason })
    }

    @Test
    fun `beside an applied plan its workouts count as load and only the loose ones are ever edited`() {
        // The plan's week as its own calendar events, and two loose workouts put on the calendar beside it.
        val plan = reasonableWeek().map { it.copy(id = it.id + 100, planFolderId = PLAN_FOLDER, planWorkoutId = it.id) }
        val loose =
            listOf(
                event(40, day(DayOfWeek.MONDAY), "Easy Run", easy(10.0)),
                event(41, day(DayOfWeek.THURSDAY), "Track Session", session(5.0)),
            )

        val (schedule, suggestions) = analyse(plan + loose, withPlan = true)

        assertEquals(setOf(40L, 41L), schedule.loose)
        assertEquals(plan.map { it.id }.toSet(), schedule.fixed)
        assertTrue(suggestions.isNotEmpty())
        suggestions.forEach {
            assertTrue(it.calendarWorkout, "$it")
            assertTrue((it.targetWorkoutId ?: -1) in schedule.loose || it.targetWorkoutId == null, "$it")
        }
        // The loose session the day after the plan's tempo eases, and the week's extra load is trimmed from the loose run.
        assertEquals(41L, suggestions.single { it.ruleId == RuleIds.HARD_DAYS }.targetWorkoutId)
        assertEquals(setOf(40L), suggestions.filter { it.ruleId == RuleIds.rule(1) }.mapNotNull { it.targetWorkoutId }.toSet())
    }

    @Test
    fun `a calendar event with steps alone has no text to rewrite exactly, so its edit is advisory`() {
        val week =
            reasonableWeek().filterNot { it.id == 1L } + event(1, day(DayOfWeek.TUESDAY), "Easy Run", "- Easy 8km 4:30/km-4:40/km Pace")
        val stepsOnly = week.map { if (it.id == 1L) it.copy(description = null) else it }

        val pace = analyse(stepsOnly).second.single { it.ruleId == RuleIds.PACE }

        assertTrue(!pace.writable, pace.reason)
        assertEquals(RulesEngine.CALENDAR_UNWRITABLE, pace.advisoryReason)
    }

    @Test
    fun `no loose workout from today means no schedule`() {
        val past = event(50, today.minusDays(1), "Easy Run", easy(8.0))
        val linked = event(51, today.plusDays(1), "Easy Run", easy(8.0)).copy(planFolderId = PLAN_FOLDER, planWorkoutId = 9)
        val moved = event(52, today.plusDays(2), "Easy Run", easy(8.0))

        assertNull(
            CalendarWorkouts.schedule(listOf(past, linked, moved), today, today.plusDays(366), setOf(52L), method, bands, DistanceUnit.KM),
        )
        assertNotNull(CalendarWorkouts.schedule(listOf(moved), today, today.plusDays(366), emptySet(), method, bands, DistanceUnit.KM))
    }

    /** An AI tool's week: easy runs, a tempo session on Wednesday and a 13 km long run on Sunday, 44 km in all. */
    private fun reasonableWeek(): List<CalendarEvent> =
        listOf(
            event(1, day(DayOfWeek.TUESDAY), "Easy Run", "Easy, conversational.\n\n${easy(8.0)}"),
            event(2, day(DayOfWeek.WEDNESDAY), "Tempo Run", session(5.0)),
            event(3, day(DayOfWeek.THURSDAY), "Easy Run", easy(6.0)),
            event(4, day(DayOfWeek.SATURDAY), "Easy Run", easy(8.0)),
            event(5, day(DayOfWeek.SUNDAY), "Long Run", easy(13.0, "Long")),
        )

    private fun easy(
        km: Double,
        label: String = "Easy",
    ) = "- $label ${formatDecimal(km)}km ${bands.e.wireText(DistanceUnit.KM)} Pace"

    /** A warm-up, [km] of tempo at the T band, and a cool-down, as an outside tool labels them. */
    private fun session(km: Double) =
        "- Warm up 2km ${bands.e.wireText(DistanceUnit.KM)} Pace\n" +
            "- Tempo ${formatDecimal(km)}km ${checkNotNull(bands.t).wireText(DistanceUnit.KM)} Pace\n" +
            "- Cool down 2km ${bands.e.wireText(DistanceUnit.KM)} Pace"

    private fun day(weekday: DayOfWeek): LocalDate = nextMonday.with(weekday)

    private fun event(
        id: Long,
        date: LocalDate,
        name: String,
        text: String?,
        type: String = "Run",
    ) = CalendarEvent(
        id,
        CalendarEvent.WORKOUT,
        date,
        name,
        null,
        null,
        description = text,
        type = type,
        doc = text?.let { DtoMapping.doc(IcuText.docDto(it, bothAmounts = true)) },
    )

    private fun leaf() = LeafStep("strides", null, null, null, null, StepIntensity.ACTIVE)

    private fun run(
        date: LocalDate,
        km: Double,
    ) = RunActivity(
        "r$date",
        date.atTime(7, 0),
        "Run",
        km * 1000,
        (km * EASY_SEC_PER_KM).toInt(),
        (km * EASY_SEC_PER_KM).toInt(),
        false,
        null,
    )

    private fun analyse(
        events: List<CalendarEvent>,
        spans: List<CalendarSpan> = emptyList(),
        vdot: Double? = VDOT,
        withPlan: Boolean = false,
    ): Pair<CalendarSchedule, List<Suggestion>> {
        val schedule =
            checkNotNull(
                CalendarWorkouts.schedule(
                    events,
                    today,
                    today.plusDays(366),
                    emptySet(),
                    method,
                    vdot?.let(method::bands),
                    DistanceUnit.KM,
                ),
            )
        val plan = schedule.plan
        val input =
            AnalysisInput(
                today = today,
                plan = plan,
                methodKnown = true,
                runsPerWeek = (0 until plan.weekCount).maxOf { plan.week(it).size },
                volumeCeiling = null,
                activities = history,
                activitiesFrom = mondayOnOrBefore(today).minusWeeks(HISTORY_WEEKS.toLong()),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = vdot,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                calendarSpans = spans,
                athleteBasis = basis,
                fixedWorkoutIds = schedule.fixed,
            )
        return schedule to RulesEngine.analyseCalendar(input, withPlan)
    }

    private companion object {
        const val VDOT = 45.0
        const val HISTORY_WEEKS = 6
        const val EASY_SEC_PER_KM = 340
        const val PLAN_FOLDER = 7L
    }
}
