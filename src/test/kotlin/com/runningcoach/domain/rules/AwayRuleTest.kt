package com.runningcoach.domain.rules

import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LaterRaceNote
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RealignInput
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RevisionOp
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.singlesSession
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A 50:00 goal, in seconds.
private const val GOAL_50_00 = 3000

// What a realigned Race plan's record says it was built from (SPEC AC 134).
private val REALIGN =
    RealignInput(
        10_000.0,
        kotlinx.datetime.DayOfWeek.entries
            .toSet(),
        kotlinx.datetime.DayOfWeek.SUNDAY,
        null,
        null,
    )

// What a card does to a workout it removes: no new title (PlanDiffLine.proposed).
private val REMOVED: String? = null

/** The Away card's write, which every Away card carries. */
private val Suggestion.revise: SuggestionAction.ReviseForAway get() = action as SuggestionAction.ReviseForAway

class AwayRuleTest {
    // Tuesday of full week 1 of a plan whose folder starts on Monday START, 2027-03-01.
    private val today = date(8)

    private fun date(day: Int): LocalDate = START.plusDays(day.toLong())

    private fun away(
        first: LocalDate,
        last: LocalDate = first,
        availability: Availability = Availability.UNAVAILABLE,
        capSec: Int? = null,
    ) = CalendarSpan(-1, SpanKind.AWAY, first, last, "", null, availability, capSec)

    /** Week [w]'s runs: [easy] mi on Monday, Wednesday and Friday and a [long] mi long run on Sunday; ids are 100 + day. */
    private fun steadyWeek(
        w: Int,
        easy: Double,
        long: Double,
    ) = listOf(0, 2, 4).map { d -> workout(100L + 7 * w + d, 7 * w + d, listOf(easyMi(easy))) } +
        workout(100L + 7 * w + 6, 7 * w + 6, listOf(longMi(long)))

    // 20 mi over 4 runs in week 0, then 25 mi a week for three weeks.
    private val steady = plan(steadyWeek(0, 4.0, 8.0) + (1..3).flatMap { steadyWeek(it, 5.0, 10.0) })

    private fun analyse(
        plan: AnalysedPlan,
        spans: List<CalendarSpan>,
        on: LocalDate = today,
        configure: (AnalysisInput) -> AnalysisInput = { it },
    ): List<Suggestion> = RulesEngine.analyse(configure(input(plan, on).copy(runsPerWeek = 4, calendarSpans = spans)))

    private fun List<Suggestion>.away() = filter { it.ruleId == RuleIds.AWAY }

    /** [input] with a run done on [day], so that day's planned workout stays as it is (REQUEST 14). */
    private fun ranOn(
        day: LocalDate,
        input: AnalysisInput,
    ) = input.copy(
        activities =
            input.activities + RunActivity("done", day.atTime(7, 0).toKotlinLocalDateTime(), "Run", mi(5.0), 3000, 3000, false, null),
    )

    /** Each changed workout's id with what the card does to it: [REMOVED] or the new name. */
    private fun Suggestion.changes(): Map<Long, String?> =
        revise.ops.associate {
            it.workoutId to
                when (it) {
                    is RevisionOp.Remove -> REMOVED
                    is RevisionOp.Replace -> it.name
                }
        }

    @Test
    fun `an away stretch holding workouts after today gives one Away card naming its days, whose diff removes them (AC 61, 62, 63)`() {
        val card = analyse(steady, listOf(away(date(14), date(16)))).away().single()

        assertEquals(DateStretch(date(14), date(16)), card.revise.stretch)
        assertEquals(
            listOf(
                PlanDiffLine(formatDisplayDate(date(14)), "Run 114", REMOVED),
                PlanDiffLine(formatDisplayDate(date(16)), "Run 116", REMOVED),
            ),
            card.planDiff,
        )
        // Its 3-day return window holds only Friday's easy run, already one easy step at its own volume: unchanged.
        assertEquals(mapOf(114L to REMOVED, 116L to REMOVED), card.changes())
        assertTrue(card.revise.ops.all { it is RevisionOp.Remove }, "${card.revise.ops}")
    }

