package com.runningcoach.ui

import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.RealignInput
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.syntheticSuggestion
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The Realign card's chart, verdict and review sheet, and the Away card's review sheet, as RealignWeeks.kt derives them. */
class RealignWeeksTest {
    // Thursday 10 Dec 2026 and the Monday of its week.
    private val thursday = LocalDate.of(2026, 12, 10)
    private val monday = LocalDate.of(2026, 12, 7)

    private fun workout(
        date: LocalDate,
        title: String,
        miles: Double,
        zone: Zone = Zone.E,
    ) = DatedWorkout(date, ChipWorkout(title, zone), miles * METERS_PER_MILE)

    // Three weeks now: 10, 20 and 30 mi; realigned: 8 mi, nothing while away, then 30 mi with a different session.
    private val current =
        listOf(
            workout(thursday, "Easy 10 mi", 10.0),
            workout(monday.plusWeeks(1).plusDays(2), "2 × 15 min T", 20.0, Zone.T),
            workout(monday.plusWeeks(2).plusDays(3), "5 × 1000 m I", 30.0, Zone.I),
        )
    private val proposed =
        listOf(
            workout(thursday, "Easy 8 mi", 8.0),
            workout(monday.plusWeeks(2).plusDays(3), "4 × 1000 m T", 30.0, Zone.T),
        )

    private fun weeks() =
        realignWeeks(
            current,
            proposed,
            thursday,
            { if (it == monday.plusWeeks(2)) PlanPhaseName.PEAK else null },
            listOf(DateStretch(monday.plusWeeks(1).plusDays(1), monday.plusWeeks(1).plusDays(2))),
        )

    @Test
    fun `the chart's weeks run from the first day's Monday, each in its phase, away when the stretch empties it`() {
        val weeks = weeks()

        assertEquals(listOf(monday, monday.plusWeeks(1), monday.plusWeeks(2)), weeks.map { it.monday })
        assertEquals(listOf(PlanPhaseName.BASE, PlanPhaseName.BASE, PlanPhaseName.PEAK), weeks.map { it.phase })
        // Two days away mark a week only when the realigned week is empty.
        assertEquals(listOf(false, true, false), weeks.map { it.away })
        assertEquals(listOf(10.0, 20.0, 30.0), weeks.map { it.nowVolume / METERS_PER_MILE })
        assertEquals(listOf(8.0, 0.0, 30.0), weeks.map { it.proposedVolume / METERS_PER_MILE })
        val fourDays = realignWeeks(current, proposed, thursday, awayStretches = listOf(DateStretch(monday, monday.plusDays(3))))
        assertEquals(true, fourDays.first().away)
    }

    @Test
    fun `the biggest changes are the weeks moving most, in date order, with the workouts they drop and add`() {
        val changes = biggestChanges(weeks(), count = 2)

        assertEquals(listOf(monday, monday.plusWeeks(1)), changes.map { it.week.monday })
        assertEquals(listOf("Easy 10 mi") to listOf("Easy 8 mi"), changes[0].removed.map { it.title } to changes[0].added.map { it.title })
        assertEquals(
            listOf("2 × 15 min T") to emptyList<String>(),
            changes[1].removed.map { it.title } to changes[1].added.map { it.title },
        )
        // A week whose volume holds is no change, whatever its workouts.
        assertEquals(2, biggestChanges(weeks()).size)
        assertEquals(
            listOf(ChipWorkout("b")) to listOf(ChipWorkout("c")),
            chipChanges(listOf(ChipWorkout("a"), ChipWorkout("b")), listOf(ChipWorkout("a"), ChipWorkout("c"))),
        )
    }

    @Test
    fun `the review lists each replaced day and what the realigned plan adds`() {
        val days = replacedDays(weeks())

        assertEquals(listOf("Thu 10 Dec", "Wed 16 Dec", "Thu 24 Dec"), days.map { it.label })
        assertEquals(emptyList(), days[1].proposed)
        assertEquals(AddedWorkouts(2, thursday, monday.plusWeeks(2).plusDays(3)), addedWorkouts(weeks()))
        assertNull(addedWorkouts(emptyList()))
    }

