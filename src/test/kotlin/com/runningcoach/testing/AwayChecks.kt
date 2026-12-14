package com.runningcoach.testing

import com.runningcoach.domain.Availability
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ReturnKind
import com.runningcoach.domain.ReturnWindow
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.desktopSchedule
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.schedule
import com.runningcoach.domain.volume
import com.runningcoach.domain.weekIndexFrom
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SPEC AC 25, 29–43, 46, 50–53, 58, 182, 208, 209, 212 and 213 on a plan built around time away and limited days, measured
 * from its steps against the same spec without them, never from the generator's own figures.
 */
object AwayChecks {
    private const val EPSILON = 1e-6

    // The steps a return-window run may carry after its easy step: strides, only in a Daniels thirds window's last
    // third (SPEC AC 34).
    private val STRIDE_LABELS = setOf(StepLabels.STRIDES, StepLabels.WALK_BACK)

    /**
     * The AC above on [plan] against [noAway], the same spec without away days or limited days, plus no plan-check
     * finding (AC 178), no pre-write FAIL and a passing race-date check (AC 179, 195). A plan without a race keeps the
     * same away rules and shows no later-race note (AC 49); the race and the race plan's shape (AC 182) are left out.
     */
    fun assertAwayPlan(
        plan: GeneratedPlan,
        noAway: GeneratedPlan,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val schedule = desktopSchedule(spec)
        val availability = spec.availability
        val unavailable =
            availability.days
                .filterValues { it.availability == Availability.UNAVAILABLE }
                .keys
                .map { it.toJavaLocalDate() }
                .toSet()
        val awayDates = unavailable - setOfNotNull(spec.raceDate?.toJavaLocalDate())
        val datedLimited =
            availability.days
                .filterValues { it.availability == Availability.LIMITED }
                .keys
                .map { it.toJavaLocalDate() }
                .toSet() -
                setOfNotNull(spec.raceDate?.toJavaLocalDate())
        val windows = PlanIntent(awayStretches = availability.awayStretches()).returnWindows(spec.startDate)
        val inWindow = { date: LocalDate -> windows.any { it.covers(date.toKotlinLocalDate()) } }
        val limited = { date: LocalDate ->
            date in datedLimited ||
                (
                    date != spec.raceDate?.toJavaLocalDate() &&
                        kotlinx.datetime.DayOfWeek.valueOf(
                            date.dayOfWeek.name,
                        ) in spec.limitedWeekdays
                )
        }
        val blocked = { date: LocalDate -> date in awayDates || limited(date) || inWindow(date) }
        // A run held to a cap: on a capped limited weekday or dated limited day, or in a halves or thirds window (AC 33, 51, 58).
        val capped = { date: LocalDate ->
            spec.limitedWeekdays[kotlinx.datetime.DayOfWeek.valueOf(date.dayOfWeek.name)] != null ||
                availability.at(date.toKotlinLocalDate()).let { it.availability == Availability.LIMITED && it.capSec != null } ||
                windows.any { GradedReturn.share(it, date.toKotlinLocalDate()) != null }
        }
        val raceWeek = spec.weeks - 1
        val datesOf = { week: Int -> DayOfWeek.entries.map { PlanFixtures.day(week, it, spec.folderStart.toJavaLocalDate()) } }
        // A week built around time away, which AC 39 holds and AC 182 leaves out; a weekday-limited date is none (AC 233).
        val held = { week: Int -> datesOf(week).any { it in awayDates || it in datedLimited || inWindow(it) } }
        val others = { p: GeneratedPlan, week: Int -> p.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE } }
        val volume = { workouts: List<PlannedWorkout> -> workouts.sumOf { PlanFixtures.stepVolume(it, unit) } }
        // The plan with down weeks Off: a down week stands for the week it replaced (AC 35), and a week [noAway] makes a
        // down week that this plan's held weeks keep from being one (AC 96) is measured against the week it replaced.
        val off = if (plan.weeks.any { it.downWeek } || noAway.weeks.any { it.downWeek }) offPlans(plan, noAway) else plan to noAway
        val target = { week: Int -> if (noAway.weeks[week].downWeek && !plan.weeks[week].downWeek) off.second else noAway }