    @Test
    fun `move AC 123, 124 and 126 an accepted unavailable or limited day keeps its workout out of its own kind of card, not the others`() {
        val stretch = listOf(away(date(14), date(16)))
        val tripTo = { id: Long, day: Int, label: String -> AcceptedDeviation(id, date(day), label, null, "Trip, run anyway") }

        fun cards(vararg deviations: AcceptedDeviation) =
            analyse(steady, stretch) { it.copy(acceptedDeviations = deviations.toList()) }.away()

        assertEquals(mapOf(116L to REMOVED), cards(tripTo(114, 14, MoveCheck.UNAVAILABLE_DAY)).single().changes())
        assertEquals(emptyList(), cards(tripTo(114, 14, MoveCheck.UNAVAILABLE_DAY), tripTo(116, 16, MoveCheck.UNAVAILABLE_DAY)))
        // An accepted limited day answers for a Limited card only: a later away period over it still removes the run.
        assertEquals(
            mapOf(116L to REMOVED),
            cards(tripTo(114, 14, MoveCheck.UNAVAILABLE_DAY), tripTo(116, 16, MoveCheck.LIMITED_DAY)).single().changes(),
        )
        // Lapsed, or for another rule, it keeps nothing out.
        assertEquals(mapOf(114L to REMOVED, 116L to REMOVED), cards(tripTo(114, 15, MoveCheck.UNAVAILABLE_DAY)).single().changes())
        assertEquals(mapOf(114L to REMOVED, 116L to REMOVED), cards(tripTo(114, 14, "Back-to-back hard days")).single().changes())

        // A limited day's card leaves the accepted long run alone.
        val limited = listOf(away(date(20), availability = Availability.LIMITED))

        fun limitedCards(vararg deviations: AcceptedDeviation) =
            RulesEngine
                .analyse(input(steady, today).copy(runsPerWeek = 4, calendarSpans = limited, acceptedDeviations = deviations.toList()))
                .filter { it.ruleId == RuleIds.LIMITED }
                .map { it.targetWorkoutId }
        assertEquals(listOf(120L), limitedCards())
        assertEquals(emptyList(), limitedCards(tripTo(120, 20, MoveCheck.LIMITED_DAY)))
        // An accepted unavailable day answers for an Away card only, never for a Limited one.
        assertEquals(listOf(120L), limitedCards(tripTo(120, 20, MoveCheck.UNAVAILABLE_DAY)))
    }

    @Test
    fun `a stretch begun before today changes only today's workouts and later, today's only before today's run (AC 64, REQUEST 14)`() {
        // 4 days, Monday 03-08 to Thursday 03-11, with an easy-only window to Monday 03-15.
        val spans = listOf(away(date(7), date(10)))

        val fromTuesday = analyse(steady, spans).away().single()
        // Monday's run is past and Wednesday's removed; Sunday's long run in the window becomes easy running (AC 65).
        assertEquals(mapOf(109L to REMOVED, 113L to "Easy 10.0 mi"), fromTuesday.changes())

        // On Wednesday its run is today's: removed while not yet run, left as written once today's run is done.
        val fromWednesday = analyse(steady, spans, on = date(9)).away().single()
        assertEquals(mapOf(109L to REMOVED, 113L to "Easy 10.0 mi"), fromWednesday.changes())
        assertTrue("from today on are removed" in fromWednesday.reason, fromWednesday.reason)
        val ranWednesday = analyse(steady, spans, on = date(9)) { ranOn(date(9), it) }.away().single()
        assertEquals(mapOf(113L to "Easy 10.0 mi"), ranWednesday.changes())
        assertTrue("from tomorrow on are removed" in ranWednesday.reason, ranWednesday.reason)
    }

    @Test
    fun `a 3-5 day stretch's window turns each run after today, a session too, into one easy step of its own volume (AC 65)`() {
        val withSession = plan(steady.workouts.map { it.workout } + workout(999, 15, session(3, tRep())))
        // 5 days, Wednesday 03-10 to Sunday 03-14; window Monday 03-15 to Friday 03-19.
        val card = analyse(withSession, listOf(away(date(9), date(13)))).away().single()

        val session = withSession.workouts.single { it.workout.id == 999L }
        val edit = card.revise.ops.single { it.workoutId == 999L } as RevisionOp.Replace
        assertEquals("Easy ${formatOneDecimal(session.volume / METERS_PER_MILE)} mi", edit.name)
        assertEquals(1, edit.description.lines().count { it.isNotBlank() }, edit.description)
        // The window's easy runs are already single easy steps at their own volume; the stretch's three are removed.
        assertEquals(mapOf(109L to REMOVED, 111L to REMOVED, 113L to REMOVED, 999L to edit.name), card.changes())
    }

    @Test
    fun `a 6+ day stretch caps its window's runs at the graded return of the plan's own last clean week, V_pre (AC 66, 35)`() {
        // 6 days, Monday 03-15 to Saturday 03-20; window Sunday 03-21 to Friday 03-26, days 1-3 at 50% and 4-6 at 75%.
        val spans = listOf(away(date(14), date(19)))

        // V_pre is week 1's 25 mi: 25 × 0.50 / 4 = 3.1 mi, 25 × 0.75 / 4 = 4.6 mi.
        assertEquals(
            mapOf(114L to REMOVED, 116L to REMOVED, 118L to REMOVED) +
                mapOf(120L to "Easy 3.1 mi", 121L to "Easy 3.1 mi", 123L to "Easy 4.6 mi", 125L to "Easy 4.6 mi"),
            analyse(steady, spans).away().single().changes(),
        )

        // A down week stands for the week it replaced, as the plan's intent stores it: 30 mi gives 3.7 and 5.6 mi, the
        // latter above the 5 mi runs, which stay as they are.
        val down = PlanIntent(downWeekIndexes = setOf(1), replacedVolumes = mapOf(1 to mi(30.0)))
        assertEquals(
            mapOf(120L to "Easy 3.7 mi", 121L to "Easy 3.7 mi"),
            analyse(steady, spans) { it.copy(planIntent = down) }
                .away()
                .single()
                .changes()
                .filterValues { it != REMOVED },
        )

        // A week holding a limited day is not clean, so week 0's 20 mi sets the caps: 2.5 and 3.7 mi.
        val limited = spans + away(date(9), availability = Availability.LIMITED)
        assertEquals(
            mapOf(120L to "Easy 2.5 mi", 121L to "Easy 2.5 mi", 123L to "Easy 3.7 mi", 125L to "Easy 3.7 mi"),
            analyse(steady, limited)
                .away()
                .single()
                .changes()
                .filterValues { it != REMOVED },
        )
    }

