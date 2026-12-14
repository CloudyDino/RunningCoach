package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import kotlinx.datetime.plus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every plan of [PlanGrid] against the plan main (b131b522) generated for it, pinned in [PlanGrid.FINGERPRINTS] from
 * main's code: only race-readiness, Daniels decisions and the single-run spike guard may change a plan.
 *
 * - Every Singles plan is main's, byte for byte, unless the spike guard applies; if its cap is below the method minimum,
 *   validation blocks the plan instead of generating an over-limit run.
 * - A Daniels plan whose main plan held a run past 150 minutes at easy pace ([DanielsBands.maxRun]), reached or neared
 *   the Upper band (40+ mi), or fell short of its race's needs and now holds its levels 3 weeks may change from the
 *   first week that decision applies (a down week just before the first Upper week is built at that level); every week
 *   before it is main's.
 * - Every other Daniels plan is main's byte for byte, but for Starter T sessions run easy: only where main's session
 *   held under 3 mi of T work in a week under 25 mi, keeping main's day and volume, so the plan keeps main's shape
 *   (every workout's day and volume, its weeks and intent) and every other workout exactly.
 *
 * The pins were written by [PlanGrid.pinnedLine] on main's code, the stored Daniels cap left out ([PlanGrid]);
 * `scripts/pin-main-plans.sh` writes them again from main.
 */
class MainPlanEqualityTest {
    private val nearUpper = DanielsBands.UPPER_FROM_M - ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

    /** How a grid plan compares with main's: the reasons a Daniels plan may differ, or how it was held equal. */
    private enum class Outcome { EQUAL, STARTER_EASY, SPIKE, SPIKE_BLOCKED, UPPER, CAP_150, HOLD }

    /** The weeks of plans a listed decision changes compared with main's before the decision applies. */
    private var comparedWeeks = 0

    private fun outcomes(): Map<PlanGrid.Case, Pair<Outcome, Boolean>> {
        val pinned = PlanGrid.readPinned()
        assertEquals(PlanGrid.cases.map { it.key }.toSet(), pinned.keys, "grid and pinned keys")
        val unexplained = mutableListOf<String>()
        comparedWeeks = 0
        val result =
            PlanGrid.cases.associateWith { case ->
                val main = pinned.getValue(case.key)
                val outcome = PlanGrid.outcome(case)
                val same = PlanGrid.fingerprint(outcome) == main.fingerprint
                val plan = (outcome as? PlanGrid.Outcome.Plan)?.plan
                plan?.let { assertNoRunSpikes(it) }
                val needs = RacePlanFit.needs(case.distanceM)
                // A time plan's needs at the middle of its E band, as RacePlanFit converts them.
                val perMetre =
                    if (case.method.volumeUnit == VolumeUnit.TIME_SEC) {
                        case.method
                            .bands(case.vdot)
                            .e.midSecPerMi / METERS_PER_MILE
                    } else {
                        1.0
                    }
                val metOnMain =
                    main.peak != null &&
                        main.longest != null &&
                        main.peak >= needs.peakWeekM * perMetre &&
                        main.longest >= needs.longRunM * perMetre
                // The first week each listed decision may change, from main's plan: its first week in or near the Upper
                // band (or a down week just before it, built at that level's target), its first run past this plan's cap,
                // and the first rise a 3-week hold moves.
                val upperFrom =
                    main.weeks.firstOrNull { it.volume >= nearUpper }?.index?.let { first ->
                        generateSequence(first) { it - 1 }
                            .takeWhile { i -> i >= 0 && (i == first || plan?.weeks?.getOrNull(i)?.downWeek == true) }
                            .last()
                    }
                val capFrom = plan?.intent?.danielsMaxRun?.let { cap -> main.weeks.firstOrNull { it.maxRun > cap + 1e-6 }?.index }
                val holdFrom =
                    plan
                        ?.takeIf { !metOnMain && it.spec.buildHoldWeeks == ProgressionRule.SHORT_BUILD_HOLD_WEEKS }
                        ?.let { it.spec.weekIndex(ProgressionRule.SHORT_BUILD_HOLD_WEEKS + 1) }
                val reasons =
                    if (case.method.id == MethodId.SINGLES) {
                        emptyList()
                    } else {
                        listOfNotNull(
                            upperFrom?.let { Outcome.UPPER to it },
                            capFrom?.let { Outcome.CAP_150 to it },
                            holdFrom?.let { Outcome.HOLD to it },
                        )
                    }
                val sameButStarterT =
                    plan != null &&
                        sameWeeks(plan, main, Int.MAX_VALUE) != null &&
                        PlanGrid.shapeHash(outcome as PlanGrid.Outcome.Plan) == main.shape
                val firstDifference =
                    plan?.let { firstDifferentWeek(it, main) ?: 0.takeUnless { same } }
                val firstKnownDecision = reasons.minOfOrNull { it.second }
                val spikeFrom =
                    firstDifference?.takeIf { !sameButStarterT && (firstKnownDecision == null || it < firstKnownDecision) }
                val allReasons = listOfNotNull(spikeFrom?.let { Outcome.SPIKE to it }) + reasons
                val spikeBlocked =
                    plan == null &&
                        case.method.id == MethodId.SINGLES &&
                        case.ceiling == PlanGrid.Ceiling.TIMES_1_3 &&
                        (outcome as? PlanGrid.Outcome.NotOk)?.validation?.contains(PlanRequestValidator.NO_FITTING_CEILING_MESSAGE) == true
                val held =
                    when {
                        spikeBlocked -> Outcome.SPIKE_BLOCKED
                        same -> Outcome.EQUAL
                        plan == null -> null
                        allReasons.isNotEmpty() -> {
                            val (reason, from) = allReasons.minBy { it.second }
                            val weeks = sameWeeks(plan, main, from)
                            if (weeks == null) null else reason.also { comparedWeeks += weeks }
                        }
                        sameButStarterT -> Outcome.STARTER_EASY
                        else -> null
                    }
                if (held == null) {
                    unexplained +=
                        "${case.key} ${allReasons.map { "${it.first}@${it.second}" }} changedAt=$firstDifference " +
                        "outcome=$outcome sameAll=${plan?.let {
                            sameWeeks(
                                it,
                                main,
                                Int.MAX_VALUE,
                            )
                        }} shape=${(outcome as? PlanGrid.Outcome.Plan)?.let(PlanGrid::shapeHash) == main.shape}"
                }
                (held ?: Outcome.EQUAL) to metOnMain
            }
        assertEquals(emptyList(), unexplained, "plans that differ from main with no listed decision to change them")
        return result
    }

    /**
     * The number of [plan]'s weeks before [from] when each is [main]'s week, every workout's day and volume and every
     * workout off main's T days, and each T day main's session or, where main's was under Daniels' 3 mi of T work in a
     * Starter week (under 25 mi), an easy run of no T work; else null.
     */
    private fun sameWeeks(
        plan: GeneratedPlan,
        main: PlanGrid.Pinned,
        from: Int,
    ): Int? {
        val weeks = PlanGrid.weekPins(plan, main.tDays).filter { it.index < from }
        val mainWeeks = main.weeks.filter { it.index < from }
        if (weeks.size != mainWeeks.size) return null
        val sameWeeks = weeks.zip(mainWeeks).all { (week, was) -> week.shape == was.shape && week.rest == was.rest }
        val tDaysKept =
            main.tSessions.filter { session -> plan.workouts.single { it.day == session.day }.weekIndex < from }.all { session ->
                val run = plan.workouts.single { it.day == session.day }
                val easy = run.kind == WorkoutKind.EASY && PlanFixtures.zoneVolume(run, Zone.T, plan.bands, VolumeUnit.DISTANCE_M) == 0.0
                (easy && PlanGrid.starterT(session)) ||
                    PlanGrid.workoutsHash(plan, setOf(session.day), others = false) == main.tWorkouts[session.day]
            }
        return weeks.size.takeIf { sameWeeks && tDaysKept }
    }

    @Test
    fun `only the listed decisions change a grid plan`() {
        val outcomes = outcomes()
        val counts = outcomes.entries.groupingBy { (case, outcome) -> case.method.id to outcome.first }.eachCount()
        println("Grid outcomes: $counts, compared weeks of changed plans: $comparedWeeks")
        // Every Singles plan either matches main, changes from the first guard week, or is blocked because no run can
        // meet the method minimum without exceeding the 1.3× reference.
        assertEquals(
            outcomes.keys.count { it.method.id == MethodId.SINGLES },
            (counts[MethodId.SINGLES to Outcome.EQUAL] ?: 0) +
                (counts[MethodId.SINGLES to Outcome.SPIKE] ?: 0) +
                (counts[MethodId.SINGLES to Outcome.SPIKE_BLOCKED] ?: 0),
        )
        // Every Daniels plan is compared with main's: whole, byte for byte or but for Starter T days, or, where a listed
        // decision changes it, week by week until the decision applies. The counts are pinned exactly, so a change to
        // any of them is explained here.
        assertEquals(
            mapOf(
                (MethodId.DANIELS to Outcome.EQUAL) to DANIELS_EQUAL,
                (MethodId.DANIELS to Outcome.STARTER_EASY) to 242,
                (MethodId.DANIELS to Outcome.SPIKE) to 252,
                (MethodId.DANIELS to Outcome.UPPER) to 410,
                (MethodId.DANIELS to Outcome.HOLD) to 148,
                (MethodId.DANIELS to Outcome.CAP_150) to 30,
                (MethodId.SINGLES to Outcome.EQUAL) to 825,
                (MethodId.SINGLES to Outcome.SPIKE) to 450,
                (MethodId.SINGLES to Outcome.SPIKE_BLOCKED) to 75,
            ),
            counts,
        )
        assertEquals(COMPARED_WEEKS, comparedWeeks, "weeks of changed plans compared with main's")
        // Those include plans that already met their needs, for every distance; a Daniels marathon plan that meets its
        // 40 mi peak is in the Upper band, which may change it.
        listOf(MethodId.DANIELS, MethodId.SINGLES).forEach { method ->
            val distances = PlanGrid.cases.map { it.distanceM }.distinct()
            distances.filterNot { method == MethodId.DANIELS && it == MARATHON_M }.forEach { distance ->
                val met =
                    outcomes.count { (case, outcome) ->
                        case.method.id == method &&
                            case.distanceM == distance &&
                            outcome.second &&
                            outcome.first in setOf(Outcome.EQUAL, Outcome.STARTER_EASY, Outcome.SPIKE)
                    }
                assertTrue(met >= 5, "$method ${distance}m: $met")
            }
        }
    }

    private fun assertNoRunSpikes(plan: GeneratedPlan) {
        val history =
            plan.spec.basis.recentRuns
                .toMutableList()
        plan.workouts.sortedBy { it.date }.forEach { run ->
            if (run.kind != WorkoutKind.RACE) {
                assertTrue(
                    RunSpikeGuard.passes(run.date, run.volume, history),
                    "${plan.spec.method.id} ${run.date} ${run.volume} exceeds 1.3× the past 30 days' longest",
                )
            }
            history += RunVolume(run.date, run.volume)
        }
    }

    /** The first week whose shape differs from main's pins. Any such otherwise-unexplained change is the spike guard. */
    private fun firstDifferentWeek(
        plan: GeneratedPlan,
        main: PlanGrid.Pinned,
    ): Int? {
        val week =
            PlanGrid
                .weekPins(plan, main.tDays)
                .zip(main.weeks)
                .firstOrNull { (week, was) -> week.shape != was.shape || week.rest != was.rest }
                ?.first
                ?.index
        val tSessionWeek =
            main.tDays
                .mapNotNull { day ->
                    if (PlanGrid.workoutsHash(plan, setOf(day), others = false) == main.tWorkouts[day]) {
                        null
                    } else {
                        plan.workouts.firstOrNull { it.day == day }?.weekIndex ?: day / 7
                    }
                }.minOrNull()
        return listOfNotNull(week, tSessionWeek).minOrNull()
    }

    private companion object {
        /** Daniels plans byte for byte main's. */
        const val DANIELS_EQUAL = 268

        /** Weeks of spike, Upper, 3-week-hold and capped plans compared with main's before their decision applies. */
        const val COMPARED_WEEKS = 3547
    }
}