    @Test
    fun `the verdict names the peak, the race kept or moved and the goal`() {
        val chart =
            RealignChart(
                title = "Realign Spring Half from tomorrow",
                weeks = weeks(),
                unit = VolumeUnit.DISTANCE_M,
                ceiling = null,
                firstDay = thursday,
                raceDate = LocalDate.of(2027, 3, 21),
                raceBefore = LocalDate.of(2027, 3, 21),
                goalBefore = 6300,
                goalAfter = 6363,
            )

        assertEquals(
            listOf("Peak" to "30.0 → 30.0 mi", "Race" to "Sun 21 Mar, unchanged", "Goal" to "1:45:00 → 1:46:03"),
            realignVerdict(chart, Units.MILES),
        )
        assertEquals(
            "Race" to "Sun 28 Mar, moved from Sun 21 Mar",
            realignVerdict(chart.copy(raceDate = LocalDate.of(2027, 3, 28)), Units.MILES)[1],
        )
        val review = realignReview(chart, "Alex Rivera")
        assertEquals("Apply the realigned plan to Alex Rivera's calendar?", reviewTitle(review))
        assertEquals("Realign · review before applying", reviewCaption(review))
        assertEquals("Apply to Alex's calendar", applyLabel(review))
        assertEquals(6300 to 6363, review.goal)
        assertEquals("Apply to the athlete's calendar", applyLabel(review.copy(athleteName = null)))
        assertEquals("Adds 2 workouts from Thu 10 Dec to Thu 24 Dec.", addsText(review.adds!!))
    }

    @Test
    fun `a time plan's verdict gives its peak in minutes`() {
        val week = RealignWeek(monday, listOf(DatedWorkout(monday, ChipWorkout("Easy"), 3600.0)), emptyList(), PlanPhaseName.BASE, false)
        val chart = RealignChart("Realign", listOf(week), VolumeUnit.TIME_SEC, null, monday, null, null, null, null)

        assertEquals(listOf("Peak" to "60 → 0 min"), realignVerdict(chart, Units.MILES))
        assertEquals("90 → 45 min", volumeChange(VolumeUnit.TIME_SEC, 5400.0, 2700.0, Units.MILES))
    }

    /** The applied plan, a Daniels 10K plan from the default start; the realigned one starts on [today], a Thursday. */
    private val applied: GeneratedPlan = PlanFixtures.generate(PlanFixtures.request(DanielsMethod(), weeks = 14))
    private val today: LocalDate =
        applied.spec.startDate
            .plusWeeks(3)
            .with(DayOfWeek.THURSDAY)
    private val realigned: GeneratedPlan =
        PlanFixtures.generate(PlanFixtures.request(DanielsMethod(), weeks = 14).copy(startDate = today))

    /** The analysis of [applied] on [today], with the athlete's calendar [spans], the [ran] runs and their [realign] record. */
    private fun input(
        spans: List<CalendarSpan> = emptyList(),
        ran: List<RunActivity> = emptyList(),
        realign: RealignInput? = null,
    ) = AnalysisInput(
        today = today,
        plan =
            WorkoutClassifier.classify(
                applied.previewFolder,
                applied.written(),
                applied.spec.method,
                applied.spec.raceDate,
                requestedStartDate = applied.spec.startDate,
            ),
        methodKnown = true,
        runsPerWeek = applied.spec.runsPerWeek,
        volumeCeiling = VOLUME_CEILING,
        activities = ran,
        activitiesFrom = today.minusWeeks(4),
        wellness = emptyList(),
        injuryReports = emptyList(),
        anchorVdot = null,
        thresholdPaceSetting = null,
        raceDate = applied.spec.raceDate,
        completedWorkouts = emptyList(),
        rejectedFingerprints = emptySet(),
        calendarSpans = spans,
        goalTimeSec = GOAL_SEC,
        realignInput = realign,
    )