    @Test
    fun `with no clean full week before the stretch, V_pre is the plan's basis current volume, else the athlete's (AC 35)`() {
        // 6 days in week 0, Tuesday 03-02 to Sunday 03-07, analysed on Monday 03-01; window 03-08 to 03-13.
        val spans = listOf(away(date(1), date(6)))
        val basis = { miles: Double -> ProgressionBasis(currentVolume = mi(miles)) }

        // 16 mi: 2.0 mi in the first half, 3.0 mi in the second. Monday's run is done, so the long run is not moved onto it.
        val planBasis = analyse(steady, spans, on = START) { ranOn(START, it).copy(planBasis = basis(16.0), athleteBasis = basis(40.0)) }
        assertEquals(
            mapOf(107L to "Easy 2.0 mi", 109L to "Easy 2.0 mi", 111L to "Easy 3.0 mi"),
            planBasis
                .away()
                .single()
                .changes()
                .filterValues { it != REMOVED },
        )
        val athleteBasis = analyse(steady, spans, on = START) { ranOn(START, it).copy(athleteBasis = basis(16.0)) }
        assertEquals(planBasis.away().single().changes(), athleteBasis.away().single().changes())
    }

    @Test
    fun `an Away card whose return edit cannot be written as text is advisory, as a single edit would be (AC 65, 75)`() {
        // 5 days, Wednesday 03-10 to Sunday 03-14; the window's Tuesday session is turned into one easy step.
        val spans = listOf(away(date(9), date(13)))
        val built = { description: String? ->
            plan(steady.workouts.map { it.workout } + workout(999, 15, session(3, tRep())).copy(description = description))
        }
        val writable = { p: AnalysedPlan -> analyse(p, spans) { it.copy(revisable = Revisable.YES) }.away().single().writable }

        assertFalse(writable(built(null)), "a workout with steps but no text has no text to edit")
        val withText = built(WorkoutEncoder.encode(session(3, tRep())))
        assertTrue(writable(withText))
    }

    @Test
    fun `a removed Sunday long run whose only easy day is the Friday before a Saturday T session is only removed (AC 68)`() {
        fun weekWith(saturday: List<StepNode>) =
            plan(
                listOf(
                    workout(107, 7, listOf(easyMi(4.0))),
                    workout(111, 11, listOf(easyMi(5.0))),
                    workout(112, 12, saturday),
                    workout(113, 13, listOf(longMi(10.0))),
                ),
            )
        val spans = listOf(away(date(13)))

        // Friday touches Saturday's session: no move line, only the removal.
        assertEquals(mapOf(113L to REMOVED), analyse(weekWith(session(3, tRep())), spans).away().single().changes())

        // With an easy Saturday, the nearest easy run takes the long run, its week's share within the exceptions.
        assertEquals(
            mapOf(112L to "Run 113", 113L to REMOVED),
            analyse(weekWith(listOf(easyMi(5.0))), spans).away().single().changes(),
        )
    }

    @Test
    fun `a move that would put its week's T work over the per-session cap is not made (AC 68)`() {
        // Tuesday's 3 mi of T is 9% of the 33 mi week; moved onto Wednesday's 6 mi easy run, it is 11% of the 27 mi left,
        // and with an 8 mi Thursday 9.6% of 31 mi.
        fun week(thursday: Double) =
            plan(
                listOf(
                    workout(107, 7, listOf(easyMi(8.0))),
                    workout(108, 8, session(3, tRep())),
                    workout(109, 9, listOf(easyMi(6.0))),
                    workout(110, 10, listOf(easyMi(thursday))),
                    workout(113, 13, listOf(longMi(10.0))),
                ),
            )
        val spans = listOf(away(date(8)))
        // Monday's run is done, so Wednesday's is the nearest easy run left to move onto.
        val ranMonday = { input: AnalysisInput -> ranOn(date(7), input) }

        assertEquals(mapOf(108L to REMOVED), analyse(week(4.0), spans, on = date(7), ranMonday).away().single().changes())
        assertEquals(
            mapOf(108L to REMOVED, 109L to "Run 108"),
            analyse(week(8.0), spans, on = date(7), ranMonday).away().single().changes(),
        )
    }

