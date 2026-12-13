package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.realignInput
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A 50:00 goal and that goal 1% and 2% slower, in seconds.
private const val GOAL_50_00 = 3000
private const val GOAL_50_30 = 3030
private const val GOAL_51_00 = 3060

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

    /** The plan of [type], built on [built] from [start] (15 Feb) around the [availability] it was given. */
    private fun plan(
        type: PlanType = PlanType.RACE,
        availability: PlanAvailability = PlanAvailability.NONE,
        baseWeeks: Int = BASE_WEEKS,
        built: LocalDate = planStart.minusDays(5),
        start: LocalDate = planStart,
    ): GeneratedPlan {
        val athlete = PlanFixtures.athleteRequest(method, weeks = RACE_WEEKS, availability = availability)
        val request =
            if (type == PlanType.RACE) {
                athlete
            } else {
                PlanFixtures
                    .request(method, planType = type, baseWeeks = baseWeeks, currentVolume = athlete.basis.currentVolume)
                    .copy(volumeCeiling = athlete.volumeCeiling)
                    .withBasis { copy(recentLongestRun = athlete.basis.recentLongestRun) }
            }
        return PlanFixtures.generate(request.copy(today = built.toKotlinLocalDate(), startDate = start.toKotlinLocalDate()))
    }

    /** A 5 mi run on [date]. */
    private fun run(date: LocalDate) =
        RunActivity("a$date", date.atTime(7, 0).toKotlinLocalDateTime(), "Run", RUN_MILES * METERS_PER_MILE, 2700, 2700, false, null)

    /** A run every day from 4 Jan to yesterday but on the days of [layoff]. */
    private fun history(layoff: DateStretch? = null): List<RunActivity> =
        generateSequence(historyFrom) { it.plusDays(1) }
            .takeWhile { it < today }
            .filter { layoff == null || it.toKotlinLocalDate() !in layoff.first..layoff.last }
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
            today = day.toKotlinLocalDate(),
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
            activitiesFrom = historyFrom.toKotlinLocalDate(),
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
    fun `AC 134 a Race plan is generated from today to its race date with the record's values and today's basis and anchor`() {
        val plan = plan()
        val basis = ProgressionBasis(currentVolume = 40 * METERS_PER_MILE, recentLongestRun = 12 * METERS_PER_MILE)

        val proposal = Realigner.propose(input(plan, basis = basis, goal = GOAL_50_00))

        val realigned = assertNotNull(proposal.plan, "${proposal.failingChecks} ${proposal.notes}")
        val spec = realigned.spec
        val built = plan.spec
        // From today, not yet run (REQUEST 14).
        assertEquals(today, spec.startDate.toJavaLocalDate())
        assertEquals(built.raceDate, spec.raceDate)
        assertEquals(built.raceDate, proposal.raceDate)
        assertEquals(PlanGoal.Race(checkNotNull(built.raceDate), TEN_K_M), spec.goal)
        assertEquals(method.id, spec.method.id)
        assertEquals(built.runsPerWeek, spec.runsPerWeek)
        val record = { p: GeneratedPlan -> DtoMapping.planRecord(p, FOLDER_ID, OWNER, OWNER) }
        assertEquals(record(plan).runDays, record(realigned).runDays)
        assertEquals(built.longRunDay, spec.longRunDay)
        assertEquals(built.volumeCeiling, spec.volumeCeiling)
        assertEquals(built.downWeekEvery, spec.downWeekEvery)
        assertEquals(built.limitedWeekdays, spec.limitedWeekdays)
        assertEquals(GOAL_50_00, spec.goalTimeSec)
        assertEquals(basis.currentVolume, spec.currentVolume, "today's basis, not the one the plan was built from")
        assertEquals(basis.recentLongestRun, spec.basis.recentLongestRun)
        assertEquals(AnchorSelector.anchorVdot(PlanFixtures.FIVE_K_ANCHOR), spec.anchorVdot)
        assertEquals(emptyList(), proposal.failingChecks)
        assertTrue(proposal.acceptable)
        assertTrue(realigned.workouts.all { it.date > today.toKotlinLocalDate() }, "AC 225")
    }

    @Test
    fun `realigning a not-yet-started plan keeps its recorded basis`() {
        val futurePlan = plan(start = today.plusDays(7))
        val recordedBasis =
            ProgressionBasis(
                currentVolume = 20 * METERS_PER_MILE,
                establishedVolume = 24 * METERS_PER_MILE,
                recentLongestRun = 8 * METERS_PER_MILE,
                peakWeek = 30 * METERS_PER_MILE,
            )
        val todayBasis =
            ProgressionBasis(
                currentVolume = 10 * METERS_PER_MILE,
                establishedVolume = 12 * METERS_PER_MILE,
                recentLongestRun = 4 * METERS_PER_MILE,
                peakWeek = 15 * METERS_PER_MILE,
            )
        val analysis = input(futurePlan, basis = todayBasis).copy(planBasis = recordedBasis)

        val proposal = Realigner.propose(analysis, raceDate = today.plusWeeks(16).toKotlinLocalDate())

        assertEquals(recordedBasis, proposal.basis)
        assertEquals(
            recordedBasis.currentVolume,
            proposal.plan
                ?.spec
                ?.basis
                ?.currentVolume,
        )
    }

    @Test
    fun `AC 135, 228 after the accepted 10-16 Mar away period the runs to 23 Mar are easy halves then three quarters of V_pre`() {
        val away = DateStretch(LocalDate.of(2027, 3, 10), LocalDate.of(2027, 3, 16))
        val plan = plan(availability = PlanFixtures.away(away.first.toJavaLocalDate()..away.last.toJavaLocalDate()))
        assertEquals(listOf(away), plan.intent.awayStretches, "the plan was revised around it")
        // V_pre is the replaced plan's week of 1 Mar, the last full week before the stretch; today's basis is far below it.
        val input =
            input(
                plan,
                periods = listOf(period(away.first.toJavaLocalDate(), away.last.toJavaLocalDate())),
                basis =
                    ProgressionBasis(
                        30 * METERS_PER_MILE,
                    ),
            )
        val vPre = checkNotNull(input.plan).weekVolume(2)
        val runs = plan.spec.runsPerWeek

        val proposal = Realigner.propose(input)

        val workouts = assertNotNull(proposal.plan).workouts.filter { it.date.toJavaLocalDate() <= LocalDate.of(2027, 3, 23) }
        assertTrue(workouts.isNotEmpty())
        val half =
            GradedReturn.cap(GradedReturn.HALF_SHARE, vPre, runs, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        val threeQuarters =
            GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, vPre, runs, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        for (w in workouts) {
            val step = w.steps.single() as LeafStep
            assertEquals(Zone.E, WorkoutClassifier.leafZone(step), "$w")
            val cap = if (w.date.toJavaLocalDate() <= LocalDate.of(2027, 3, 20)) half else threeQuarters
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
        }
        // At least one run reaches its cap, which today's lower basis would not give.
        val todays =
            GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, 30 * METERS_PER_MILE, runs, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        assertTrue(workouts.any { it.volume > todays + 1e-6 }, "V_pre is the replaced plan's week, not today's basis")
        // Days 4-6 of the window are three quarters, not halves as counted from tomorrow (TEST-3).
        val threeQuarterDays = workouts.filter { it.date.toJavaLocalDate() >= LocalDate.of(2027, 3, 21) }
        assertTrue(threeQuarterDays.any { it.volume > half + 1e-6 }, "${threeQuarterDays.map { it.date to it.volume }} over $half")
    }

    @Test
    fun `AC 135 the layoff's window counts its halves from the day after it, with rule 0's pre-break mean as V_pre`() {
        // A 10-day layoff to 16 Mar: its window runs 17-26 Mar, halves through 21 Mar.
        val layoff = layoff(10)
        val proposal = Realigner.propose(input(plan(), history(layoff)))

        val mean = 7 * RUN_MILES * METERS_PER_MILE
        val half =
            GradedReturn.cap(GradedReturn.HALF_SHARE, mean, 5, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        val threeQuarters =
            GradedReturn.cap(GradedReturn.THREE_QUARTER_SHARE, mean, 5, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        val window = assertNotNull(GradedReturn.window(layoff))
        val realigned = assertNotNull(proposal.plan)
        val inWindow = realigned.workouts.filter { window.covers(it.date) }
        assertTrue(inWindow.isNotEmpty())
        for (w in inWindow) {
            val cap = if (window.dayNumber(w.date) <= 5) half else threeQuarters
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
            assertEquals(1, w.steps.size, "${w.date}")
        }
        // 22-23 Mar, days 6-7, are three quarters; counted from tomorrow they would still be halves (TEST-3).
        val days6and7 = inWindow.filter { window.dayNumber(it.date) in 6..7 }
        assertTrue(days6and7.any { it.volume > half + 1e-6 }, "${days6and7.map { it.date to it.volume }} over $half")
        assertEquals(layoff, proposal.layoff)
        // Stored through the Accept day, which the plan leaves unplanned (COR-9).
        assertEquals(DateStretch(layoff.first, today.toKotlinLocalDate()), realigned.intent.realignedLayoff, "AC 224")
    }

    /**
     * Each Daniels 10K plan realigned to a race [weeks] plan weeks out: peak before race week, its whole taper, at full
     * week F − 1, and I work cut before T work (SPEC AC 136).
     */
    @ParameterizedTest
    @ValueSource(ints = [6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18])
    fun `AC 136 the realigned 10K peaks at F - 1 and any I week comes with at least three T weeks`(weeks: Int) {
        val race = mondayOnOrBefore(tomorrow).plusWeeks(weeks - 1L).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))

        val proposal = Realigner.propose(input(plan()), raceDate = race.toKotlinLocalDate())

        val realigned = assertNotNull(proposal.plan, "$weeks: ${proposal.failingChecks} ${proposal.notes}")
        val spec = realigned.spec
        val peak = spec.fullWeeks - 1
        assertEquals(weeks, spec.weeks)
        assertEquals(listOf(peak), realigned.weeks.filter { it.phase == PlanPhaseName.PEAK }.map { it.fullWeek })
        val zones = { zone: Zone ->
            realigned.workouts
                .filter { w ->
                    w.kind == WorkoutKind.QUALITY &&
                        PlanFixtures.leaves(w).any { PlanFixtures.zoneOf(it, realigned.bands) == zone }
                }.map { it.weekIndex }
                .toSet()
        }
        if (zones(Zone.I).isNotEmpty()) assertTrue(zones(Zone.T).size >= 3, "$weeks weeks: I ${zones(Zone.I)}, T ${zones(Zone.T)}")
        // From 10 weeks the plan has I work, so the I-before-T check runs (TEST-12).
        if (weeks >= 10) assertTrue(zones(Zone.I).isNotEmpty(), "$weeks weeks: no I week")
        // After the peak, race week, the plan's last.
        assertEquals(
            listOf(PlanPhaseName.TAPER),
            realigned.weeks.filter { (it.fullWeek ?: 0) > peak }.map { it.phase },
            "$weeks weeks",
        )
        assertEquals(
            spec.fullWeeks,
            realigned.weeks.single { w -> realigned.workouts.any { it.kind == WorkoutKind.RACE && it.weekIndex == w.index } }.fullWeek,
        )
    }

    /** The athlete's basis as the analysis computes it from [history] today (`AnalysisService`). */
    private fun todaysBasis(history: List<RunActivity>): ProgressionBasis =
        Analytics.volumeBasis(history, today.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), emptyList())

    @Test
    fun `AC 137, 138 a layoff over 28 days advises a new race and the later-race note, and still previews`() {
        val layoff = layoff(30)
        // The 10K peaks the week before race week, the week of 12 Apr, which the 30-day window reaches.
        val race = LocalDate.of(2027, 4, 24)
        val history = history(layoff)
        // Every week current volume counts is in the layoff, so today's basis has none (COR-1).
        val basis = todaysBasis(history)
        assertNull(basis.currentVolume)

        val proposal = Realigner.propose(input(plan(), history, basis = basis), raceDate = race.toKotlinLocalDate())

        val realigned = assertNotNull(proposal.plan, "${proposal.failingChecks}")
        // Built from the graded return's first level, a third of rule 0's pre-break mean, and judged and stored by it.
        val mean = 7 * RUN_MILES * METERS_PER_MILE
        assertEquals(mean * 0.33, assertNotNull(realigned.spec.currentVolume), 1e-6)
        assertEquals(realigned.spec.basis, proposal.basis)
        assertTrue(proposal.acceptable, "${proposal.failingChecks}")
        assertTrue(LayoffRule.NEW_RACE_ADVICE in proposal.notes, "${proposal.notes}")
        val note = assertNotNull(realigned.laterRaceNote, "the 30-day window runs into the peak week")
        assertTrue(note.message() in proposal.notes, "${proposal.notes}")
        assertEquals(race.toKotlinLocalDate(), proposal.raceDate)
    }

    @Test
    fun `AC 139 a moved race date regenerates the plan to it`() {
        val race = LocalDate.of(2027, 7, 3)

        val proposal = Realigner.propose(input(plan()), raceDate = race.toKotlinLocalDate())

        val realigned = assertNotNull(proposal.plan)
        assertEquals(race, realigned.spec.raceDate?.toJavaLocalDate())
        assertEquals(
            race,
            realigned.workouts
                .single { it.kind == WorkoutKind.RACE }
                .date
                .toJavaLocalDate(),
        )
        assertEquals(race.toKotlinLocalDate(), proposal.raceDate)
    }

    @Test
    fun `AC 140 a race fewer than 6 plan weeks away gives the note, no preview and no Accept, the date kept to edit`() {
        val race = mondayOnOrBefore(tomorrow).plusWeeks(4).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))

        val proposal = Realigner.propose(input(plan()), raceDate = race.toKotlinLocalDate())

        assertEquals(listOf(Realigner.TOO_CLOSE), proposal.notes)
        assertNull(proposal.plan)
        assertNull(proposal.shifted)
        assertEquals(emptyList(), proposal.diff)
        assertFalse(proposal.acceptable)
        assertEquals(race.toKotlinLocalDate(), proposal.raceDate)
        assertFalse(Realigner.propose(input(plan()), raceDate = today.toKotlinLocalDate()).acceptable, "a race today or past is too close")
    }

    @Test
    fun `too-hard AC 1-3 a Base or Maintenance plan offers Rebuild first and Shift later second only after a layoff`() {
        for (type in listOf(PlanType.BASE, PlanType.MAINTENANCE)) {
            val plan = plan(type)
            val after = Realigner.propose(input(plan, history(layoff(10))))
            assertEquals(listOf(RealignOption.REBUILD, RealignOption.SHIFT_LATER), after.options, "$type")
            assertEquals(RealignOption.REBUILD, after.option, "$type: Rebuild is taken unless Shift later is asked for")
            assertNotNull(after.plan)
            assertNull(after.shifted)
            val shifted = Realigner.propose(input(plan, history(layoff(10))), option = RealignOption.SHIFT_LATER)
            assertEquals(RealignOption.SHIFT_LATER, shifted.option)
            assertNotNull(shifted.shifted)
            assertNull(shifted.plan)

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
    fun `user feedback 2026-12-05 Shift later is offered only for a layoff that began on or after the plan's first day`() {
        // Eleven days missed through the day before yesterday, so still missed on the day a plan built during it is.
        val layoff = layoff(11)
        val during =
            plan(PlanType.BASE, built = layoff.first.toJavaLocalDate().plusDays(4), start = layoff.first.toJavaLocalDate().plusDays(4))
        val proposal = Realigner.propose(input(during, history(layoff)), option = RealignOption.SHIFT_LATER)
        assertEquals(layoff, proposal.layoff, "the plan was not built after it")
        assertEquals(listOf(RealignOption.REBUILD), proposal.options)
        assertEquals(RealignOption.REBUILD, proposal.option)
        assertNotNull(proposal.plan)

        val onFirstDay = plan(PlanType.BASE, built = layoff.first.toJavaLocalDate().minusDays(5), start = layoff.first.toJavaLocalDate())
        assertEquals(
            listOf(RealignOption.REBUILD, RealignOption.SHIFT_LATER),
            Realigner.propose(input(onFirstDay, history(layoff))).options,
            "a layoff from the plan's first day",
        )
    }

    @Test
    fun `AC 142 Shift later moves each workout from the layoff's first day by 14 days for a 10-day layoff, and caps the return`() {
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val input = input(plan, history(layoff))

        val proposal = Realigner.propose(input, option = RealignOption.SHIFT_LATER)

        val shifted = assertNotNull(proposal.shifted, "${proposal.failingChecks}")
        val expected =
            checkNotNull(input.plan).workouts.map { it.date.toJavaLocalDate().plusDays(14) }.filter {
                it > today &&
                    it.minusDays(14).toKotlinLocalDate() >= layoff.first
            }
        assertEquals(expected, shifted.workouts.map { it.date.toJavaLocalDate() })
        assertEquals(mondayOnOrBefore(tomorrow), shifted.folder.startDate?.toJavaLocalDate())
        val window = assertNotNull(GradedReturn.window(layoff))
        val mean = 7 * RUN_MILES * METERS_PER_MILE
        val capped = shifted.workouts.filter { window.covers(it.date) }
        assertTrue(capped.isNotEmpty())
        for (w in capped) {
            val cap =
                assertNotNull(
                    GradedReturn
                        .cap(
                            window,
                            w.date,
                            mean,
                            plan.spec.runsPerWeek,
                            VolumeUnit.DISTANCE_M,
                            DistanceUnit.MI,
                        )?.times(ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)),
                )
            assertTrue(w.volume <= cap + 1e-6, "${w.date}: ${w.volume} over $cap")
            assertEquals(WorkoutKind.EASY, w.kind)
        }
        assertEquals(DateStretch(layoff.first, today.toKotlinLocalDate()), proposal.intent.realignedLayoff)
        assertTrue(proposal.acceptable, "${proposal.failingChecks}")
    }

    @Test
    fun `REQUEST 14 a plan is realigned from today, or from tomorrow once today's run is done, and never touches an earlier day`() {
        val plan = plan()
        val notRun = Realigner.propose(input(plan))
        val ran = Realigner.propose(input(plan, history = history() + run(today)))

        val notRunPlan = assertNotNull(notRun.plan)
        val ranPlan = assertNotNull(ran.plan)
        assertEquals(today, notRunPlan.spec.startDate.toJavaLocalDate())
        assertTrue(notRunPlan.workouts.all { it.date >= today.toKotlinLocalDate() })
        assertEquals(tomorrow, ranPlan.spec.startDate.toJavaLocalDate())
        assertTrue(ranPlan.workouts.all { it.date > today.toKotlinLocalDate() }, "today's planned workout stays once run")
    }

    @Test
    fun `too-hard AC 18, 19 a Base rebuild lowers a target above the safe default to it and notes both`() {
        val plan = plan(PlanType.BASE)
        val recorded = plan.spec.volumeCeiling
        val current = 30 * METERS_PER_MILE
        // The new-territory cap binds, then the safe-ramp peak, then with no prior-year peak only the ramp is left.
        val targets =
            listOf(20 * METERS_PER_MILE, 30 * METERS_PER_MILE, null).map { peakWeek ->
                val basis = ProgressionBasis(currentVolume = current, recentLongestRun = 8 * METERS_PER_MILE, peakWeek = peakWeek)

                val proposal = Realigner.propose(input(plan, basis = basis))

                val spec = assertNotNull(proposal.plan, "$peakWeek: ${proposal.failingChecks}").spec
                val ramp = PlanGenerator.safeRampPeak(spec)
                val expected = peakWeek?.let { minOf(ramp, maxOf(current, it * NewTerritory.CAP_FACTOR)) } ?: ramp
                assertEquals(expected, spec.volumeCeiling, 1e-6, "$peakWeek")
                assertTrue(expected < recorded, "$peakWeek")
                val shown = { volume: Double -> formatVolume(method, volume) }
                val note = "Target ${shown(recorded)} → ${shown(expected)}: the safe default from your current running"
                assertTrue(note in proposal.notes, "$peakWeek: ${proposal.notes}")
                assertTrue(proposal.acceptable, "$peakWeek: ${proposal.failingChecks}")
                expected
            }
        assertEquals(2, targets.distinct().size, "the cap and the ramp each bind: $targets")
    }

    @Test
    fun `too-hard AC 18 a Base target at or under the safe default is kept, with no target note`() {
        val plan = plan(PlanType.BASE)

        val proposal = Realigner.propose(input(plan))

        val spec = assertNotNull(proposal.plan).spec
        assertTrue(PlanGenerator.safeRampPeak(spec) > plan.spec.volumeCeiling, "the safe default is above the recorded target")
        assertEquals(plan.spec.volumeCeiling, spec.volumeCeiling)
        assertTrue(proposal.notes.none { it.startsWith("Target ") }, "${proposal.notes}")
    }

    @Test
    fun `QA-12 a target a hair above the safe default shows no no-op target note`() {
        val plan = plan(PlanType.BASE)
        val basis = ProgressionBasis(currentVolume = 30 * METERS_PER_MILE, recentLongestRun = 8 * METERS_PER_MILE)
        val safe = assertNotNull(Realigner.propose(input(plan, basis = basis)).plan).spec.volumeCeiling
        // Recorded 0.02 mi above it: both read the same to a tenth of a mile.
        val base = input(plan, basis = basis)
        val hair = base.copy(realignInput = base.realignInput?.copy(peakCeiling = safe + 0.02 * METERS_PER_MILE))

        val proposal = Realigner.propose(hair)

        assertEquals(safe, assertNotNull(proposal.plan).spec.volumeCeiling, 1e-6)
        assertTrue(proposal.notes.none { it.startsWith("Target ") }, "${proposal.notes}")
    }

    @Test
    fun `QA-12 the too-hard card never rebuilds a plan to peak above its own highest week left, and says why first`() {
        // The card's rebuild stays at or under the plan's own highest week left, whatever target its record and today's
        // running would allow.
        val plan = plan(PlanType.BASE)
        val analysed = input(plan)
        val first = analysed.firstChangeableDay
        val left =
            checkNotNull(analysed.plan)
                .workouts
                .filter { it.date >= first && it.kind != WorkoutKind.RACE }
                .groupBy { mondayOnOrBefore(it.date) }
                .values
                .maxOf { week -> week.sumOf { it.volume } }
        // Today's running is already at that week, and the record's target 5 mi above it, as a target the plan never reached.
        val generous = ProgressionBasis(currentVolume = left, recentLongestRun = 12 * METERS_PER_MILE)
        val above =
            input(plan, basis = generous).let { it.copy(realignInput = it.realignInput?.copy(peakCeiling = left + 5 * METERS_PER_MILE)) }
        val unlowered = assertNotNull(Realigner.propose(above).plan)
        assertTrue(unlowered.weeks.maxOf { it.volume } > left + 1e-6, "a layoff card's rebuild would peak higher")

        val proposal = Realigner.propose(above, tooHard = true, tooHardReason = "You ran about 45% of it.")

        val rebuilt = assertNotNull(proposal.plan, "${proposal.failingChecks}")
        assertTrue(rebuilt.weeks.maxOf { it.volume } <= left + 1e-6, "${rebuilt.weeks.maxOf { it.volume }} vs $left")
        assertEquals("You ran about 45% of it.", proposal.notes.first())
        assertEquals("You ran about 45% of it.", proposal.tooHardReason)
        val shown = { v: Double -> formatVolume(method, v) }
        assertTrue(
            "Target ${shown(left + 5 * METERS_PER_MILE)} → ${shown(left)}: the plan's own highest week left" in proposal.notes,
            "${proposal.notes}",
        )
    }

    @Test
    fun `too-hard AC 20 a Maintenance rebuild holds at the current volume it was rebuilt from`() {
        val current = 30 * METERS_PER_MILE
        val basis = ProgressionBasis(currentVolume = current, recentLongestRun = 8 * METERS_PER_MILE)

        val proposal = Realigner.propose(input(plan(PlanType.MAINTENANCE), basis = basis))

        val realigned = assertNotNull(proposal.plan, "${proposal.failingChecks}")
        assertEquals(current, realigned.spec.currentVolume)
        val tolerance = ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)
        val full = realigned.weeks.filter { it.fullWeek != null }
        assertTrue(full.isNotEmpty())
        full.forEach { assertEquals(current, it.volume, tolerance, "full week ${it.fullWeek}") }
        assertTrue(proposal.notes.none { it.startsWith("Target ") }, "${proposal.notes}")
    }

    @Test
    fun `too-hard AC 4 a layoff card on a Base plan says it is rebuilt from today, or tomorrow once today's run is done`() {
        val history = history(layoff(10))
        val plan = plan(PlanType.BASE)

        val today = realignCards(input(plan, history)).single()
        val tomorrow = realignCards(input(plan, history + run(this.today))).single()

        assertTrue("it is rebuilt from today from your current fitness" in today.reason, today.reason)
        assertTrue("it is rebuilt from tomorrow from your current fitness" in tomorrow.reason, tomorrow.reason)
        assertEquals(RealignOption.REBUILD, (today.action as SuggestionAction.Realign).proposal.option)
    }

    @Test
    fun `AC 143 Rebuild from this week keeps a Base plan's last full week, else 6 weeks, and gives Maintenance 16`() {
        val base = Realigner.propose(input(plan(PlanType.BASE, baseWeeks = 12)), option = RealignOption.REBUILD)
        val spec = assertNotNull(base.plan).spec
        assertEquals(today, spec.startDate.toJavaLocalDate())
        // The 12-week plan from 15 Feb ends on Sunday 9 May.
        assertEquals(LocalDate.of(2027, 5, 9), spec.endDate.toJavaLocalDate())

        val short = Realigner.propose(input(plan(PlanType.BASE, baseWeeks = 6)), option = RealignOption.REBUILD)
        assertEquals(PlanGoal.Base(PlanRequestValidator.BASE_WEEKS.first), assertNotNull(short.plan).spec.goal)

        val maintenance = Realigner.propose(input(plan(PlanType.MAINTENANCE)))
        val maintenancePlan = assertNotNull(maintenance.plan)
        assertEquals(PlanGoal.Maintenance, maintenancePlan.spec.goal)
        assertEquals(PlanRequestValidator.MAINTENANCE_WEEKS, maintenancePlan.spec.fullWeeks)
    }

    @Test
    fun `AC 144 one diff line per week from tomorrow's to the later last week, with each plan's volume and titles`() {
        val plan = plan()
        val input = input(plan)
        val race = checkNotNull(plan.spec.raceDate?.toJavaLocalDate()).plusWeeks(2)

        val proposal = Realigner.propose(input, raceDate = race.toKotlinLocalDate())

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
        val current = checkNotNull(input.plan).workouts.filter { it.date > today.toKotlinLocalDate() }
        val proposed = assertNotNull(proposal.plan).workouts
        weeks.zip(proposal.diff).forEach { (monday, diff) ->
            assertEquals(
                line(current.filter { mondayOnOrBefore(it.date) == monday.toKotlinLocalDate() }.map { it.workout.name to it.volume }),
                diff.now,
                "$monday",
            )
            assertEquals(
                line(proposed.filter { mondayOnOrBefore(it.date) == monday.toKotlinLocalDate() }.map { it.name to it.volume }),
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

        val proposal = Realigner.propose(input(plan, history(layoff), intent = low), option = RealignOption.SHIFT_LATER)

        assertNotNull(proposal.shifted)
        assertTrue(checkNotNull(Rule.R1.checkName) in proposal.failingChecks, "${proposal.failingChecks}")
        assertFalse(proposal.acceptable)
    }

    @Test
    fun `AC 148 the goal moves 1 percent per full week of the layoff, from the goal before it`() {
        val layoff = layoff(10)

        val proposal = Realigner.propose(input(plan(), history(layoff), goal = GOAL_50_00))

        assertEquals(
            GoalUpdate(GOAL_50_30, GoalBeforeLayoff(layoff.first, GOAL_50_00, layoff.last)),
            proposal.goal,
        )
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
        val input = input(plan, history(layoff), periods = listOf(period(away.first.toJavaLocalDate(), away.last.toJavaLocalDate())))
        assertTrue(
            checkNotNull(input.plan).workouts.any {
                it.date in
                    LocalDate.of(2027, 3, 18).toKotlinLocalDate()..LocalDate.of(2027, 3, 24).toKotlinLocalDate()
            },
        )

        val proposal = Realigner.propose(input, option = RealignOption.SHIFT_LATER)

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
        val race = checkNotNull(plan.spec.raceDate?.toJavaLocalDate())
        val periods = listOf(period(race.minusDays(2), race.plusDays(1)))
        val input = input(plan, periods = periods)

        val proposal = Realigner.propose(input)

        assertTrue(PlanNotes.raceDayInside(input.calendarSpans.single()) in proposal.notes, "${proposal.notes}")
        assertEquals(
            race,
            assertNotNull(proposal.plan)
                .workouts
                .single { it.kind == WorkoutKind.RACE }
                .date
                .toJavaLocalDate(),
        )
        // Accept follows the gate, which the race inside the stretch passes (TEST-13).
        assertEquals(emptyList(), proposal.failingChecks)
        assertTrue(proposal.acceptable)
    }

    private fun realignCards(input: AnalysisInput): List<Suggestion> = RulesEngine.analyse(input).filter { it.ruleId == RuleIds.REALIGN }

    @Test
    fun `AC 133 a layoff whose window reaches today gives one Realign card on a Race, Base or Maintenance plan built here`() {
        for (type in listOf(PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE)) {
            val input = input(plan(type), history(layoff(10)))

            val card = realignCards(input).single()

            val proposal = (card.action as SuggestionAction.Realign).proposal
            assertEquals(Realigner.propose(input), proposal, "$type")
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
    fun `user feedback 2026-12-05 a plan built after a layoff ended gets no rule 0 card and no Realign card for it`() {
        // Seven days missed, ending five days before a Base plan is built from today: built from the fitness they left.
        val layoff = DateStretch(today.minusDays(11), today.minusDays(5))
        val built = plan(PlanType.BASE, built = today, start = today)
        val intent = DtoMapping.planIntent(DtoMapping.planRecord(built, FOLDER_ID, OWNER, OWNER))
        assertEquals(today.toKotlinLocalDate(), intent.builtOn, "the record stores the build day")
        val rule0 = { i: AnalysisInput -> RulesEngine.analyse(i).filter { it.ruleId == RuleIds.rule(0) } }
        for (day in listOf(today, tomorrow)) {
            val input = input(built, history(layoff), intent = intent, goal = GOAL_50_00, day = day)

            assertNull(LayoffRule.layoff(input), "$day")
            assertEquals(emptyList(), rule0(input), "$day")
            assertEquals(emptyList(), realignCards(input), "$day")
        }

        // A record from before the build day was stored returns from it as before.
        val legacy = input(built, history(layoff), intent = intent.copy(builtOn = null))
        assertTrue(rule0(legacy).any { it.targetWorkoutId != null })
        assertEquals(1, realignCards(legacy).size)
        val rebuilt = assertNotNull(Realigner.propose(legacy).plan)
        assertEquals(today.toKotlinLocalDate(), rebuilt.intent.builtOn, "a rebuild is built today")
        // A layoff that starts after the plan was built still gives both.
        val earlier = plan(PlanType.BASE)
        val after =
            input(earlier, history(layoff(10)), intent = DtoMapping.planIntent(DtoMapping.planRecord(earlier, FOLDER_ID, OWNER, OWNER)))
        assertTrue(checkNotNull(after.planIntent.builtOn) < layoff(10).first)
        assertTrue(rule0(after).any { it.targetWorkoutId != null })
        assertEquals(1, realignCards(after).size)
    }

    @Test
    fun `a layoff still running through yesterday gets its cards from a plan built today, one that ended before the build does not`() {
        val built = plan(PlanType.BASE, built = today, start = today)
        val intent = DtoMapping.planIntent(DtoMapping.planRecord(built, FOLDER_ID, OWNER, OWNER))
        assertEquals(today.toKotlinLocalDate(), intent.builtOn, "the record stores the build day")
        val rule0 = { i: AnalysisInput -> RulesEngine.analyse(i).filter { it.ruleId == RuleIds.rule(0) } }
        // Seven days missed through yesterday and no run yet today: the layoff may still be running.
        val ongoing = DateStretch(today.minusDays(7), today.minusDays(1))
        val running = input(built, history(ongoing), intent = intent, goal = GOAL_50_00)

        assertEquals(ongoing, LayoffRule.layoff(running))
        assertTrue(rule0(running).isNotEmpty())
        assertEquals(1, realignCards(running).size)
        // The user's case: seven days missed, ending five days before the build.
        val ended = input(built, history(DateStretch(today.minusDays(11), today.minusDays(5))), intent = intent, goal = GOAL_50_00)
        assertNull(LayoffRule.layoff(ended))
        assertEquals(emptyList(), rule0(ended))
        assertEquals(emptyList(), realignCards(ended))
    }

    @Test
    fun `inputs built apart from the same values give the same proposal`() {
        for (type in listOf(PlanType.RACE, PlanType.BASE)) {
            val build = { input(plan(type), history(layoff(10)), periods = listOf(period(tomorrow, tomorrow.plusDays(2)))) }

            assertEquals(Realigner.propose(build()), Realigner.propose(build()), "$type")
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [28, 29])
    fun `AC 137 the new-race advice comes only past 28 days, and never keeps Accept from a plan that passes its gate`(days: Int) {
        val history = history(layoff(days))

        val proposal =
            Realigner.propose(
                input(plan(), history, basis = todaysBasis(history)),
                raceDate = LocalDate.of(2027, 5, 29).toKotlinLocalDate(),
            )

        assertEquals(days > GoalMove.NEW_RACE_AFTER_DAYS, LayoffRule.NEW_RACE_ADVICE in proposal.notes, "${proposal.notes}")
        assertNotNull(proposal.plan, "${proposal.failingChecks} ${todaysBasis(history)}")
        assertEquals(emptyList(), proposal.failingChecks)
        assertTrue(proposal.acceptable)
    }

    @Test
    fun `AC 137 a Base plan, with no race to change, gets no new-race advice after a long layoff`() {
        val history = history(layoff(30))

        for (option in RealignOption.entries) {
            val proposal = Realigner.propose(input(plan(PlanType.BASE), history, basis = todaysBasis(history)), option = option)

            assertFalse(LayoffRule.NEW_RACE_ADVICE in proposal.notes, "$option: ${proposal.notes}")
        }
    }

    @Test
    fun `AC 134 a record's non-default values come through to the rebuilt plan`() {
        val limited = mapOf(DayOfWeek.THURSDAY to 40 * 60)
        val request =
            PlanFixtures
                .athleteRequest(
                    method,
                    weeks = RACE_WEEKS,
                    downWeekEvery = 3,
                    limitedWeekdays = limited,
                    unavailable = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
                    longRunDay = DayOfWeek.SATURDAY,
                    raceDay = DayOfWeek.SUNDAY,
                ).copy(today = planStart.minusDays(5).toKotlinLocalDate(), startDate = planStart.toKotlinLocalDate())
        val plan = PlanFixtures.generate(request)
        val input = input(plan)

        val spec = assertNotNull(Realigner.propose(input).plan, "${Realigner.propose(input).failingChecks}").spec

        assertEquals(3, spec.downWeekEvery)
        assertEquals(limited.mapKeys { kotlinx.datetime.DayOfWeek.valueOf(it.key.name) }, spec.limitedWeekdays)
        assertEquals(kotlinx.datetime.DayOfWeek.SATURDAY, spec.longRunDay)
        val record = { p: GeneratedPlan -> DtoMapping.planRecord(p, FOLDER_ID, OWNER, OWNER) }
        val runDays = checkNotNull(record(plan).runDays)
        assertFalse("MONDAY" in runDays || "FRIDAY" in runDays, "$runDays")
        assertEquals(runDays, record(checkNotNull(Realigner.propose(input).plan)).runDays)
    }

    @Test
    fun `AC 145 a shifted workout whose title no longer matches its steps fails the verifier, and Accept is disabled`() {
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val input = input(plan, history(layoff))
        val analysed = checkNotNull(input.plan)
        // A workout after the layoff's window that the athlete renamed: Shift later moves it as it is.
        val renamed = analysed.workouts.last { it.kind == WorkoutKind.EASY }
        val workouts = analysed.workouts.map { if (it == renamed) it.workout.copy(name = "Renamed run") else it.workout }
        val reread =
            WorkoutClassifier.classify(
                analysed.folder,
                workouts,
                method,
                null,
                requestedStartDate = analysed.requestedStartDate,
            )

        val proposal = Realigner.propose(input.copy(plan = reread), option = RealignOption.SHIFT_LATER)

        assertNotNull(proposal.shifted)
        assertTrue(CheckNames.TITLE in proposal.failingChecks, "${proposal.failingChecks}")
        assertFalse(proposal.acceptable)
    }

    @Test
    fun `AC 148 a goal moved for the layoff and an added away stretch is stored for both, and rule 0 then leaves it`() {
        // A 10-day layoff to 16 Mar, then a 7-day trip in April the plan was not built around.
        val layoff = layoff(10)
        val trip = DateStretch(LocalDate.of(2027, 4, 12), LocalDate.of(2027, 4, 18))
        val input =
            input(
                plan(),
                history(layoff),
                periods = listOf(period(trip.first.toJavaLocalDate(), trip.last.toJavaLocalDate())),
                goal = GOAL_50_00,
            )

        val proposal = Realigner.propose(input)

        // One full week each: 2%.
        val moved = GoalUpdate(GOAL_51_00, GoalBeforeLayoff(layoff.first, GOAL_50_00, trip.last))
        assertEquals(moved, proposal.goal)
        // After Accept the record stores the moved goal and the realigned layoff; rule 0's goal card keeps it (COR-5).
        val accepted =
            input.copy(
                goalTimeSec = moved.goalSec,
                goalBeforeLayoff = moved.from,
                planIntent = input.planIntent.copy(realignedLayoff = proposal.intent.realignedLayoff),
            )
        val goalCards = RulesEngine.analyse(accepted).filter { it.ruleId == RuleIds.rule(0) && it.targetWorkoutId == null }
        assertTrue(goalCards.isNotEmpty())
        assertTrue(goalCards.none { it.action is SuggestionAction.StoreGoal }, "${goalCards.map { it.reason }}")
    }

    @Test
    fun `Shift later records an away period already under way at its full extent, so no Away card follows Accept`() {
        // A 10-day layoff to 16 Mar and a holiday from 17 Mar, which has begun, to 25 Mar.
        val layoff = layoff(10)
        val holiday = DateStretch(LocalDate.of(2027, 3, 17), LocalDate.of(2027, 3, 25))
        val plan = plan(PlanType.BASE)
        val input = input(plan, history(layoff), periods = listOf(period(holiday.first.toJavaLocalDate(), holiday.last.toJavaLocalDate())))

        val proposal = Realigner.propose(input, option = RealignOption.SHIFT_LATER)

        val shifted = assertNotNull(proposal.shifted)
        assertTrue(holiday in proposal.intent.awayStretches, "${proposal.intent.awayStretches}")
        val accepted = input.copy(plan = shifted, planIntent = proposal.intent, planBasis = proposal.basis)
        assertEquals(emptyList(), RulesEngine.analyse(accepted).filter { it.ruleId == RuleIds.AWAY }.map { it.reason })
    }

    @Test
    fun `Shift later is judged by the basis its record stores, today's, so the plan it writes gives no rule 1 card`() {
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val history = history(layoff)
        val basis = todaysBasis(history)
        val input = input(plan, history, basis = basis)

        val proposal = Realigner.propose(input, option = RealignOption.SHIFT_LATER)

        assertEquals(basis, proposal.basis, "today's, not the replaced record's")
        val shifted = assertNotNull(proposal.shifted)
        val accepted = input.copy(plan = shifted, planIntent = proposal.intent, planBasis = proposal.basis)
        val rule1 = RulesEngine.analyse(accepted).filter { it.ruleId == RuleIds.rule(1) }
        assertEquals(proposal.acceptable, rule1.isEmpty(), "${proposal.failingChecks}: ${rule1.map { it.reason }}")
    }

    @Test
    fun `AC 229 Shift later eases what lands on a limited day, moves a long run off an away day, and caps the away window`() {
        // A 10-day layoff shifts 18-24 Mar onto 1-7 Apr; 1 Apr is away, and 6 Apr limited to 30 minutes.
        val layoff = layoff(10)
        val plan = plan(PlanType.BASE)
        val analysed = checkNotNull(input(plan).plan)
        val shift = 14L
        val longDay =
            analysed.workouts
                .first {
                    it.kind == WorkoutKind.LONG &&
                        it.date >=
                        layoff.first
                            .toJavaLocalDate()
                            .plusDays(7)
                            .toKotlinLocalDate()
                }.date
                .toJavaLocalDate()
        val away = DateStretch(longDay.plusDays(shift), longDay.plusDays(shift))
        val session =
            analysed.workouts.first {
                it.kind == WorkoutKind.QUALITY &&
                    it.date
                        .toJavaLocalDate()
                        .plusDays(shift)
                        .toKotlinLocalDate() > away.last
            }
        val limitedDay = session.date.toJavaLocalDate().plusDays(shift)
        val periods =
            listOf(
                period(away.first.toJavaLocalDate(), away.last.toJavaLocalDate()),
                AwayPeriodRecord("$limitedDay", "$limitedDay", "LIMITED", maxMinutes = 30),
            )
        val input = input(plan, history(layoff), periods = periods)

        val proposal = Realigner.propose(input, option = RealignOption.SHIFT_LATER)

        val shifted = assertNotNull(proposal.shifted)
        assertEquals(emptyList(), shifted.workouts.filter { it.date == away.first }.map { it.workout.name })
        // The long run landing on the away day moves to another day of its week.
        val week = mondayOnOrBefore(away.first.toJavaLocalDate())
        assertTrue(
            shifted.workouts.any {
                it.kind == WorkoutKind.LONG && mondayOnOrBefore(it.date) == week.toKotlinLocalDate()
            },
            "${shifted.workouts}",
        )
        // The session landing on the limited day becomes one easy step within its cap.
        val onLimited = shifted.workouts.single { it.date == limitedDay.toKotlinLocalDate() }
        assertEquals(WorkoutKind.EASY, onLimited.kind)
        val steps = checkNotNull(onLimited.workout.doc).steps
        assertEquals(1, steps.size)
        assertTrue(
            limitedDay.toKotlinLocalDate() to 30 * 60 in
                proposal.limitedSpans.map {
                    it.first.first to it.second
                },
            "${proposal.limitedSpans}",
        )
        assertTrue(proposal.acceptable, "${proposal.failingChecks}")
    }

    @Test
    fun `AC 139 a race date past 30 plan weeks, even the last date there is, is refused at once with no preview`() {
        val far = mondayOnOrBefore(tomorrow).plusWeeks(30).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))

        for (race in listOf(far, LocalDate.of(999_999_999, 12, 31))) {
            val proposal =
                assertTimeoutPreemptively(Duration.ofSeconds(5)) { Realigner.propose(input(plan()), raceDate = race.toKotlinLocalDate()) }

            assertNull(proposal.plan)
            assertEquals(race.toKotlinLocalDate(), proposal.raceDate, "kept to edit")
            assertEquals(1, proposal.failingChecks.size, "${proposal.failingChecks}")
            assertTrue(
                proposal.failingChecks.single().startsWith("The race date ${formatDisplayDate(race)} makes a"),
                "${proposal.failingChecks}",
            )
            assertFalse(proposal.acceptable)
        }
    }

    @Test
    fun `AC 140 a race moved from too close to 10 weeks out previews and can be accepted`() {
        val close = mondayOnOrBefore(tomorrow).plusWeeks(4).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
        val input = input(plan())
        val tooClose = Realigner.propose(input, raceDate = close.toKotlinLocalDate())
        assertFalse(tooClose.acceptable)

        val later = Realigner.propose(input, raceDate = close.plusWeeks(6).toKotlinLocalDate(), option = tooClose.option)

        assertNotNull(later.plan)
        assertTrue(later.acceptable, "${later.failingChecks}")
    }

    private companion object {
        const val RACE_WEEKS = 16
        const val BASE_WEEKS = 12
        const val FOLDER_ID = 610L
        const val OWNER = "i900071"
    }
}