    private fun proposal(
        plan: GeneratedPlan? = realigned,
        shifted: AnalysedPlan? = null,
    ) = RealignProposal(
        plan?.let(RealignedPlan::Rebuilt) ?: shifted?.let(RealignedPlan::Shifted),
        PlanIntent.NONE,
        emptyList(),
        emptyList(),
        emptyList(),
        null,
        plan?.spec?.raceDate,
        emptyList(),
        null,
        null,
    )

    @Test
    fun `the chart sets each week in the realigned plan's phase for it, a lead-in week included, from today`() {
        assertEquals(DayOfWeek.THURSDAY, realigned.spec.startDate.dayOfWeek, "the realigned plan has a lead-in week")

        val chart = assertNotNull(realignChart(input(), proposal()))

        assertEquals("Realign ${applied.previewFolder.name} from today", chart.title)
        assertEquals(today, chart.firstDay)
        assertEquals(mondayOnOrBefore(today), chart.weeks.first().monday)
        // Every realigned workout sits in a chart week of its own plan week's phase.
        val phases = realigned.weeks.associate { it.index to (it.phase ?: PlanPhaseName.BASE) }
        for (w in realigned.workouts) {
            val week = chart.weeks.single { it.monday == mondayOnOrBefore(w.date) }
            assertEquals(phases.getValue(w.weekIndex), week.phase, "${w.date}")
        }
        assertEquals(realigned.workouts.size, chart.weeks.sumOf { it.proposed.size })
        assertEquals(applied.workouts.count { it.date >= today }, chart.weeks.sumOf { it.now.size })
        assertEquals(VOLUME_CEILING, chart.ceiling)
        assertEquals(GOAL_SEC, chart.goalBefore)
        assertEquals(GOAL_SEC, chart.goalAfter)
    }

    @Test
    fun `once today's run is done the chart starts tomorrow, and the record's peak ceiling wins over the volume ceiling`() {
        val run = RunActivity("a1", today.atTime(7, 0), "Run", 5 * METERS_PER_MILE, 2700, 2700, false, null)
        val record = RealignInput(null, setOf(DayOfWeek.TUESDAY), DayOfWeek.SUNDAY, PEAK_CEILING, null)

        val chart = assertNotNull(realignChart(input(ran = listOf(run), realign = record), proposal()))

        assertEquals("Realign ${applied.previewFolder.name} from tomorrow", chart.title)
        assertEquals(today.plusDays(1), chart.firstDay)
        assertEquals(PEAK_CEILING, chart.ceiling)
    }

    @Test
    fun `a shifted plan is drawn when there is no generated one, and only unavailable or away spans mark a week away`() {
        val shifted = input().plan
        val week = mondayOnOrBefore(today).plusWeeks(2)
        val span = { kind: SpanKind, availability: Availability, first: LocalDate ->
            CalendarSpan(1, kind, first, first.plusDays(6), "Synthetic", null, availability)
        }
        val spans =
            listOf(
                span(SpanKind.SICK, Availability.LIMITED, week),
                span(SpanKind.HOLIDAY, Availability.UNAVAILABLE, week.plusWeeks(1)),
                span(SpanKind.AWAY, Availability.LIMITED, week.plusWeeks(2)),
            )

        val chart = assertNotNull(realignChart(input(spans), proposal(plan = null, shifted = shifted)))

        assertEquals(shifted?.workouts?.count { it.date >= mondayOnOrBefore(today) }, chart.weeks.sumOf { it.proposed.size })
        assertEquals(
            listOf(false, true, true),
            (0L..2L).map { n -> chart.weeks.single { it.monday == week.plusWeeks(n) }.away },
        )
        assertNull(realignChart(input().copy(plan = null), proposal()))
    }

