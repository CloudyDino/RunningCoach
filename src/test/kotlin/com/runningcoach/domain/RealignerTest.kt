package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.realignInput
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A 50:00 goal and that goal 1% slower, in seconds.
private const val GOAL_50_00 = 3000
private const val GOAL_50_30 = 3030

// The miles each history run covers.
private const val RUN_MILES = 5.0

/**
 * Realigning an applied plan as of Thursday 18 Mar 2027 (SPEC AC 133–148, 228–230): a Daniels Race plan of the
 * marathon-capable athlete from Monday 15 Feb to a 10K on Saturday 19 Jun, five runs a week, or a Base or Maintenance
 * plan from the same Monday. By default the athlete ran every day since 4 Jan; a test may give them a layoff.
 */
class RealignerTest {
    private val method = DanielsMethod()
    private val planStart = LocalDate.of(2027, 2, 15)
    private val today = LocalDate.of(2027, 3, 18)
    private val tomorrow = today.plusDays(1)
    private val historyFrom = LocalDate.of(2027, 1, 4)

    /** The plan of [type], built from 15 Feb around the [availability] it was given. */
    private fun plan(
        type: PlanType = PlanType.RACE,
        availability: PlanAvailability = PlanAvailability.NONE,
        baseWeeks: Int = BASE_WEEKS,
    ): GeneratedPlan {
        val athlete = PlanFixtures.athleteRequest(method, weeks = RACE_WEEKS, availability = availability)
        val request =
            if (type == PlanType.RACE) {
                athlete
            } else {
                PlanFixtures
                    .request(method, planType = type, baseWeeks = baseWeeks, currentVolume = athlete.currentVolume)
                    .copy(volumeCeiling = athlete.volumeCeiling, recentLongestRun = athlete.recentLongestRun)
            }
        return PlanFixtures.generate(request.copy(today = planStart.minusDays(5), startDate = planStart))
    }

    /** A 5 mi run on [date]. */
    private fun run(date: LocalDate) = RunActivity("a$date", date.atTime(7, 0), "Run", RUN_MILES * METERS_PER_MILE, 2700, 2700, false, null)

    /** A run every day from 4 Jan to yesterday but on the days of [layoff]. */
    private fun history(layoff: DateStretch? = null): List<RunActivity> =
        generateSequence(historyFrom) { it.plusDays(1) }
            .takeWhile { it < today }
            .filter { layoff == null || it !in layoff.first..layoff.last }
            .map(::run)
            .toList()