    @Test
    fun `a move that leaves its week's long run over the share beyond the method's exceptions is not made (AC 68)`() {
        // Weeks 0 and 2 run a 10 mi long run beside a 2 mi easy run, over the share: the method's two exceptions.
        fun plan(earlierLong: Double) =
            plan(
                listOf(
                    workout(100, 0, listOf(easyMi(2.0))),
                    workout(106, 6, listOf(longMi(earlierLong))),
                    workout(114, 14, listOf(easyMi(2.0))),
                    workout(120, 20, listOf(longMi(earlierLong))),
                    workout(130, 30, listOf(easyMi(3.0))),
                    workout(133, 33, listOf(easyMi(3.0))),
                    workout(134, 34, listOf(longMi(10.0))),
                ),
            )
        val spans = listOf(away(date(34)))

        // Moved onto Saturday, week 4's long run is 10 of 13 mi: over the share in a third week.
        assertEquals(mapOf(134L to REMOVED), analyse(plan(10.0), spans, on = date(28)).away().single().changes())
        assertEquals(mapOf(133L to "Run 134", 134L to REMOVED), analyse(plan(2.0), spans, on = date(28)).away().single().changes())
    }

    @Test
    fun `a removed session moves to the nearest free easy run of its week, the earlier on a tie, never onto a held day (AC 67)`() {
        // Week 1 analysed on its Monday: easy runs Tuesday and Thursday around Wednesday's T session, then Friday and a
        // Sunday long run far from both.
        val week =
            plan(
                listOf(
                    workout(107, 7, listOf(easyMi(8.0))),
                    workout(108, 8, listOf(easyMi(6.0))),
                    workout(109, 9, session(3, tRep()), "Wed T"),
                    workout(110, 10, listOf(easyMi(6.0))),
                    workout(111, 11, listOf(easyMi(8.0))),
                    workout(113, 13, listOf(longMi(10.0))),
                ),
            )
        val wednesday = away(date(9))
        val target = { spans: List<CalendarSpan> ->
            analyse(
                week,
                spans,
                on = date(7),
            ).away()
                .single {
                    it.revise.stretch.first
                        .toJavaLocalDate() == date(9)
                }.changes()
                .filterValues { it == "Wed T" }
                .keys
        }

        assertEquals(setOf(108L), target(listOf(wednesday)), "a tie: the earlier")
        assertEquals(setOf(110L), target(listOf(wednesday, away(date(8), availability = Availability.LIMITED))), "Tuesday limited")
        // Away Friday to Sunday before: its 3-day window, Monday to Wednesday, holds Tuesday.
        assertEquals(setOf(110L), target(listOf(wednesday, away(date(4), date(6)))), "Tuesday in a return window")
    }

    @Test
    fun `a removed session moves within its own week only, never onto the next week's easy run (AC 67)`() {
        // Away Tuesday to Thursday of week 1, removing both easy runs around the session; week 2 is all easy runs.
        val weeks =
            plan(
                listOf(
                    workout(107, 7, listOf(easyMi(8.0))),
                    workout(108, 8, listOf(easyMi(6.0))),
                    workout(109, 9, session(3, tRep()), "Wed T"),
                    workout(110, 10, listOf(easyMi(6.0))),
                    workout(113, 13, listOf(longMi(10.0))),
                ) + (14..17).map { workout(100L + it, it, listOf(easyMi(8.0))) } + workout(120, 20, listOf(longMi(10.0))),
            )

        val card = analyse(weeks, listOf(away(date(8), date(10))), on = date(7)).away().single()

        // Sunday's long run, in the window, becomes easy running; the session is only removed.
        assertEquals(mapOf(108L to REMOVED, 109L to REMOVED, 110L to REMOVED, 113L to "Easy 10.0 mi"), card.changes())
    }

    @Test
    fun `Daniels - a long run moves 6 days before the race but not 5, and a session 4 days before it but not 3 (AC 68)`() {
        // Race Sunday 03-21, analysed the Sunday before.
        val race = date(20)
        val raceRun = workout(120, 20, listOf(easyMi(6.2, StepLabels.RACE)))

        fun card(
            removed: PlanWorkout,
            others: List<PlanWorkout>,
            easyDay: Int,
        ): Map<Long, String?> {
            val week = plan(others + removed + workout(100L + easyDay, easyDay, listOf(easyMi(5.0))) + raceRun, raceDate = race)
            return analyse(week, listOf(away(date(removed.day)))) { it.copy(raceDate = race.toKotlinLocalDate()) }.away().single().changes()
        }

        val long = workout(117, 17, listOf(longMi(10.0)), "Thu long")
        assertEquals(mapOf(114L to "Thu long", 117L to REMOVED), card(long, emptyList(), easyDay = 14), "6 days before")
        assertEquals(mapOf(117L to REMOVED), card(long, emptyList(), easyDay = 15), "5 days before")

        val session = workout(115, 15, session(1, tRep()), "Tue T")
        val mondayLong = listOf(workout(114, 14, listOf(longMi(12.0))))
        assertEquals(mapOf(115L to REMOVED, 116L to "Tue T"), card(session, mondayLong, easyDay = 16), "4 days before")
        assertEquals(mapOf(115L to REMOVED), card(session, mondayLong, easyDay = 17), "3 days before")
    }