    @Test
    fun `an Away card's review sheet names the goal only when it moves, and lists each changed day`() {
        val diff = listOf(PlanDiffLine("Sat 12 Dec", "5 × 1000 m I", null), PlanDiffLine("Wed 16 Dec", "2 × 15 min T", "Easy 8.0 mi"))
        val stretch = DateStretch(thursday, thursday.plusDays(3))
        val card = { goal: GoalUpdate? ->
            syntheticSuggestion(RuleIds.AWAY, action = SuggestionAction.ReviseForAway(stretch, emptyList(), goal)).copy(planDiff = diff)
        }
        val moved = GoalUpdate(GOAL_SEC + 63, GoalBeforeLayoff(thursday, GOAL_SEC))

        val review = awayReview(card(moved), GOAL_SEC, "Alex Rivera")

        assertEquals(GOAL_SEC to GOAL_SEC + 63, review.goal)
        assertEquals("Apply the revised plan to Alex Rivera's calendar?", reviewTitle(review))
        assertEquals(
            listOf(
                DayChange("Sat 12 Dec", listOf(ChipWorkout("5 × 1000 m I")), emptyList()),
                DayChange("Wed 16 Dec", listOf(ChipWorkout("2 × 15 min T")), listOf(ChipWorkout("Easy 8.0 mi"))),
            ),
            review.days,
        )
        assertNull(awayReview(card(null), GOAL_SEC, null).goal)
        assertNull(awayReview(card(moved.copy(goalSec = GOAL_SEC)), GOAL_SEC, null).goal, "a goal moved to itself does not move")
        assertNull(awayReview(card(moved), null, null).goal)
        assertEquals(emptyList(), awayReview(null, GOAL_SEC, null).days)
    }

    @Test
    fun `QA-5 a revision's review says what it changes and that the plan is rewritten, counting the workouts it replaces`() {
        val stretch = DateStretch(thursday, thursday.plusDays(6))
        val removed = (12..16).map { PlanDiffLine(formatDisplayDate(LocalDate.of(2027, 1, it)), "Easy 6.5 mi", null) }
        val eased = (19..23).map { PlanDiffLine(formatDisplayDate(LocalDate.of(2027, 1, it)), "Easy 6.3 mi", "Easy 3.4 mi") }
        val card = syntheticSuggestion(RuleIds.AWAY, action = SuggestionAction.ReviseForAway(stretch, emptyList(), null))
        val info = ReplaceInfo("Half marathon · Mar 2027", 80, LocalDate.of(2026, 12, 5))

        val review = awayReview(card.copy(planDiff = removed + eased), null, "Alex Rivera")

        assertEquals(
            "Removes 5 workouts and eases 5; the plan is rewritten in intervals.icu from Sat 5 Dec (80 planned workouts replaced).",
            reviewDeletionText(info, REVISION_REPLACES, review),
        )
        assertEquals("Removes 1 workout", awayChanges(removed.take(1)))
        assertEquals("Eases 2 workouts", awayChanges(eased.take(2)))
        assertNull(awayChanges(emptyList()))
        assertEquals(
            "The plan is rewritten in intervals.icu from Sat 5 Dec (1 planned workout replaced).",
            reviewDeletionText(info.copy(futureWorkoutEventCount = 1), REALIGN_REPLACES, realignReview(null, null)),
        )
        assertEquals(
            "Removes 1 workout; the plan is rewritten in intervals.icu. $OLD_WORKOUTS_KEPT_NO_TIMEZONE",
            revisionReplaceText(info.copy(deleteFrom = null), "Removes 1 workout"),
        )
        // A new plan keeps the replace wording.
        assertEquals(replacePlanText(info, NEW_PLAN_REPLACES), reviewDeletionText(info, NEW_PLAN_REPLACES, ReplaceReview()))
        // QA-28: the days read in the short form the realigned plan's days use, which fits the sheet's day column.
        assertEquals("Tue 12 Jan", review.days.first().label)
    }

    @Test
    fun `QA-26 the Realign card's lead is one line, keeping the race only for a Race plan`() {
        assertEquals(
            "Rebuilds the plan from its next day to fit your current fitness, keeping its race and rebuilding its taper.",
            realignText(true),
        )
        assertEquals("Rebuilds the plan from its next day to fit your current fitness.", realignText(false))
    }

    private companion object {
        const val GOAL_SEC = 2700
        const val VOLUME_CEILING = 80_000.0
        const val PEAK_CEILING = 70_000.0
    }
}