    /**
     * The analysis of [plan], applied and built here, judged with its [intent], on [day] with the [history] run since
     * 4 Jan, the athlete's [periods] away, the athlete's [basis] and a [goal] time.
     */
    private fun input(
        plan: GeneratedPlan,
        history: List<RunActivity> = history(),
        periods: List<AwayPeriodRecord> = emptyList(),
        intent: PlanIntent = plan.intent,
        basis: ProgressionBasis = plan.spec.basis,
        goal: Int? = null,
        day: LocalDate = today,
    ): AnalysisInput {
        val spec = plan.spec
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER)
        return AnalysisInput(
            today = day,
            plan =
                WorkoutClassifier.classify(
                    plan.previewFolder,
                    plan.written(),
                    method,
                    spec.raceDate,
                    requestedStartDate = spec.startDate,
                ),
            methodKnown = true,
            runsPerWeek = spec.runsPerWeek,
            volumeCeiling = spec.volumeCeiling,
            activities = history,
            activitiesFrom = historyFrom,
            wellness = emptyList(),
            injuryReports = emptyList(),
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = spec.raceDate,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            calendarSpans = DtoMapping.awaySpans(periods),
            athleteBasis = basis,
            planBasis = spec.basis,
            goalTimeSec = goal,
            anchor = PlanFixtures.FIVE_K_ANCHOR,
            planIntent = intent,
            revisable = Revisable.YES,
            realignInput = record.realignInput,
        )
    }

    private fun period(
        first: LocalDate,
        last: LocalDate,
    ) = AwayPeriodRecord("$first", "$last")

    /** A layoff of [days] days ending the day before yesterday. */
    private fun layoff(days: Int): DateStretch = today.minusDays(2).let { DateStretch(it.minusDays(days - 1L), it) }

    @Test
    fun `AC 134 a Race plan is generated from tomorrow to its race date with the record's values and today's basis and anchor`() {
        val plan = plan()
        val basis = ProgressionBasis(currentVolume = 40 * METERS_PER_MILE, recentLongestRun = 12 * METERS_PER_MILE)

        val proposal = Realigner.propose(input(plan, basis = basis, goal = GOAL_50_00))

        val spec = assertNotNull(proposal.plan, "${proposal.failingChecks} ${proposal.notes}").spec
        val built = plan.spec
        assertEquals(tomorrow, spec.startDate)
        assertEquals(built.raceDate, spec.raceDate)
        assertEquals(built.raceDate, proposal.raceDate)
        assertEquals(PlanGoal.Race(checkNotNull(built.raceDate), TEN_K_M), spec.goal)
        assertEquals(method.id, spec.method.id)
        assertEquals(built.runsPerWeek, spec.runsPerWeek)
        val record = { p: GeneratedPlan -> DtoMapping.planRecord(p, FOLDER_ID, OWNER, OWNER) }
        assertEquals(record(plan).runDays, record(proposal.plan).runDays)
        assertEquals(built.longRunDay, spec.longRunDay)
        assertEquals(built.volumeCeiling, spec.volumeCeiling)
        assertEquals(built.downWeekEvery, spec.downWeekEvery)
        assertEquals(built.limitedWeekdays, spec.limitedWeekdays)
        assertEquals(GOAL_50_00, spec.goalTimeSec)
        assertEquals(basis.currentVolume, spec.currentVolume, "today's basis, not the one the plan was built from")
        assertEquals(basis.recentLongestRun, spec.recentLongestRun)
        assertEquals(AnchorSelector.anchorVdot(PlanFixtures.FIVE_K_ANCHOR), spec.anchorVdot)
        assertEquals(emptyList(), proposal.failingChecks)
        assertTrue(proposal.acceptable)
        assertTrue(proposal.plan.workouts.all { it.date > today }, "AC 225")
    }

    @Test
    fun `AC 135, 228 after the accepted 10-16 Mar away period the runs to 23 Mar are easy halves then three quarters of V_pre`() {
        val away = DateStretch(LocalDate.of(2027, 3, 10), LocalDate.of(2027, 3, 16))
        val plan = plan(availability = PlanFixtures.away(away.first..away.last))
        assertEquals(listOf(away), plan.intent.awayStretches, "the plan was revised around it")
        // V_pre is the replaced plan's week of 1 Mar, the last full week before the stretch; today's basis is far below it.
        val input = input(plan, periods = listOf(period(away.first, away.last)), basis = ProgressionBasis(30 * METERS_PER_MILE))
        val vPre = checkNotNull(input.plan).weekVolume(2)
        val runs = plan.spec.runsPerWeek

        val proposal = Realigner.propose(input)

        val workouts = assertNotNull(proposal.plan).workouts.filter { it.date <= LocalDate.of(2027, 3, 23) }
        assertTrue(workouts.isNotEmpty())
        val half = GradedReturn.cap(GradedReturn.HALF_SHARE, vPre, runs, VolumeUnit.DISTANCE_M)
        val threeQuarters = GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, vPre, runs, VolumeUnit.DISTANCE_M)
        for (w in workouts) {
            val step = w.steps.single() as LeafStep
            assertEquals(Zone.E, WorkoutClassifier.leafZone(step), "$w")
            val cap = if (w.date <= LocalDate.of(2027, 3, 20)) half else threeQuarters
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
        }
        // At least one run reaches its cap, which today's lower basis would not give.
        val todays = GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, 30 * METERS_PER_MILE, runs, VolumeUnit.DISTANCE_M)
        assertTrue(workouts.any { it.volume > todays + 1e-6 }, "V_pre is the replaced plan's week, not today's basis")
    }

    @Test
    fun `AC 135 the layoff's window counts its halves from the day after it, with rule 0's pre-break mean as V_pre`() {
        // A 10-day layoff to 16 Mar: its window runs 17-26 Mar, halves through 21 Mar.
        val layoff = layoff(10)
        val proposal = Realigner.propose(input(plan(), history(layoff)))

        val mean = 7 * RUN_MILES * METERS_PER_MILE
        val half = GradedReturn.cap(GradedReturn.HALF_SHARE, mean, 5, VolumeUnit.DISTANCE_M)
        val threeQuarters = GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, mean, 5, VolumeUnit.DISTANCE_M)
        val window = assertNotNull(GradedReturn.window(layoff))
        val inWindow = assertNotNull(proposal.plan).workouts.filter { window.covers(it.date) }
        assertTrue(inWindow.isNotEmpty())
        for (w in inWindow) {
            val cap = if (window.dayNumber(w.date) <= 5) half else threeQuarters
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
            assertEquals(1, w.steps.size, "${w.date}")
        }
        assertEquals(layoff, proposal.layoff)
        assertEquals(layoff, proposal.plan.intent.realignedLayoff, "AC 224")
    }

    /**
     * Each Daniels race plan realigned to a race [weeks] plan weeks out: peak at full week F − 3 and I work cut before T
     * work (SPEC AC 136).
     */
    @ParameterizedTest
    @ValueSource(ints = [6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18])
    fun `AC 136 the realigned peak is F - 3 and any I week comes with at least three T weeks`(weeks: Int) {
        val race = mondayOnOrBefore(tomorrow).plusWeeks(weeks - 1L).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))

        val proposal = Realigner.propose(input(plan()), raceDate = race)

        val realigned = assertNotNull(proposal.plan, "$weeks: ${proposal.failingChecks} ${proposal.notes}")
        val spec = realigned.spec
        assertEquals(weeks, spec.weeks)
        assertEquals(listOf(spec.fullWeeks - 3), realigned.weeks.filter { it.phase == PlanPhaseName.PEAK }.map { it.fullWeek })
        val zones = { zone: Zone ->
            realigned.workouts
                .filter { w ->
                    w.kind == WorkoutKind.QUALITY &&
                        PlanFixtures.leaves(w).any { PlanFixtures.zoneOf(it, realigned.bands) == zone }
                }.map { it.weekIndex }
                .toSet()
        }
        if (zones(Zone.I).isNotEmpty()) assertTrue(zones(Zone.T).size >= 3, "$weeks weeks: I ${zones(Zone.I)}, T ${zones(Zone.T)}")
    }

    @Test
    fun `AC 137, 138 a layoff over 28 days advises a new race and the later-race note, and still previews`() {
        val layoff = layoff(30)
        val race = LocalDate.of(2027, 5, 1)

        val proposal = Realigner.propose(input(plan(), history(layoff)), raceDate = race)

        val realigned = assertNotNull(proposal.plan)
        assertTrue(LayoffRule.NEW_RACE_ADVICE in proposal.notes, "${proposal.notes}")
        val note = assertNotNull(realigned.laterRaceNote, "the 30-day window runs into the peak week")
        assertTrue(note.message() in proposal.notes, "${proposal.notes}")
        assertEquals(race, proposal.raceDate)
    }

    @Test
    fun `AC 139 a moved race date regenerates the plan to it`() {
        val race = LocalDate.of(2027, 7, 3)

        val proposal = Realigner.propose(input(plan()), raceDate = race)

        assertEquals(race, assertNotNull(proposal.plan).spec.raceDate)
        assertEquals(
            race,
            proposal.plan.workouts
                .single { it.kind == WorkoutKind.RACE }
                .date,
        )
        assertEquals(race, proposal.raceDate)
    }

    @Test
    fun `AC 140 a race fewer than 6 plan weeks away gives the note, no preview and no Accept, the date kept to edit`() {
        val race = mondayOnOrBefore(tomorrow).plusWeeks(4).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))

        val proposal = Realigner.propose(input(plan()), raceDate = race)

        assertEquals(listOf(Realigner.TOO_CLOSE), proposal.notes)
        assertNull(proposal.plan)
        assertNull(proposal.shifted)
        assertEquals(emptyList(), proposal.diff)
        assertFalse(proposal.acceptable)
        assertEquals(race, proposal.raceDate)
        assertFalse(Realigner.propose(input(plan()), raceDate = today).acceptable, "a race today or past is too close")
    }

    @Test
    fun `AC 141 a Base or Maintenance plan offers Shift later first only after a layoff, then Rebuild from this week`() {
        for (type in listOf(PlanType.BASE, PlanType.MAINTENANCE)) {
            val plan = plan(type)
            val after = Realigner.propose(input(plan, history(layoff(10))))
            assertEquals(listOf(RealignOption.SHIFT_LATER, RealignOption.REBUILD), after.options, "$type")
            assertEquals(RealignOption.SHIFT_LATER, after.option)
            assertNotNull(after.shifted)
            assertNull(after.plan)

            val without = Realigner.propose(input(plan))
            assertEquals(listOf(RealignOption.REBUILD), without.options, "$type")
            assertEquals(RealignOption.REBUILD, without.option)
            assertNotNull(without.plan)
            // Shift later without a layoff is not offered, so asking for it rebuilds.
            assertEquals(RealignOption.REBUILD, Realigner.propose(input(plan), option = RealignOption.SHIFT_LATER).option)
        }
        assertEquals(emptyList(), Realigner.propose(input(plan())).options, "a Race plan keeps its race")
    }

    @Test
    fun `AC 142 Shift later moves each workout from the layoff's first day by 14 days for a 10-day layoff, and caps the return`() {
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val input = input(plan, history(layoff))

        val proposal = Realigner.propose(input)

        val shifted = assertNotNull(proposal.shifted, "${proposal.failingChecks}")
        val expected =
            checkNotNull(input.plan).workouts.map { it.date.plusDays(14) }.filter {
                it > today &&
                    it.minusDays(14) >= layoff.first
            }
        assertEquals(expected, shifted.workouts.map { it.date })
        assertEquals(mondayOnOrBefore(tomorrow), shifted.folder.startDate)
        val window = assertNotNull(GradedReturn.window(layoff))
        val mean = 7 * RUN_MILES * METERS_PER_MILE
        val capped = shifted.workouts.filter { window.covers(it.date) }
        assertTrue(capped.isNotEmpty())
        for (w in capped) {
            val cap = assertNotNull(GradedReturn.cap(window, w.date, mean, plan.spec.runsPerWeek, VolumeUnit.DISTANCE_M))
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
            assertEquals(WorkoutKind.EASY, w.kind)
        }
        assertEquals(layoff, proposal.intent.realignedLayoff)
        assertTrue(proposal.acceptable, "${proposal.failingChecks}")
    }

    @Test
    fun `AC 143 Rebuild from this week keeps a Base plan's last full week, else 6 weeks, and gives Maintenance 16`() {
        val base = Realigner.propose(input(plan(PlanType.BASE, baseWeeks = 12)), option = RealignOption.REBUILD)
        val spec = assertNotNull(base.plan).spec
        assertEquals(tomorrow, spec.startDate)
        // The 12-week plan from 15 Feb ends on Sunday 9 May.
        assertEquals(LocalDate.of(2027, 5, 9), spec.endDate)

        val short = Realigner.propose(input(plan(PlanType.BASE, baseWeeks = 6)), option = RealignOption.REBUILD)
        assertEquals(PlanGoal.Base(PlanRequestValidator.BASE_WEEKS.first), assertNotNull(short.plan).spec.goal)

        val maintenance = Realigner.propose(input(plan(PlanType.MAINTENANCE)))
        assertEquals(PlanGoal.Maintenance, assertNotNull(maintenance.plan).spec.goal)
        assertEquals(PlanRequestValidator.MAINTENANCE_WEEKS, maintenance.plan.spec.fullWeeks)
    }

    @Test
    fun `AC 144 one diff line per week from tomorrow's to the later last week, with each plan's volume and titles`() {
        val plan = plan()
        val input = input(plan)
        val race = checkNotNull(plan.spec.raceDate).plusWeeks(2)

        val proposal = Realigner.propose(input, raceDate = race)

        val weeks = generateSequence(mondayOnOrBefore(tomorrow)) { it.plusWeeks(1) }.takeWhile { it <= mondayOnOrBefore(race) }.toList()
        assertEquals(weeks.map { it.format(DAY_MONTH) }, proposal.diff.map { it.label })
        val line = { workouts: List<Pair<String, Double>> ->
            if (workouts.isEmpty()) {
                "No workouts"
            } else {
                "${formatVolume(
                    method,
                    workouts.sumOf { it.second },
                )} · ${workouts.joinToString(", ") { it.first }}"
            }
        }
        val current = checkNotNull(input.plan).workouts.filter { it.date > today }
        val proposed = assertNotNull(proposal.plan).workouts
        weeks.zip(proposal.diff).forEach { (monday, diff) ->
            assertEquals(
                line(current.filter { mondayOnOrBefore(it.date) == monday }.map { it.workout.name to it.volume }),
                diff.now,
                "$monday",
            )
            assertEquals(
                line(proposed.filter { mondayOnOrBefore(it.date) == monday }.map { it.name to it.volume }),
                diff.proposed,
                "$monday",
            )
        }
        assertEquals("No workouts", proposal.diff.last().now, "the current plan has raced by then")
    }

    @Test
    fun `AC 145 a proposal that cannot be built lists why by name and cannot be accepted`() {
        val plan = plan()

        val noAnchor = Realigner.propose(input(plan).copy(anchor = null))
        assertEquals(listOf(PlanRequestValidator.NO_ANCHOR_MESSAGE), noAnchor.failingChecks)
        assertFalse(noAnchor.acceptable)

        val lowCeiling = input(plan).let { it.copy(realignInput = checkNotNull(it.realignInput).copy(peakCeiling = 1.0)) }
        val invalid = Realigner.propose(lowCeiling)
        assertEquals(1, invalid.failingChecks.size, "${invalid.failingChecks}")
        assertTrue(invalid.failingChecks.single().startsWith("The weekly volume ceiling must be at least"))
        assertFalse(invalid.acceptable)
    }

    @Test
    fun `AC 145 the gate lists each failing check by name`() {
        // Held to rule 1 levels far below the plan, the shifted weeks rise too fast.
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val low = plan.intent.copy(levels = WeekLevels(10 * METERS_PER_MILE, List(BASE_WEEKS) { 10 * METERS_PER_MILE }))

        val proposal = Realigner.propose(input(plan, history(layoff), intent = low))

        assertNotNull(proposal.shifted)
        assertTrue(checkNotNull(Rule.R1.checkName) in proposal.failingChecks, "${proposal.failingChecks}")
        assertFalse(proposal.acceptable)
    }

    @Test
    fun `AC 148 the goal moves 1 percent per full week of the layoff, from the goal before it`() {
        val layoff = layoff(10)

        val proposal = Realigner.propose(input(plan(), history(layoff), goal = GOAL_50_00))

        assertEquals(GoalUpdate(GOAL_50_30, GoalBeforeLayoff(layoff.first, GOAL_50_00, layoff.last)), proposal.goal)
        assertTrue("Goal 50:00 → 50:30" in proposal.notes, "${proposal.notes}")
        // Rule 0's goal card already moved it for these days: it stays.
        val moved =
            Realigner.propose(
                input(
                    plan(),
                    history(layoff),
                    goal = GOAL_50_30,
                ).copy(goalBeforeLayoff = GoalBeforeLayoff(layoff.first, GOAL_50_00, layoff.last)),
            )
        assertNull(moved.goal)
        assertTrue("Goal 50:30 stays" in moved.notes, "${moved.notes}")
        assertNull(Realigner.propose(input(plan(), goal = GOAL_50_00)).goal, "no layoff, no move")
    }

    @Test
    fun `AC 229 Shift later removes what lands on an accepted away period and eases its return window`() {
        // A 10-day layoff to 16 Mar shifts 18-24 Mar's workouts onto the 1-7 Apr away period.
        val layoff = layoff(10)
        val away = DateStretch(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 4, 7))
        val plan = plan(PlanType.BASE)
        val input = input(plan, history(layoff), periods = listOf(period(away.first, away.last)))
        assertTrue(checkNotNull(input.plan).workouts.any { it.date in LocalDate.of(2027, 3, 18)..LocalDate.of(2027, 3, 24) })

        val proposal = Realigner.propose(input)

        val shifted = assertNotNull(proposal.shifted)
        assertEquals(emptyList(), shifted.workouts.filter { it.date in away.first..away.last }.map { it.date })
        val window = assertNotNull(GradedReturn.window(away))
        val returning = shifted.workouts.filter { window.covers(it.date) }
        assertTrue(returning.isNotEmpty())
        assertTrue(returning.all { it.kind == WorkoutKind.EASY }, "${returning.map { it.kind }}")
        assertTrue(away in proposal.intent.awayStretches)
    }

    @Test
    fun `AC 230 a race day inside an away period keeps the race with the note`() {
        val plan = plan()
        val race = checkNotNull(plan.spec.raceDate)
        val periods = listOf(period(race.minusDays(2), race.plusDays(1)))
        val input = input(plan, periods = periods)

        val proposal = Realigner.propose(input)

        assertTrue(PlanNotes.raceDayInside(input.calendarSpans.single()) in proposal.notes, "${proposal.notes}")
        assertEquals(race, assertNotNull(proposal.plan).workouts.single { it.kind == WorkoutKind.RACE }.date)
    }

    private fun realignCards(input: AnalysisInput): List<Suggestion> = RulesEngine.analyse(input).filter { it.ruleId == RuleIds.REALIGN }

    @Test
    fun `AC 133 a layoff whose window reaches today gives one Realign card on a Race, Base or Maintenance plan built here`() {
        for (type in listOf(PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE)) {
            val input = input(plan(type), history(layoff(10)))

            val card = realignCards(input).single()

            val proposal = (card.action as SuggestionAction.Realign).proposal
            assertEquals(Realigner.propose(input), proposal, "$type")
            assertEquals(proposal.diff, card.planDiff)
            assertEquals(proposal.notes, card.notes)
            assertEquals(proposal.acceptable, card.writable)
            assertTrue(card.writable, "$type: ${proposal.failingChecks}")
            assertEquals("Realign", Rule.of(card.ruleId)?.category)
            assertEquals(emptyList(), realignCards(input(plan(type))), "$type: no layoff, no card")
            assertEquals(emptyList(), realignCards(input.copy(realignInput = null)), "$type: not realigned")
        }
        // A layoff whose window ended before today gets none.
        val ended = DateStretch(LocalDate.of(2027, 2, 20), LocalDate.of(2027, 2, 27))
        assertEquals(emptyList(), realignCards(input(plan(), history(ended))))
    }

    @Test
    fun `AC 133 a Post-race plan, an external plan and a record without its run days are not realigned`() {
        val record = DtoMapping.planRecord(plan(), FOLDER_ID, OWNER, OWNER)
        assertNotNull(record.realignInput)
        assertNull(record.copy(planType = PlanType.POST_RACE.name).realignInput)
        assertNull(record.copy(origin = PlanOrigin.EXTERNAL).realignInput)
        assertNull(record.copy(runDays = null).realignInput)
        assertEquals(TEN_K_M, record.realignInput?.raceDistanceM)
        assertNull(DtoMapping.planRecord(plan(PlanType.BASE), FOLDER_ID, OWNER, OWNER).realignInput?.raceDistanceM)
    }

    @Test
    fun `AC 147 a rejected card returns only for a layoff with another first or last day`() {
        val layoff = layoff(10)
        val input = input(plan(), history(layoff))
        val card = realignCards(input).single()
        assertEquals(Realigner.fingerprint(layoff), card.fingerprint)

        assertEquals(emptyList(), realignCards(input.copy(rejectedFingerprints = setOf(card.fingerprint))))
        val longer = layoff(11)
        assertEquals(1, realignCards(input(plan(), history(longer)).copy(rejectedFingerprints = setOf(card.fingerprint))).size)
    }

    @Test
    fun `AC 235 a plan realigned around the layoff gets no Realign card and no rule 0 run card`() {
        val layoff = layoff(10)
        val input = input(plan(), history(layoff), goal = GOAL_50_00)
        val realigned = input.copy(planIntent = input.planIntent.copy(awayStretches = listOf(layoff), realignedLayoff = layoff))
        val rule0 = { i: AnalysisInput -> RulesEngine.analyse(i).filter { it.ruleId == RuleIds.rule(0) } }
        assertTrue(rule0(input).any { it.targetWorkoutId != null })

        assertEquals(emptyList(), realignCards(realigned))
        assertEquals(rule0(input).filter { it.targetWorkoutId == null }, rule0(realigned), "only the goal card, as without it")
    }

    @Test
    fun `the same input always gives the same proposal and is left unchanged`() {
        val input = input(plan(PlanType.BASE), history(layoff(10)))
        val copy = input.copy()

        assertEquals(Realigner.propose(input), Realigner.propose(input))
        assertEquals(copy, input)
    }

    private companion object {
        const val RACE_WEEKS = 16
        const val BASE_WEEKS = 12
        const val FOLDER_ID = 610L
        const val OWNER = "i900071"
    }
}