    @Test
    fun `a race inside the stretch is never removed or moved, and the card removes the stretch's other workouts (AC 63, 208)`() {
        // Week 2 also holds an easy Thursday and a race on Saturday 03-20, inside a Thursday-to-Sunday stretch.
        val race = date(19)
        val withRace =
            plan(
                steady.workouts.map { it.workout } + workout(117, 17, listOf(easyMi(5.0))) +
                    workout(119, 19, listOf(easyMi(6.2, StepLabels.RACE))),
                raceDate = race,
            )

        val card = analyse(withRace, listOf(away(date(17), date(20)))) { it.copy(raceDate = race.toKotlinLocalDate()) }.away().single()

        assertEquals(mapOf(117L to REMOVED, 118L to REMOVED, 120L to REMOVED), card.changes())
        assertTrue(card.planDiff.none { it.label == formatDisplayDate(race) }, "${card.planDiff}")
    }

    @Test
    fun `Singles - a Monday session moves to Wednesday although Friday, Saturday and Sunday already touch (AC 67, 68)`() {
        val week =
            plan(
                listOf(
                    workout(107, 7, singlesSession(5, 6), "Mon sub-T"),
                    workout(109, 9, listOf(easyMin(50))),
                    workout(111, 11, singlesSession(5, 6)),
                    workout(112, 12, singlesSession(5, 6)),
                    workout(113, 13, listOf(easyMin(80, StepLabels.LONG))),
                ),
                SINGLES,
            )

        val card = analyse(week, listOf(away(date(7))), on = date(6)).away().single()

        assertEquals(mapOf(107L to REMOVED, 109L to "Mon sub-T"), card.changes())
        val moved = card.revise.ops.single { it.workoutId == 109L } as RevisionOp.Replace
        assertEquals(
            week.workouts
                .single { it.workout.id == 107L }
                .workout.description,
            moved.description,
        )
        assertEquals(PlanDiffLine(formatDisplayDate(date(9)), "Run 109", "Mon sub-T"), card.planDiff.last())
    }

    @Test
    fun `Singles - a session moves 2 days before the race but not 1 (AC 68)`() {
        val race = date(13)

        fun card(easyDay: Int): Suggestion {
            // Monday's long run keeps the easy run easy: a week of three runs with none would take it as its long run.
            val week =
                plan(
                    listOf(
                        workout(107, 7, listOf(easyMin(40, StepLabels.LONG))),
                        workout(109, 9, singlesSession(5, 6), "Wed sub-T"),
                        workout(100L + easyDay, easyDay, listOf(easyMin(40))),
                        workout(113, 13, listOf(easyMin(30, StepLabels.RACE))),
                    ),
                    SINGLES,
                    race,
                )
            return analyse(week, listOf(away(date(9)))) { it.copy(raceDate = race.toKotlinLocalDate()) }.away().single()
        }

        assertEquals(mapOf(109L to REMOVED), card(easyDay = 12).changes())
        assertEquals(mapOf(109L to REMOVED, 111L to "Wed sub-T"), card(easyDay = 11).changes())
    }

    @Test
    fun `Singles - a 5K's long run moves 2 days before the race but not 1, as its race week keeps it, a 10K's not within 6 days`() {
        val race = date(13)

        fun card(
            raceDistanceM: Double,
            easyDay: Int,
        ): Map<Long, String?> {
            val week =
                plan(
                    listOf(
                        workout(107, 7, listOf(easyMin(50))),
                        workout(109, 9, listOf(easyMin(50, StepLabels.LONG)), "Wed long"),
                        workout(100L + easyDay, easyDay, listOf(easyMin(50))),
                        workout(113, 13, listOf(easyMin(30, StepLabels.RACE))),
                    ),
                    SINGLES,
                    race,
                )
            return analyse(week, listOf(away(date(9)))) {
                it.copy(raceDate = race.toKotlinLocalDate(), planIntent = it.planIntent.copy(raceWeek = SINGLES.raceWeek(raceDistanceM)))
            }.away().single().changes()
        }

        assertEquals(mapOf(109L to REMOVED, 111L to "Wed long"), card(FIVE_K_M, easyDay = 11))
        assertEquals(mapOf(109L to REMOVED), card(FIVE_K_M, easyDay = 12))
        assertEquals(mapOf(109L to REMOVED), card(TEN_K_M, easyDay = 11))
    }