        fun spikeReference(
            candidate: GeneratedPlan,
            date: LocalDate,
        ): Double? {
            val history = RunSpikeGuard.withPostRace(candidate.spec.basis.recentRuns, candidate.intent, unit)
            return RunSpikeGuard.recentLongest(
                date.toKotlinLocalDate(),
                history +
                    candidate.workouts
                        .filter { it.kind != WorkoutKind.RACE && it.date < date.toKotlinLocalDate() }
                        .map { RunVolume(it.date, it.volume) },
            )
        }

        plan.workouts.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.date.toJavaLocalDate() !in awayDates, "AC 25 $it") }
        val raced = spec.raceDate?.toJavaLocalDate() != null
        if (raced) {
            val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
            val noAwayRace = noAway.workouts.single { it.kind == WorkoutKind.RACE }
            assertEquals(
                listOf(noAwayRace.date, noAwayRace.name, noAwayRace.description),
                listOf(race.date, race.name, race.description),
                "AC 208",
            )
            assertEquals(
                CheckStatus.PASS,
                PlanVerifier
                    .preWrite(plan, PlanFixtures.TODAY.toKotlinLocalDate())
                    .checks
                    .single { it.name == CheckNames.RACE_DATE }
                    .status,
            )
        }
        assertEquals(
            noAway.weeks.map {
                listOf(it.index, it.fullWeek, it.phase)
            },
            plan.weeks.map { listOf(it.index, it.fullWeek, it.phase) },
            "AC 43",
        )

        for (week in spec.leadInWeeks..raceWeek) {
            val days = if (raced && week == raceWeek) schedule.raceWeekEasyDays else schedule.runDays
            val away = days.filter { PlanFixtures.day(week, it, spec.folderStart.toJavaLocalDate()) in awayDates }
            if (away.isNotEmpty()) {
                val bound = volume(others(target(week), week)) * (days.size - away.size) / days.size
                assertTrue(volume(others(plan, week)) <= bound + EPSILON, "AC 29, 209 week $week ${volume(others(plan, week))} over $bound")
                others(
                    plan,
                    week,
                ).forEach { assertTrue(it.date.toJavaLocalDate().dayOfWeek in days - away.toSet(), "AC 29 week $week $it") }
                if (away.size == days.size) assertEquals(emptyList(), others(plan, week), "AC 40 week $week")
            }
            if ((!raced || week < raceWeek) && others(plan, week).size == 1) {
                assertEquals(WorkoutKind.EASY, others(plan, week).single().kind, "AC 40 week $week")
            }
            if (!held(week)) continue
            assertTrue(volume(others(plan, week)) <= spec.volumeCeiling + EPSILON, "AC 39 ceiling week $week")
            others(plan, week).filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.forEach {
                assertTrue(PlanFixtures.leaves(it).first().volume(unit) >= method.easyRunMinimum - EPSILON, "AC 39 minimum $it")
            }
            // Only the last training week may take the share exception the taper allows. A run capped by its limited day
            // or return window counts as a run fewer (the share ruling of batch D).
            val long = others(plan, week).singleOrNull { it.kind == WorkoutKind.LONG }
            if (long != null && week < raceWeek - 1) {
                val capped = others(plan, week).count { it.kind == WorkoutKind.EASY && capped(it.date.toJavaLocalDate()) }
                assertTrue(method.longRunPassesShare(long.volume, others(plan, week).map { it.volume }, capped), "AC 39 share week $week")
            }
        }

        // AC 53: a full week whose held days are dated limited days only keeps its target less what their caps take;
        // a cap under the method minimum takes the whole run (AC 52).
        for (week in spec.leadInWeeks until raceWeek) {
            val dates = datesOf(week)
            val limitedDates = dates.filter { it in datedLimited }
            if (limitedDates.isEmpty() || dates.any { it in awayDates || inWindow(it) }) continue
            val removed =
                limitedDates.sumOf { date ->
                    val run =
                        noAway.workouts.filter { it.date.toJavaLocalDate() == date && it.kind != WorkoutKind.RACE }.sumOf {
                            PlanFixtures.stepVolume(
                                it,
                                unit,
                            )
                        }
                    val capSec =
                        listOfNotNull(
                            availability.at(date.toKotlinLocalDate()).capSec,
                            spec.limitedWeekdays[kotlinx.datetime.DayOfWeek.valueOf(date.dayOfWeek.name)],
                        ).minOrNull()
                    val cap =
                        capSec
                            ?.let {
                                ProgressionRule.capVolume(it, unit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                                    ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
                            }?.let { if (it < method.easyRunMinimum - EPSILON) 0.0 else it }
                    (run - (cap ?: run)).coerceAtLeast(0.0)
                }
            val kept = volume(others(target(week), week)) - removed - ProgressionRule.roundingTolerance(unit)
            assertTrue(volume(others(plan, week)) >= kept - EPSILON, "AC 53 week $week ${volume(others(plan, week))} under $kept")
        }

        // AC 182: the weeks not held stay under the unscaled peak, and the taper ones fall strictly.
        val peak = spec.peakWeekIndex
        if (spec.goal.type == PlanType.RACE) {
            val volumes = (0..raceWeek).map { PlanFixtures.weekStepVolume(plan, it, unit) }
            // A rolling spike cap can lower the no-away plan's materialized peak without lowering the allowed level.
            val unscaledPeak = PlanGenerator.safeRampPeak(spec)
            (0 until raceWeek).filterNot(held).forEach { week ->
                val historyChanged =
                    others(plan, week).any { run ->
                        spikeReference(plan, run.date.toJavaLocalDate()) !=
                            spikeReference(noAway, run.date.toJavaLocalDate())
                    }
                if (!historyChanged) {
                    val rounding = ProgressionRule.roundingTolerance(unit)
                    assertTrue(
                        volumes[week] <= unscaledPeak + rounding + EPSILON,
                        "AC 182 week $week ${volumes[week]} above $unscaledPeak",
                    )
                }
            }
            (peak + 1 until raceWeek).filter { !held(it) && !held(it - 1) }.forEach {
                assertTrue(volumes[it] < volumes[it - 1], "AC 182 taper week $it")
            }
        }

        // AC 41, 42, 50: no long run or session on a blocked day; a moved long run takes the nearest open run day.
        for (workout in plan.workouts.filter { it.kind == WorkoutKind.LONG || it.kind == WorkoutKind.QUALITY }) {
            assertTrue(!blocked(workout.date.toJavaLocalDate()), "AC 41, 42, 50 ${workout.kind} on a held day: $workout")
        }
        for (long in plan.workouts.filter { it.kind == WorkoutKind.LONG && it.weekIndex >= spec.leadInWeeks }) {
            val ownDay = PlanFixtures.day(long.weekIndex, DayOfWeek.valueOf(spec.longRunDay.name), spec.folderStart.toJavaLocalDate())
            if (long.date.toJavaLocalDate() == ownDay) continue
            assertTrue(blocked(ownDay), "AC 41 long run moved off an open day: $long")
            val open = schedule.runDays.filterNot { blocked(PlanFixtures.day(long.weekIndex, it, spec.folderStart.toJavaLocalDate())) }
            val nearest = open.minWith(compareBy({ abs(it.value - (spec.longRunDay.ordinal + 1)) }, { it.value }))
            assertEquals(nearest, long.date.toJavaLocalDate().dayOfWeek, "AC 41 nearest open day in week ${long.weekIndex}")
        }

        // AC 46: the later-race note shows exactly when a return window reaches the peak week, a taper week or race week.
        if (raced) {
            val peakMonday = spec.folderStart.toJavaLocalDate().plusWeeks(peak.toLong())
            val raceWeekSunday =
                spec.folderStart
                    .toJavaLocalDate()
                    .plusWeeks(raceWeek.toLong())
                    .plusDays(DayOfWeek.entries.size - 1L)
            val intoPeak = windows.any { it.last >= peakMonday.toKotlinLocalDate() && it.first <= raceWeekSunday.toKotlinLocalDate() }
            assertEquals(intoPeak, plan.laterRaceNote != null, "AC 46 later-race note ${plan.laterRaceNote}")
        } else {
            assertNull(plan.laterRaceNote, "AC 49 later-race note")
        }

        assertReturnRuns(plan, off.first, windows, held, limited)
        assertLimitedRuns(plan, limited)
        assertEasyOnlyKeepsVolume(plan, noAway, windows, held, awayDates, datedLimited)

        // AC 212: in the lead-in only its away and held days differ, unless an earlier planned run changes the 30-day
        // reference for that date.
        if (spec.leadInWeeks == 1) {
            val leadIn = { p: GeneratedPlan ->
                p.workouts
                    .filter { it.weekIndex == 0 && !limited(it.date.toJavaLocalDate()) && !inWindow(it.date.toJavaLocalDate()) }
                    .associate { it.date.toJavaLocalDate() to listOf(it.day, it.name, it.description, it.volume) }
            }
            val noAwayLeadIn =
                noAway.workouts
                    .filter {
                        it.weekIndex == 0 &&
                            it.date.toJavaLocalDate() !in awayDates &&
                            !limited(it.date.toJavaLocalDate()) &&
                            !inWindow(it.date.toJavaLocalDate())
                    }.associate { it.date.toJavaLocalDate() to listOf(it.day, it.name, it.description, it.volume) }
            val planLeadIn = leadIn(plan)
            val firstFullWeek = spec.weekIndex(1)
            val firstFullWeekChanged =
                abs(
                    PlanFixtures.weekStepVolume(plan, firstFullWeek, unit) -
                        PlanFixtures.weekStepVolume(noAway, firstFullWeek, unit),
                ) > EPSILON
            val unchangedSpikeReferences =
                (noAwayLeadIn.keys + planLeadIn.keys)
                    .filter { date ->
                        spikeReference(plan, date) == spikeReference(noAway, date)
                    }.toSet()
                    .takeUnless { firstFullWeekChanged }
                    .orEmpty()
            assertEquals(
                noAwayLeadIn.filterKeys { it in unchangedSpikeReferences },
                planLeadIn.filterKeys { it in unchangedSpikeReferences },
                "AC 212",
            )
        }

        PlanFixtures.assertIntentHolds(plan)
    }

    /**
     * AC 32–37: every run in a return window, the race aside, is one easy step at the E band, within the lowest cap of
     * the windows covering its day; only a Daniels thirds window's last third may carry strides, on one run a week.
     */
    private fun assertReturnRuns(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        windows: List<ReturnWindow>,
        held: (Int) -> Boolean,
        limited: (LocalDate) -> Boolean,
    ) {
        val spec = plan.spec
        val unit = spec.method.volumeUnit
        val runs =
            plan.workouts.filter {
                it.kind != WorkoutKind.RACE &&
                    windows.any { w -> w.covers(it.date.toJavaLocalDate().toKotlinLocalDate()) }
            }
        for (run in runs) {
            val covering = windows.filter { it.covers(run.date.toJavaLocalDate().toKotlinLocalDate()) }
            val leaves = PlanFixtures.leaves(run)
            assertEquals(WorkoutKind.EASY, run.kind, "AC 32-34 $run")
            assertTrue(leaves.first().hasLabel(StepLabels.EASY), "AC 32-34 $run")
            assertEquals(plan.bands.e, leaves.first().pace, "AC 36 $run")
            val strides =
                spec.method.id == MethodId.DANIELS &&
                    !limited(run.date.toJavaLocalDate()) &&
                    covering.all { GradedReturn.stridesAllowed(it, run.date.toJavaLocalDate().toKotlinLocalDate()) }
            leaves.drop(1).forEach { leaf -> assertTrue(strides && STRIDE_LABELS.any { leaf.hasLabel(it) }, "AC 32-34 step $leaf in $run") }
            val cap =
                covering
                    .mapNotNull { w ->
                        GradedReturn
                            .cap(
                                w,
                                run.date.toJavaLocalDate().toKotlinLocalDate(),
                                vPre(plan, off, w, held),
                                spec.runsPerWeek,
                                unit,
                                DistanceUnit.MI,
                            )?.times(ProgressionRule.roundingUnit(unit, DistanceUnit.MI))
                    }.minOrNull()
            if (cap != null) assertTrue(PlanFixtures.stepVolume(run, unit) <= cap + EPSILON, "AC 33, 34, 37 $run over $cap")
        }
        runs
            .filter { run -> PlanFixtures.leaves(run).any { it.hasLabel(StepLabels.STRIDES) } }
            .groupBy { it.weekIndex }
            .forEach { (week, withStrides) -> assertTrue(withStrides.size <= 1, "AC 34 week $week strides on $withStrides") }
    }

    /** AC 50–52, 58: a limited day's run is one easy step at the E band, within its cap, and none under the minimum. */
    private fun assertLimitedRuns(
        plan: GeneratedPlan,
        limited: (LocalDate) -> Boolean,
    ) {
        val spec = plan.spec
        val method = spec.method
        for ((date, runs) in plan.workouts.filter { limited(it.date.toJavaLocalDate()) }.groupBy { it.date.toJavaLocalDate() }) {
            val capSec =
                listOfNotNull(
                    spec.availability.at(date.toKotlinLocalDate()).capSec,
                    spec.limitedWeekdays[kotlinx.datetime.DayOfWeek.valueOf(date.dayOfWeek.name)],
                ).minOrNull()
            val cap =
                capSec?.let {
                    ProgressionRule.capVolume(it, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                        ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
                }
            val run = runs.single()
            assertTrue(cap == null || cap >= method.easyRunMinimum - EPSILON, "AC 52 a run on $date capped at $cap: $run")
            assertEquals(WorkoutKind.EASY, run.kind, "AC 50 $run")
            assertEquals(1, PlanFixtures.leaves(run).size, "AC 50 one step: $run")
            assertEquals(plan.bands.e, PlanFixtures.leaves(run).single().pace, "AC 50 E band: $run")
            if (cap != null) assertTrue(PlanFixtures.stepVolume(run, method.volumeUnit) <= cap + EPSILON, "AC 50 $run over $cap")
        }
    }

    /**
     * AC 32: a full week before race week whose only held days are easy-only window days, with no other window, away or
     * limited day, keeps its volume: the plan's without them, or its runs each at the per-run guard the weeks before it
     * set, when that is less.
     */
    private fun assertEasyOnlyKeepsVolume(
        plan: GeneratedPlan,
        noAway: GeneratedPlan,
        windows: List<ReturnWindow>,
        held: (Int) -> Boolean,
        awayDates: Set<LocalDate>,
        datedLimited: Set<LocalDate>,
    ) {
        val spec = plan.spec
        val unit = spec.method.volumeUnit
        val guards = PlanFixtures.perRunGuards(plan)
        for (week in spec.leadInWeeks until spec.weeks - 1) {
            val dates = DayOfWeek.entries.map { PlanFixtures.day(week, it, spec.folderStart.toJavaLocalDate()) }
            val covering = windows.filter { w -> dates.any { w.covers(it.toKotlinLocalDate()) } }
            if (!held(week) || covering.any { it.kind != ReturnKind.EASY_ONLY }) continue
            if (dates.any {
                    it in awayDates ||
                        it in datedLimited ||
                        kotlinx.datetime.DayOfWeek.valueOf(it.dayOfWeek.name) in spec.limitedWeekdays
                }
            ) {
                continue
            }
            val loss = ProgressionRule.roundingTolerance(unit)
            val actual = PlanFixtures.weekStepVolume(plan, week, unit)
            val expected = minOf(PlanFixtures.weekStepVolume(noAway, week, unit), spec.runsPerWeek * guards[week])
            assertTrue(actual >= expected - loss - EPSILON, "AC 32 week $week $actual under $expected")
        }
    }

    /**
     * V_pre (AC 35): the planned volume of the last full week ending before [window]'s stretch that is not [held], a down
     * week's the week it replaced, read from [off], the plan with down weeks Off; else the plan's current volume.
     */
    private fun vPre(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        window: ReturnWindow,
        held: (Int) -> Boolean,
    ): Double {
        val spec = plan.spec
        val before = weekIndexFrom(spec.folderStart.toJavaLocalDate(), window.stretch.first.toJavaLocalDate())
        val week = (spec.leadInWeeks until before).lastOrNull { !held(it) } ?: return spec.currentVolume
        return PlanFixtures.plannedWeekVolume(if (plan.weeks[week].downWeek) off else plan, week, spec.method.volumeUnit)
    }

    /** [plan] and [noAway] with down weeks Off. */
    private fun offPlans(
        plan: GeneratedPlan,
        noAway: GeneratedPlan,
    ): Pair<GeneratedPlan, GeneratedPlan> =
        PlanGenerator.generate(plan.spec.copy(downWeekEvery = null)) to PlanGenerator.generate(noAway.spec.copy(downWeekEvery = null))
}
