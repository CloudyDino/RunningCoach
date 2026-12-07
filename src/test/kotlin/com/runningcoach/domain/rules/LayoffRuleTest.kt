package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RuleFixtures
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A run hand-repaced this much slower than the plan's easy band.
private const val OWN_PACE_OFFSET_SEC = 20.0

// A 52:00 goal, in seconds.
private const val GOAL_52_00 = 3120

/** What accepting [this] stores as the plan's goal, if it is a goal card with a goal to move. */
private val Suggestion.goalUpdate: GoalUpdate? get() = (action as? SuggestionAction.StoreGoal)?.update

class LayoffRuleTest {
    // Before the break: 5 mi (50 min) every Monday, Wednesday, Friday and Sunday, so each complete week is 20 mi or
    // 200 min over 4 runs. The last run is Wednesday 2027-03-03; the gap starts the next day.
    private val preFrom = LocalDate.of(2027, 1, 4)
    private val lastRun = LocalDate.of(2027, 3, 3)
    private val layoffStart = lastRun.plusDays(1)
    private val runDays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY, DayOfWeek.SUNDAY)

    private fun run(
        date: LocalDate,
        distanceM: Double? = mi(5.0),
    ) = RunActivity("a$date", date.atTime(7, 0).toKotlinLocalDateTime(), "Run", distanceM, 3000, 3000, false, null)

    private val preBreak =
        generateSequence(preFrom) { it.plusDays(1) }
            .takeWhile { it <= lastRun }
            .filter { it.dayOfWeek in runDays }
            .map { run(it) }
            .toList()

    private fun gapEnd(gap: Int): LocalDate = lastRun.plusDays(gap.toLong())

    /** The pre-break runs, a [gap]-day break, then a run on each of the [runsAfter] days after it. */
    private fun activities(
        gap: Int,
        runsAfter: Int,
    ) = preBreak + (1..runsAfter).map { run(gapEnd(gap).plusDays(it.toLong())) }

    // An easy 4 mi run every day from 2027-03-11 (day 10) to 2027-04-10 (day 40); ids are days.
    private val daniels = plan((10..40).map { workout(it.toLong(), it, listOf(easyMi(4.0))) })

    private fun analyse(
        activities: List<RunActivity>,
        today: LocalDate,
        plan: AnalysedPlan = daniels,
        activitiesFrom: LocalDate = preFrom,
        spans: List<CalendarSpan> = emptyList(),
        goal: Int? = null,
        goalBefore: GoalBeforeLayoff? = null,
        intent: PlanIntent = PlanIntent.NONE,
    ) = RulesEngine
        .analyse(
            input(plan, today).copy(
                activities = activities,
                activitiesFrom = activitiesFrom.toKotlinLocalDate(),
                runsPerWeek = 4,
                calendarSpans = spans,
                goalTimeSec = goal,
                goalBeforeLayoff = goalBefore,
                planIntent = intent,
            ),
        ).filter { it.ruleId == RuleIds.rule(0) }

    private fun List<Suggestion>.targeted() = filter { it.targetWorkoutId != null }

    private fun List<Suggestion>.goal() = single { it.targetWorkoutId == null }

    private fun distances(suggestions: List<Suggestion>) =
        suggestions.targeted().associate { checkNotNull(it.targetWorkoutId) to checkNotNull(afterLeaves(it).single().distanceM) }

    @Test
    fun `a 6+ day gap, ongoing or recently ended, makes every run in the return window from today one easy step (AC 38)`() {
        // Ended: 10 days, 03-04 to 03-13, runs again from 03-14; window 03-14 to 03-23, clipped to today 03-17.
        val ended = analyse(activities(10, 3), LocalDate.of(2027, 3, 17))
        assertEquals((16L..22L).toList(), ended.targeted().map { it.targetWorkoutId })

        // Ongoing: no run from 03-04 through yesterday 03-11, so 8 days; window 03-12 to 03-19.
        val ongoing = analyse(preBreak, LocalDate.of(2027, 3, 12))
        assertEquals((11L..18L).toList(), ongoing.targeted().map { it.targetWorkoutId })

        // A 10-day gap ending 03-13 has a window through 03-23; from 03-24 on it is over.
        assertTrue(analyse(activities(10, 10), LocalDate.of(2027, 3, 24)).isEmpty())
        // On 03-23, the window's last day, it still applies.
        assertEquals(listOf(22L), analyse(activities(10, 9), LocalDate.of(2027, 3, 23)).targeted().map { it.targetWorkoutId })

        (ended + ongoing).targeted().forEach { s ->
            val step = afterLeaves(s).single()
            assertEquals(StepLabels.EASY, step.label)
            assertEquals(StepIntensity.ACTIVE, step.intensity)
        }
    }

    @Test
    fun `return runs cap at 50 then 75 percent of pre-break weekly volume per run, rounded down (AC 39)`() {
        // Ended 10-day gap: 03-14 to 03-18 at 20 mi × 0.50 / 4 = 2.5 mi, then 20 × 0.75 / 4 = 3.75 → 3.7 mi.
        val ended = distances(analyse(activities(10, 3), LocalDate.of(2027, 3, 17)))
        (16L..17L).forEach { assertEquals(mi(2.5), ended.getValue(it), 1e-6) }
        (18L..22L).forEach { assertEquals(mi(3.7), ended.getValue(it), 1e-6) }

        // Ongoing 8-day gap: first ceil(8/2) = 4 days, 03-12 to 03-15, at the half cap.
        val ongoing = distances(analyse(preBreak, LocalDate.of(2027, 3, 12)))
        (11L..14L).forEach { assertEquals(mi(2.5), ongoing.getValue(it), 1e-6) }
        (15L..18L).forEach { assertEquals(mi(3.7), ongoing.getValue(it), 1e-6) }

        // Odd 7-day gap: ceil(7/2) = 4 days, 03-11 to 03-14, at the half cap.
        val odd = distances(analyse(activities(7, 1), gapEnd(7).plusDays(1)))
        (10L..13L).forEach { assertEquals(mi(2.5), odd.getValue(it), 1e-6) }
        (14L..16L).forEach { assertEquals(mi(3.7), odd.getValue(it), 1e-6) }

        // Singles: 200 min weeks give 25 min, then 37.5 → 37 whole minutes.
        val singles = plan((10..40).map { workout(it.toLong(), it, listOf(easyMin(40))) }, SINGLES)
        val minutes =
            analyse(activities(10, 3), LocalDate.of(2027, 3, 17), singles)
                .targeted()
                .associate { it.targetWorkoutId to afterLeaves(it).single().durationSec }
        assertEquals(25 * 60, minutes[16L])
        assertEquals(37 * 60, minutes[18L])
    }

    @Test
    fun `a layoff over 28 days caps return runs at 33, 50 then 75 percent, floored, with no strides (AC 231)`() {
        // No run from 03-04 through 04-07, 35 days; the window is 04-08 (day 38) to 05-12 (day 72).
        val today = LocalDate.of(2027, 4, 8)
        val long = plan((38..80).map { workout(it.toLong(), it, listOf(easyMi(4.0))) })

        val suggestions = analyse(preBreak, today, long).targeted()

        // 20 mi × 0.33 / 4 = 1.65 → 1.6 mi; × 0.50 / 4 = 2.5 mi; × 0.75 / 4 = 3.75 → 3.7 mi.
        val expected = (38L..49L).associateWith { 1.6 } + (50L..61L).associateWith { 2.5 } + (62L..72L).associateWith { 3.7 }
        assertEquals(expected.keys, distances(suggestions).keys)
        distances(suggestions).forEach { (id, distance) -> assertEquals(mi(expected.getValue(id)), distance, 1e-6, "workout $id") }
        val percents = mapOf(1.6 to "(33% of", 2.5 to "(50% of", 3.7 to "(75% of")
        suggestions.forEach { s ->
            val percent = percents.getValue(expected.getValue(checkNotNull(s.targetWorkoutId)))
            assertTrue(percent in s.reason, s.reason)
            assertTrue(afterLeaves(s).single().label == StepLabels.EASY, "${afterLeaves(s)}")
        }
    }

    @Test
    fun `rule 0 keeps a run's own easy pace when it differs from the plan's usual one`() {
        val today = LocalDate.of(2027, 3, 17)
        val target = checkNotNull(analyse(activities(10, 3), today).targeted().first().targetWorkoutId)
        val own = PaceBand(D_BANDS.e.fastSecPerMi + OWN_PACE_OFFSET_SEC, D_BANDS.e.slowSecPerMi + OWN_PACE_OFFSET_SEC)
        val plan =
            plan(
                (10..40).map {
                    val step = easyMi(4.0)
                    workout(it.toLong(), it, listOf(if (it.toLong() == target) step.copy(pace = own) else step))
                },
            )

        val suggestions = analyse(activities(10, 3), today, plan).targeted()

        assertEquals(D_BANDS.e, plan.paces[Zone.E])
        assertTrue(afterLeaves(suggestions.single { it.targetWorkoutId == target }).all { it.pace == own })
        assertTrue(suggestions.filter { it.targetWorkoutId != target }.all { s -> afterLeaves(s).all { it.pace == D_BANDS.e } })
    }

    @Test
    fun `rule 0 keeps the easy pace band and changes no band (AC 40)`() {
        val suggestions = analyse(activities(10, 3), LocalDate.of(2027, 3, 17)).targeted()

        assertTrue(suggestions.isNotEmpty())
        suggestions.forEach { s -> afterLeaves(s).forEach { assertEquals(D_BANDS.e, it.pace) } }
        assertEquals(D_BANDS.e, daniels.paces[Zone.E])
    }

    @Test
    fun `the goal card moves the goal 1 percent per full week missed, or asks for a new race past 28 days (AC 41)`() {
        fun goal(gap: Int) = goalCard(gap, GOAL_52_00)

        assertEquals("keep the race goal", goal(6).proposedValue)
        assertEquals("52:31", goal(10).proposedValue)
        assertEquals("53:34", goal(21).proposedValue)
        assertEquals("54:05", goal(28).proposedValue)
        assertEquals("choose a new race", goal(29).proposedValue)
        assertEquals("choose a new race", goal(35).proposedValue)
        assertNotNull(goal(10).currentValue)
    }

    /** The goal card for a [gap]-day layoff two days after it, the plan's goal being [goal] (moved from [goalBefore]). */
    private fun goalCard(
        gap: Int,
        goal: Int?,
        goalBefore: GoalBeforeLayoff? = null,
    ) = analyse(activities(gap, 1), gapEnd(gap).plusDays(2), goal = goal, goalBefore = goalBefore).goal()

    @Test
    fun `with a goal the card shows the goal moved 1 percent per full week missed and its goal update is the moved goal (§0d AC 84)`() {
        val card = goalCard(10, GOAL_52_00)

        assertEquals(
            "Goal 52:00 → 52:31, 1 full week missed (10 days, Thu 4 Mar to Sat 13 Mar). Pace bands stay as they are.",
            card.reason,
        )
        assertEquals("Goal 52:00", card.currentValue)
        assertEquals("52:31", card.proposedValue)
        assertEquals(
            GoalUpdate(3151, GoalBeforeLayoff(layoffStart.toKotlinLocalDate(), GOAL_52_00, gapEnd(10).toKotlinLocalDate())),
            card.goalUpdate,
        )
        assertTrue(card.writable)
    }

    @Test
    fun `the moved goal is rounded half-up to the whole second and shown as h_mm_ss from an hour (§0d AC 84)`() {
        // 52:30 × 1.01 = 53:01.5, up to 53:02; 52:29 × 1.01 = 53:00.49, down to 53:00.
        assertEquals(3182, goalCard(10, 3150).goalUpdate?.goalSec)
        assertEquals(3180, goalCard(10, 3149).goalUpdate?.goalSec)
        // 54:10 × 1.01 = 54:41.5, up to 54:42 (3283); half-to-even rounding would give 54:41 (3282).
        assertEquals(3283, goalCard(10, 3250).goalUpdate?.goalSec)
        // 1:27:40 × 1.03 = 1:30:17.8, up to 1:30:18.
        val hours = goalCard(21, 5260)
        assertEquals("Goal 1:27:40", hours.currentValue)
        assertEquals("1:30:18", hours.proposedValue)
        assertTrue(hours.reason.startsWith("Goal 1:27:40 → 1:30:18, 3 full weeks missed"), hours.reason)
    }

    @Test
    fun `an accepted goal is moved again only for the weeks missed since, from the goal before the layoff (§0d AC 85)`() {
        val accepted = checkNotNull(goalCard(10, GOAL_52_00).goalUpdate)

        val again = goalCard(10, accepted.goalSec, accepted.from)
        assertNull(again.goalUpdate)
        assertFalse(again.writable)
        assertTrue(again.reason.startsWith("Goal 52:31 stays, 1 full week missed"), again.reason)

        // Still out on day 14 of the same layoff: 2% of 52:00 in all, not 1% on top of 52:31.
        val longer = analyse(preBreak, lastRun.plusDays(15), goal = accepted.goalSec, goalBefore = accepted.from).goal()
        assertEquals(
            GoalUpdate(3182, GoalBeforeLayoff(layoffStart.toKotlinLocalDate(), GOAL_52_00, lastRun.plusDays(14).toKotlinLocalDate())),
            longer.goalUpdate,
        )
        assertTrue(longer.reason.startsWith("Goal 52:31 → 53:02, 2 full weeks missed"), longer.reason)
    }

    @Test
    fun `a goal set for an earlier layoff moves from the goal as it stands`() {
        val earlier = GoalBeforeLayoff(layoffStart.minusMonths(2).toKotlinLocalDate(), 3000)

        assertEquals(
            GoalUpdate(3151, GoalBeforeLayoff(layoffStart.toKotlinLocalDate(), GOAL_52_00, gapEnd(10).toKotlinLocalDate())),
            goalCard(10, GOAL_52_00, earlier.copy(layoffLast = layoffStart.minusDays(1).toKotlinLocalDate())).goalUpdate,
        )
        assertEquals(
            GoalUpdate(3151, GoalBeforeLayoff(layoffStart.toKotlinLocalDate(), GOAL_52_00, gapEnd(10).toKotlinLocalDate())),
            goalCard(10, GOAL_52_00, earlier).goalUpdate,
        )
    }

    @Test
    fun `a goal moved for a layoff is not moved again when a span added later makes that layoff start earlier`() {
        val accepted = checkNotNull(goalCard(10, GOAL_52_00).goalUpdate)
        // Ill since Monday 1 March, while still running on the 1st and 3rd: the layoff now runs 1–13 March, 13 days.
        val sick = listOf(span(SpanKind.SICK, lastRun.minusDays(2), lastRun))

        val again =
            analyse(
                activities(10, 1),
                gapEnd(10).plusDays(2),
                spans = sick,
                goal = accepted.goalSec,
                goalBefore = accepted.from,
            ).goal()

        assertTrue(again.reason.startsWith("Goal 52:31 stays, 1 full week missed (13 days, Mon 1 Mar to Sat 13 Mar)"), again.reason)
        assertNull(again.goalUpdate)
    }

    @Test
    fun `past four weeks or under a full week a set goal has nothing to accept`() {
        val newRace = goalCard(29, GOAL_52_00)
        assertEquals("choose a new race", newRace.proposedValue)
        assertNull(newRace.goalUpdate)
        // Day 28 is still four full weeks: 52:00 × 1.04 = 54:04.8, up to 54:05.
        assertEquals(3245, goalCard(28, GOAL_52_00).goalUpdate?.goalSec)

        val short = goalCard(6, GOAL_52_00)
        assertTrue(short.reason.startsWith("Goal 52:00 stays, 0 full weeks missed"), short.reason)
        assertNull(short.goalUpdate)
    }

    @Test
    fun `with no goal there is no goal card, while the return-to-volume runs stay`() {
        val result = analyse(activities(10, 3), LocalDate.of(2027, 3, 17))

        assertTrue(result.isNotEmpty())
        assertTrue(result.all { it.targetWorkoutId != null }, "$result")
        assertTrue(result.none { it.goalUpdate != null || "goal" in it.reason }, "$result")
    }

    @Test
    fun `with a goal set the goal card is still produced next to the return-to-volume runs`() {
        val result = analyse(activities(10, 3), LocalDate.of(2027, 3, 17), goal = GOAL_52_00)

        assertTrue(result.targeted().isNotEmpty())
        assertEquals(3151, result.goal().goalUpdate?.goalSec)
    }

    @Test
    fun `with no goal and no pre-break week the one advisory says nothing of a goal`() {
        val from = LocalDate.of(2027, 3, 1)
        val runs = listOf(run(from), run(lastRun), run(gapEnd(10).plusDays(1)))

        val card = analyse(runs, LocalDate.of(2027, 3, 17), activitiesFrom = from).single()

        assertFalse("goal" in card.reason, card.reason)
        assertEquals("easy running only for 10 days", card.proposedValue)
        assertNull(card.action)
        assertFalse(card.writable)
    }

    @Test
    fun `with no pre-break week a set goal gets its own card after the advisory`() {
        val from = LocalDate.of(2027, 3, 1)
        val runs = listOf(run(from), run(lastRun), run(gapEnd(10).plusDays(1)))

        val result = analyse(runs, LocalDate.of(2027, 3, 17), activitiesFrom = from, goal = GOAL_52_00)

        assertEquals(2, result.size)
        assertFalse("goal" in result.first().reason, result.first().reason)
        assertNull(result.first().goalUpdate)
        assertEquals(3151, result.last().goalUpdate?.goalSec)
    }

    @Test
    fun `a 5 day gap produces no rule 0 suggestion (AC 42)`() {
        assertTrue(analyse(activities(5, 1), gapEnd(5).plusDays(2)).isEmpty())
        assertTrue(analyse(preBreak, lastRun.plusDays(6)).isEmpty())
    }

    @Test
    fun `with no complete week before the gap, rule 0 gives exactly one advisory naming the gap (AC 43)`() {
        val from = LocalDate.of(2027, 3, 1)
        val result = analyse(listOf(run(from), run(lastRun), run(gapEnd(10).plusDays(1))), LocalDate.of(2027, 3, 17), activitiesFrom = from)

        assertEquals(1, result.size)
        assertNull(result.single().targetWorkoutId)
        assertFalse(result.single().writable)
        assertTrue("10" in result.single().reason)
    }

    @Test
    fun `QA-13 rule 0's caps, goal card and advisory state dates as Sat 13 Mar, never ISO`() {
        // 10 days, Thu 4 to Sat 13 Mar, runs again from Sun 14 Mar; the return window runs through Tue 23 Mar.
        val today = LocalDate.of(2027, 3, 17)
        val capped = analyse(activities(10, 3), today, goal = GOAL_52_00)
        val from = LocalDate.of(2027, 3, 1)
        val advisory = analyse(listOf(run(from), run(lastRun), run(gapEnd(10).plusDays(1))), today, activitiesFrom = from)
        val iso = Regex("""\d{4}-\d{2}-\d{2}""")

        assertTrue(capped.targeted().all { "easy running only through Tue 23 Mar" in it.reason }, capped.first().reason)
        assertTrue("Thu 4 Mar to Sat 13 Mar" in capped.goal().reason, capped.goal().reason)
        assertTrue("Thu 4 Mar to Sat 13 Mar" in advisory.single().reason, advisory.single().reason)
        assertEquals(emptyList(), (capped + advisory).map { it.reason }.filter { iso.containsMatchIn(it) })
    }

    @Test
    fun `run-free complete weeks before the gap give the advisory, never a zero-length run (AC 43)`() {
        val from = LocalDate.of(2027, 2, 1)
        val result = analyse(listOf(run(lastRun), run(gapEnd(10).plusDays(1))), LocalDate.of(2027, 3, 17), activitiesFrom = from)

        assertEquals(1, result.size)
        assertNull(result.single().targetWorkoutId)
        assertFalse(result.single().writable)
    }

    @Test
    fun `a run with null or zero distance inside the gap does not end it (AC 44)`() {
        val today = LocalDate.of(2027, 3, 17)
        val inGap = LocalDate.of(2027, 3, 8)
        val withEmptyRuns = activities(10, 3) + run(inGap, distanceM = null) + run(inGap.plusDays(1), distanceM = 0.0)

        assertEquals(analyse(activities(10, 3), today), analyse(withEmptyRuns, today))
        assertTrue(analyse(withEmptyRuns, today).isNotEmpty())
    }

    @Test
    fun `a Strava stub or a typed activity that is not a run inside the gap does not end it (user report 2026-12-05)`() {
        val today = LocalDate.of(2027, 3, 17)
        val inGap = LocalDate.of(2027, 3, 8)
        // intervals.icu shares a Strava import as a stub: no type, name or figures.
        val stub = RunActivity("stub", inGap.atTime(18, 0).toKotlinLocalDateTime(), null, null, null, null, false, null)
        val walk = RunActivity("walk", inGap.plusDays(1).atTime(9, 0).toKotlinLocalDateTime(), "Walk", mi(2.0), 2400, 2400, false, null)
        val withNonRuns = activities(10, 3) + stub + walk

        assertEquals(analyse(activities(10, 3), today), analyse(withNonRuns, today))
        assertTrue(analyse(withNonRuns, today).isNotEmpty())
    }

    private fun span(
        kind: SpanKind,
        first: LocalDate,
        last: LocalDate,
        availability: Availability = Availability.UNAVAILABLE,
    ) = CalendarSpan(70, kind, first, last, "Flu", null, availability)

    /**
     * The latest stretch of missed days on 1 Dec 2026 (0 with none), with a run on each of [runDays], [spans] on the
     * calendar and the window from [activitiesFrom].
     */
    private fun missedDays(
        runDays: List<LocalDate>,
        spans: List<CalendarSpan>,
        activitiesFrom: LocalDate = nov(1),
    ): Int {
        val today = LocalDate.of(2026, 12, 1)
        val input =
            input(
                null,
                today,
            ).copy(activities = runDays.map { run(it) }, activitiesFrom = activitiesFrom.toKotlinLocalDate(), calendarSpans = spans)
        return LayoffRule.missedStretches(input).firstOrNull()?.days ?: 0
    }

    private fun nov(day: Int) = LocalDate.of(2026, 11, day)

    /**
     * Rule 0's suggestions on [today] with no plan, a run on each of [runDays] since 1 Jun 2026 and [spans] on the
     * calendar; a goal is set, so a layoff always gives its goal card.
     */
    private fun rule0(
        today: LocalDate,
        runDays: List<LocalDate>,
        spans: List<CalendarSpan>,
    ) = RulesEngine
        .analyse(
            input(null, today).copy(
                activities = runDays.map { run(it) },
                activitiesFrom = LocalDate.of(2026, 6, 1).toKotlinLocalDate(),
                calendarSpans = spans,
                goalTimeSec = GOAL_52_00,
            ),
        ).filter { it.ruleId == RuleIds.rule(0) }

    /** Every day from 1 Jun 2026 to the day before [today], but [except]. */
    private fun dailyRuns(
        today: LocalDate,
        except: Set<LocalDate> = emptySet(),
    ) = generateSequence(LocalDate.of(2026, 6, 1)) { it.plusDays(1) }.takeWhile { it < today }.filter { it !in except }.toList()

    @Test
    fun `missed days are the latest run gap together with the SICK days in or beside it, run or not, each once (§0b AC 36)`() {
        val sick = listOf(span(SpanKind.SICK, nov(24), nov(27)))
        val noRunsFrom20th = (1..19).map(::nov)
        val everyDay = (1..30).map(::nov)

        assertEquals(11, missedDays(noRunsFrom20th, sick))
        assertEquals(4, missedDays(everyDay, sick))
        assertEquals(4, missedDays(everyDay, listOf(span(SpanKind.INJURED, nov(24), nov(27)))))
        // Overlapping spans count their shared days once; today and later are not yet missed.
        assertEquals(7, missedDays(everyDay, sick + span(SpanKind.INJURED, nov(26), LocalDate.of(2026, 12, 5))))
    }

    @Test
    fun `a NORMAL or LIMITED SICK or INJURED span adds no missed day where runs exist, and run-free days stay missed (AC 18)`() {
        val everyDay = (1..30).map(::nov)
        val noRunsFrom20th = (1..19).map(::nov)
        for (kind in listOf(SpanKind.SICK, SpanKind.INJURED)) {
            for (availability in listOf(Availability.NORMAL, Availability.LIMITED)) {
                val spans = listOf(span(kind, nov(24), nov(27), availability))

                assertEquals(0, missedDays(everyDay, spans), "$kind $availability")
                assertEquals(11, missedDays(noRunsFrom20th, spans), "$kind $availability")
            }
            assertEquals(4, missedDays(everyDay, listOf(span(kind, nov(24), nov(27), Availability.UNAVAILABLE))))
        }
        // An away period is no illness, so even an UNAVAILABLE one misses no day where runs exist (AC 38).
        assertEquals(0, missedDays(everyDay, listOf(span(SpanKind.AWAY, nov(24), nov(27), Availability.UNAVAILABLE))))
        assertEquals(11, missedDays(noRunsFrom20th, listOf(span(SpanKind.AWAY, nov(24), nov(27), Availability.UNAVAILABLE))))
        // A LIMITED illness span with no running sport is unavailable, so its days are missed, run or not (AC 12).
        val rideOnly = CalendarSpan(70, SpanKind.SICK, nov(24), nov(27), "Flu", null, Availability.LIMITED, canTrainSports = listOf("Ride"))
        assertEquals(4, missedDays(everyDay, listOf(rideOnly)))
    }

    @Test
    fun `a SICK span that began before the activity window counts its days from the window start (§0b AC 36)`() {
        val longSick = listOf(span(SpanKind.SICK, LocalDate.of(2026, 10, 20), nov(8)))

        assertEquals(8, missedDays((1..30).map(::nov), longSick))
    }

    @Test
    fun `a sick day months after an old run gap does not revive it as one layoff (§0b AC 36)`() {
        // Daily runs since June but 6-11 Jul, and one SICK day on 26 Nov that was run anyway.
        val today = LocalDate.of(2026, 11, 30)
        val july = (6..11).map { LocalDate.of(2026, 7, it) }.toSet()
        val sickDay = listOf(span(SpanKind.SICK, nov(26), nov(26)))

        assertEquals(emptyList(), rule0(today, dailyRuns(today, july), sickDay))
        val input =
            input(null, today).copy(
                activities = dailyRuns(today, july).map { run(it) },
                activitiesFrom = LocalDate.of(2026, 6, 1).toKotlinLocalDate(),
                calendarSpans = sickDay,
            )
        assertEquals(listOf(1, 6), LayoffRule.missedStretches(input).map { it.days })
    }

    @Test
    fun `two separate 3-day colds with running between them are no layoff (§0b AC 36)`() {
        val today = nov(28)
        val colds = listOf(span(SpanKind.SICK, nov(10), nov(12)), span(SpanKind.SICK, nov(24), nov(26)))

        assertEquals(emptyList(), rule0(today, dailyRuns(today), colds))
    }

    @Test
    fun `a SICK span right before a run gap makes one layoff with it (§0b AC 36)`() {
        // SICK 20-22 Nov with runs logged, then no runs 23-25 Nov: neither alone is six days.
        val today = nov(28)
        val gap = (23..25).map(::nov).toSet()
        val sick = listOf(span(SpanKind.SICK, nov(20), nov(22)))

        val result = rule0(today, dailyRuns(today, gap), sick)

        assertTrue(rule0(today, dailyRuns(today, gap), emptyList()).isEmpty())
        assertTrue("(6 days, Fri 20 Nov to Wed 25 Nov)" in result.single().reason, result.toString())
    }

    @Test
    fun `a HOLIDAY span adds no missed days (§0b AC 38)`() {
        val holiday = listOf(span(SpanKind.HOLIDAY, nov(24), nov(27)))

        assertEquals(0, missedDays((1..30).map(::nov), holiday))
        assertEquals(11, missedDays((1..19).map(::nov), holiday))
        val today = LocalDate.of(2027, 3, 17)
        val awayAndRunning = analyse(activities(10, 3), today, spans = listOf(span(SpanKind.HOLIDAY, lastRun.minusDays(20), lastRun)))
        assertEquals(analyse(activities(10, 3), today), awayAndRunning)
    }

    @Test
    fun `eight SICK days with runs recorded on them start a return window after the span (§0b AC 36)`() {
        // Runs every Monday, Wednesday, Friday and Sunday through 03-17, never six days apart, and on Tuesday 03-16
        // after the span; SICK 03-08 to 03-15.
        val today = LocalDate.of(2027, 3, 17)
        val runs =
            generateSequence(preFrom) { it.plusDays(1) }
                .takeWhile { it < today }
                .filter { it.dayOfWeek in runDays }
                .map { run(it) }
                .toList()
        val dayAfter = run(LocalDate.of(2027, 3, 16))
        val sick = listOf(span(SpanKind.SICK, LocalDate.of(2027, 3, 8), LocalDate.of(2027, 3, 15)))

        val result = analyse(runs + dayAfter, today, spans = sick)

        assertTrue(analyse(runs + dayAfter, today).isEmpty())
        // The window runs 03-16 to 03-23; from today, 03-17, that is workouts 16 to 22.
        assertEquals((16L..22L).toList(), result.targeted().map { it.targetWorkoutId })
        assertTrue(result.targeted().all { "Back from 8 missed days" in it.reason })
        // Without the 03-16 run that rest day is missed too, so the layoff is 9 days with a window to 03-25.
        val restAfter = analyse(runs, today, spans = sick)
        assertEquals((16L..24L).toList(), restAfter.targeted().map { it.targetWorkoutId })
        assertTrue(restAfter.targeted().all { "Back from 9 missed days" in it.reason })
    }

    @Test
    fun `a plan realigned around the layoff, recorded as away, gets only the goal card it would get without (AC 235)`() {
        val today = LocalDate.of(2027, 3, 17)
        val layoff = DateStretch(layoffStart, gapEnd(10))
        val without = analyse(activities(10, 3), today, goal = GOAL_52_00)
        assertTrue(without.targeted().isNotEmpty())

        val realigned = PlanIntent(awayStretches = listOf(layoff), realignedLayoff = layoff)
        assertEquals(listOf(without.goal()), analyse(activities(10, 3), today, goal = GOAL_52_00, intent = realigned))

        // Realigned around another layoff, this one's runs are still capped.
        val other = DateStretch(layoffStart.minusDays(1), gapEnd(10))
        assertEquals(without, analyse(activities(10, 3), today, goal = GOAL_52_00, intent = PlanIntent(realignedLayoff = other)))
    }

    /**
     * A plan built here and applied ([Revisable.YES]) from [requestedStart], holding an easy 4 mi run on each of [days];
     * ids are days.
     */
    private fun applied(
        requestedStart: LocalDate,
        days: List<LocalDate>,
    ): AnalysedPlan =
        WorkoutClassifier.classify(
            FolderSnapshot(RuleFixtures.FOLDER_ID, "Recovery", RuleFixtures.START),
            days.map { day ->
                val offset = ChronoUnit.DAYS.between(RuleFixtures.START, day).toInt()
                workout(offset.toLong(), offset, listOf(easyMi(4.0)))
            },
            RuleFixtures.DANIELS,
            null,
            requestedStartDate = requestedStart.toKotlinLocalDate(),
        )

    private fun analyseApplied(
        plan: AnalysedPlan,
        activities: List<RunActivity>,
        today: LocalDate,
        revisable: Revisable = Revisable.YES,
    ) = RulesEngine
        .analyse(
            input(
                plan,
                today,
            ).copy(activities = activities, activitiesFrom = preFrom.toKotlinLocalDate(), runsPerWeek = 4, revisable = revisable),
        ).filter { it.ruleId == RuleIds.rule(0) }

    @Test
    fun `QA-7 a recovery plan's run-free first days and its rest days, followed by runs that were done, are not missed`() {
        // The race was the last pre-break run, Wed 3 Mar; the recovery plan starts Thu 4 Mar, runs nothing for 6 days,
        // then Wed 10, Fri 12 and Mon 15. Its runs so far were done, today Sat 13 Mar: 4 to 9 Mar and Thu 11 are its rest.
        val march = { day: Int -> LocalDate.of(2027, 3, day) }
        val plan = applied(march(4), listOf(march(10), march(12), march(15)))
        val done = preBreak + run(march(10)) + run(march(12))

        assertEquals(emptyList(), analyseApplied(plan, done, march(13)).map { it.reason })
        // A plan not built here, or not applied, gets no such reading: 4 to 9 Mar are 6 missed days.
        assertTrue(analyseApplied(plan, done, march(13), Revisable.NOT_BUILT_HERE).any { "Back from 6 missed days" in it.reason })
    }

    @Test
    fun `batch A COR-5 a Post-race plan starting days after its race keeps the days since the race as rest`() {
        // The race was the last pre-break run, Wed 3 Mar; the recovery plan starts a week later, Wed 10 Mar, running
        // Wed 10, Fri 12 and Mon 15, and the athlete ran nothing from 4 to 9 Mar, as the recovery says.
        val march = { day: Int -> LocalDate.of(2027, 3, day) }
        val plan = applied(march(10), listOf(march(10), march(12), march(15)))
        val done = preBreak + run(march(10)) + run(march(12))
        val recovery = PlanIntent(planType = PlanType.POST_RACE, recoveryFrom = march(3).toKotlinLocalDate())
        val analyse = { intent: PlanIntent ->
            RulesEngine
                .analyse(
                    input(plan, march(13)).copy(
                        activities = done,
                        activitiesFrom = preFrom.toKotlinLocalDate(),
                        runsPerWeek = 4,
                        revisable = Revisable.YES,
                        planIntent = intent,
                    ),
                ).filter { it.ruleId == RuleIds.rule(0) }
        }

        assertEquals(emptyList(), analyse(recovery).map { it.reason })
        // Without the race day, the 6 days before the plan's first day are missed.
        assertTrue(analyse(PlanIntent(planType = PlanType.POST_RACE)).any { "Back from 6 missed days" in it.reason })
    }

    @Test
    fun `QA-7 a planned run not done leaves the rest days beside it missed, so a real layoff counts in full`() {
        // A plan running Wed 3, Thu 11, Sat 13 and Mon 15 Mar: 4 to 10 Mar are rest, then Thu 11's run is skipped.
        val march = { day: Int -> LocalDate.of(2027, 3, day) }
        val plan = applied(march(1), listOf(march(3), march(11), march(13), march(15)))

        // Thu 11 done: 4 to 10 Mar and Fri 12 are kept rest, so there is no layoff.
        assertEquals(emptyList(), analyseApplied(plan, preBreak + run(march(11)), march(13)).map { it.reason })
        // Thu 11 skipped: 4 to 12 Mar, 9 days, all missed.
        val layoff = analyseApplied(plan, preBreak, march(13))
        assertTrue(layoff.targeted().isNotEmpty() && layoff.all { "Back from 9 missed days" in it.reason }, "${layoff.map { it.reason }}")
    }
}