    @Test
    fun `a stretch the record lists, one wholly past or one changing nothing gives no card, one changing its window does (AC 61, 79)`() {
        val spans = listOf(away(date(14), date(16)))
        val recorded = PlanIntent(awayStretches = listOf(DateStretch(date(14), date(16))))
        val other = PlanIntent(awayStretches = listOf(DateStretch(date(14), date(15))))

        assertTrue(analyse(steady, spans) { it.copy(planIntent = recorded) }.away().isEmpty())
        assertEquals(1, analyse(steady, spans) { it.copy(planIntent = other) }.away().size)
        // Wholly before today: its window still holds runs after today, but the card is gone; one ending today stays
        // until today's run is done (REQUEST 14).
        assertTrue(analyse(steady, listOf(away(date(3), date(7)))).away().isEmpty())
        assertEquals(1, analyse(steady, listOf(away(date(3), date(8)))).away().size)
        assertTrue(analyse(steady, listOf(away(date(3), date(8)))) { ranOn(today, it) }.away().isEmpty())

        // Wednesday 03-10 to Sunday 03-14 minus runs: a plan with a run Monday 03-15 and a session Tuesday 03-16 only.
        val gap = plan(listOf(workout(114, 14, listOf(easyMi(5.0))), workout(115, 15, session(3, tRep()))))
        val windowOnly = analyse(gap, listOf(away(date(9), date(13)))).away().single()
        assertEquals(setOf(115L), windowOnly.changes().keys)
        val easyOnly = plan(listOf(workout(114, 14, listOf(easyMi(5.0)))))
        assertTrue(analyse(easyOnly, listOf(away(date(9), date(13)))).away().isEmpty())
    }

    @Test
    fun `two stretches give two cards, each with its own fingerprint, and a NORMAL span none (AC 61, 78, 83)`() {
        val two = analyse(steady, listOf(away(date(14)), away(date(21)))).away()

        assertEquals(
            listOf(date(14), date(21)),
            two.map {
                it.revise.stretch.first
                    .toJavaLocalDate()
            },
        )
        assertNotEquals(two[0].fingerprint, two[1].fingerprint)

        val normal = analyse(steady, listOf(away(date(14), date(20), Availability.NORMAL)))
        assertTrue(normal.none { it.ruleId == RuleIds.AWAY || it.ruleId == RuleIds.LIMITED }, "$normal")
    }

    @Test
    fun `a rejected card stays hidden while its stretch and workouts read the same, and returns when either changes (AC 78)`() {
        val spans = listOf(away(date(14), date(16)))
        val card = analyse(steady, spans).away().single()
        val rejected = { input: AnalysisInput -> input.copy(rejectedFingerprints = setOf(card.fingerprint)) }

        assertTrue(analyse(steady, spans, configure = rejected).away().isEmpty())
        // A later analysis day changes nothing it compared.
        assertEquals(card.fingerprint, analyse(steady, spans, on = date(9)).away().single().fingerprint)
        // Its workout's text changed, or its days.
        val renamed = plan(steady.workouts.map { if (it.workout.id == 114L) it.workout.copy(name = "Renamed") else it.workout })
        assertEquals(1, analyse(renamed, spans, configure = rejected).away().size)
        assertEquals(1, analyse(steady, listOf(away(date(14), date(17))), configure = rejected).away().size)
    }

    @Test
    fun `an Away card is writable only on a plan RunningCoach revises, with its method known and its steps labelled (AC 75)`() {
        val spans = listOf(away(date(14), date(16)))
        for (revisable in Revisable.entries) {
            for (methodKnown in listOf(true, false)) {
                for (fullyLabelled in listOf(true, false)) {
                    val card =
                        analyse(steady, spans) { it.copy(revisable = revisable, methodKnown = methodKnown, fullyLabelled = fullyLabelled) }
                            .away()
                            .single()
                    val expected = revisable == Revisable.YES && methodKnown && fullyLabelled
                    assertEquals(expected, card.writable, "$revisable $methodKnown $fullyLabelled")
                    // Why it is advisory when the plan is not one RunningCoach revises; the rule's notice otherwise.
                    assertEquals(revisable.reason, card.advisoryReason, "$revisable")
                }
            }
        }
    }

    @Test
    fun `an Away card is advisory by default, and none shows while a rule 8 override is active (AC 75, 76)`() {
        val spans = listOf(away(date(14), date(16)))
        val card = analyse(steady, spans).away().single()

        assertFalse(card.writable)
        assertEquals(Revisable.NOT_BUILT_HERE.reason, card.advisoryReason)
        val injured = analyse(steady, spans) { it.copy(injuryReports = listOf(InjuryReport(today, "sore calf", null))) }
        assertTrue(injured.isNotEmpty() && injured.none { it.ruleId == RuleIds.AWAY }, "$injured")
    }

    @Test
    fun `rule 0 counts no day of an away stretch the record lists as missed (AC 74)`() {
        // A run every day but 10-16 Mar 2027; analysed on 18 Mar.
        val on = LocalDate.of(2027, 3, 18)
        val runs =
            generateSequence(on.minusWeeks(12)) { it.plusDays(1) }
                .takeWhile { it < on }
                .filter { it !in LocalDate.of(2027, 3, 10)..LocalDate.of(2027, 3, 16) }
                .map { RunActivity("a$it", it.atTime(7, 0).toKotlinLocalDateTime(), "Run", mi(5.0), 3000, 3000, false, null) }
                .toList()
        val daily = plan((17..30).map { workout(it.toLong(), it, listOf(easyMi(5.0))) })
        val recorded = PlanIntent(awayStretches = listOf(DateStretch(LocalDate.of(2027, 3, 10), LocalDate.of(2027, 3, 16))))

        fun rule0(intent: PlanIntent) =
            RulesEngine
                .analyse(input(daily, on).copy(activities = runs, goalTimeSec = GOAL_50_00, planIntent = intent))
                .filter { it.ruleId == RuleIds.rule(0) }

        assertTrue(rule0(PlanIntent.NONE).isNotEmpty())
        assertTrue(rule0(recorded).isEmpty())
    }

    @Test
    fun `a Race plan with a goal shows rule 0's goal line for a 6-28 day stretch before race day, moving it 1% a week (AC 214)`() {
        val race = date(27)

        fun card(
            last: Int,
            before: GoalBeforeLayoff? = null,
        ) = analyse(steady, listOf(away(date(9), date(last)))) {
            it.copy(raceDate = race.toKotlinLocalDate(), goalTimeSec = GOAL_50_00, goalBeforeLayoff = before)
        }.away().single()

        val fourteen = card(22)
        assertEquals(listOf("Goal 50:00 → 51:00"), fourteen.notes)
        assertEquals(
            GoalUpdate(3060, GoalBeforeLayoff(date(9).toKotlinLocalDate(), GOAL_50_00, date(22).toKotlinLocalDate())),
            fourteen.revise.goal,
        )

        val six = card(14)
        assertEquals(listOf("Goal 50:00 stays"), six.notes)
        assertNull(six.revise.goal)

        // A goal a layoff overlapping the stretch moved is moved again from the goal before it, never twice.
        val moved = card(22, GoalBeforeLayoff(date(10).toKotlinLocalDate(), 2950, date(20).toKotlinLocalDate()))
        assertEquals(listOf("Goal 50:00 → 50:09"), moved.notes)
        assertEquals(GoalUpdate(3009, GoalBeforeLayoff(date(9).toKotlinLocalDate(), 2950, date(22).toKotlinLocalDate())), moved.revise.goal)
    }

    @Test
    fun `a Race plan's card whose window runs into the peak or taper carries the later-race note, and Realign when realigned (AC 77)`() {
        // Race Sunday 03-28: its week starts 03-22, its peak week three weeks before, 03-01.
        val race = date(27)
        // Wednesday 03-10 to Friday 03-12; its 3-day window runs to Monday 03-15.
        val spans = listOf(away(date(9), date(11)))

        fun card(
            raceDate: LocalDate = race,
            on: List<CalendarSpan> = spans,
            configure: (AnalysisInput) -> AnalysisInput = { it },
        ) = analyse(steady, on) { configure(it.copy(raceDate = raceDate.toKotlinLocalDate())) }.away().single().revise

        // The peak week must start after the window's last day: Monday 03-22 plus a week, then the race's three weeks on.
        val note = LaterRaceNote(LocalDate.of(2027, 4, 18).toKotlinLocalDate())
        assertEquals(note, card().laterRace)
        assertFalse(card().realignOffered, "an external plan is not realigned")
        // The analysis sets what a plan is realigned from only for a plan that is realigned (COR-6).
        val realigned = { input: AnalysisInput -> input.copy(revisable = Revisable.YES, realignInput = REALIGN) }
        val revisable = card(configure = realigned)
        assertEquals(note to true, revisable.laterRace to revisable.realignOffered)
        assertFalse(card { it.copy(revisable = Revisable.YES) }.realignOffered, "a record without its run days is not realigned")

        // A window that ends before the peak week, a stretch with no window, and a plan with no race carry neither.
        val later = card(raceDate = race.plusWeeks(6), configure = realigned)
        assertEquals(null to false, later.laterRace to later.realignOffered)
        assertNull(card(on = listOf(away(date(9))), configure = realigned).laterRace)
        val base = card { realigned(it).copy(planIntent = PlanIntent(planType = PlanType.BASE)) }
        assertEquals(null to false, base.laterRace to base.realignOffered)
    }

    @Test
    fun `an Away card's later-race note reads the plan's stored taper, its peak that many weeks before race week (AC 77, TEST-3)`() {
        // Race Sunday 03-28, race week from 03-22; away Wednesday 03-10 to Friday 03-12, its 3-day window to Monday 03-15.
        val spans = listOf(away(date(9), date(11)))

        fun note(taperWeeks: Int?) =
            analyse(
                steady,
                spans,
            ) { it.copy(raceDate = date(27).toKotlinLocalDate(), planIntent = it.planIntent.copy(taperWeeks = taperWeeks)) }
                .away()
                .single()
                .revise.laterRace

        // A half's one taper week: its peak week of 03-08, two weeks out, must start after 03-15, so it races on 04-11.
        assertEquals(LaterRaceNote(LocalDate.of(2027, 4, 11).toKotlinLocalDate()), note(1))
        // A 10K's taper in race week alone: its peak week of 03-15, the week before race week, races on 04-04.
        assertEquals(LaterRaceNote(LocalDate.of(2027, 4, 4).toKotlinLocalDate()), note(0))
        // A plan that states no taper, as an external plan: the peak 3 weeks out.
        assertEquals(LaterRaceNote(LocalDate.of(2027, 4, 18).toKotlinLocalDate()), note(null))
    }

    @Test
    fun `past 28 days the goal line asks for a new race and moves nothing, and no goal, race or Race plan shows none (AC 216)`() {
        val race = date(27)
        val spans = listOf(away(date(9), date(37)))
        val goal = { input: AnalysisInput -> input.copy(raceDate = race.toKotlinLocalDate(), goalTimeSec = GOAL_50_00) }

        val long = analyse(steady, spans, configure = goal).away().single()
        assertEquals(listOf("Goal 50:00: choose a new race"), long.notes)
        assertNull(long.revise.goal)

        assertTrue(
            analyse(steady, spans) { it.copy(raceDate = race.toKotlinLocalDate()) }
                .away()
                .single()
                .notes
                .isEmpty(),
        )
        val base = { input: AnalysisInput -> goal(input).copy(planIntent = PlanIntent(planType = PlanType.BASE)) }
        assertTrue(
            analyse(steady, spans, configure = base)
                .away()
                .single()
                .notes
                .isEmpty(),
        )
        val afterRace = listOf(away(date(9), date(22)))
        assertTrue(
            analyse(steady, afterRace) { goal(it).copy(raceDate = date(8).toKotlinLocalDate()) }
                .away()
                .single()
                .notes
                .isEmpty(),
        )
    }

    @Test
    fun `the race is exempt - generated as without the stretch, capped days around it easy, and never on the card (AC 210)`() {
        val method = DanielsMethod()
        val raceDate = checkNotNull(PlanFixtures.spec(PlanFixtures.athleteRequest(method)).raceDate).toJavaLocalDate()
        // Thursday 9 days before the Saturday race to the Wednesday 3 days before it: 7 days.
        val stretch = DateStretch(raceDate.minusDays(9), raceDate.minusDays(3))
        val (with, without) =
            PlanFixtures.plans(
                PlanFixtures.athleteRequest(
                    method,
                    availability =
                        PlanFixtures.away(
                            stretch.first.toJavaLocalDate()..stretch.last.toJavaLocalDate(),
                        ),
                ),
            )

        val race = with.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(without.workouts.single { it.kind == WorkoutKind.RACE }, race)
        assertEquals(
            CheckStatus.PASS,
            PlanVerifier
                .preWrite(with, PlanFixtures.TODAY.toKotlinLocalDate())
                .checks
                .single { it.name == CheckNames.RACE_DATE }
                .status,
        )

        // The window's first half, at 50% of V_pre, the volume of the clean week before the stretch's.
        val unit = method.volumeUnit
        val vPre = PlanFixtures.plannedWeekVolume(with, race.weekIndex - 2, unit)
        val cap =
            GradedReturn.cap(GradedReturn.HALF_SHARE, vPre, with.spec.runsPerWeek, unit, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
        for (day in listOf(raceDate.minusDays(2), raceDate.minusDays(1))) {
            val runs = with.workouts.filter { it.date == day.toKotlinLocalDate() }
            assertTrue(runs.size <= 1, "$day $runs")
            runs.forEach { run ->
                val step = run.steps.single() as LeafStep
                assertEquals(Zone.E, WorkoutClassifier.leafZone(step), "$day")
                assertTrue(run.volume <= cap + 1e-6, "$day ${run.volume} over $cap")
            }
        }

        val spans = listOf(away(stretch.first.toJavaLocalDate(), stretch.last.toJavaLocalDate()))
        val card = PlanFixtures.analyse(without, without.intent, spans = spans).single { it.ruleId == RuleIds.AWAY }
        val raceId = without.written().single { it.day == race.day }.id
        assertTrue(card.revise.ops.none { it.workoutId == raceId }, "${card.revise.ops}")
        assertTrue(card.planDiff.none { it.label == formatDisplayDate(raceDate) }, "${card.planDiff}")
        assertTrue(card.planDiff.isNotEmpty())
    }

    @Test
    fun `a weekday-limited date is no limited day - no Limited card, no lost down week, no stored stretch, no exemption (AC 233)`() {
        val method = DanielsMethod()
        val request = PlanFixtures.athleteRequest(method, downWeekEvery = 3)
        val limited = PlanFixtures.generate(request.copy(limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to 1800)))
        val plain = PlanFixtures.generate(request)
        val intent = limited.intent

        assertTrue(PlanFixtures.analyse(limited, intent).none { it.ruleId == RuleIds.LIMITED })
        assertTrue(intent.downWeekIndexes.isNotEmpty())
        assertEquals(plain.intent.downWeekIndexes, intent.downWeekIndexes)
        assertEquals(mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to 1800), intent.limitedWeekdays)
        assertTrue(intent.awayStretches.isEmpty() && intent.limitedStretches.isEmpty() && intent.cappedStretches.isEmpty(), "$intent")
        val spec = limited.spec
        assertEquals(
            intent.downWeekIndexes + intent.downWeekIndexes.map { it + 1 },
            intent.exemptWeekIndexes(spec.folderStart, spec.startDate),
        )
    }
}
