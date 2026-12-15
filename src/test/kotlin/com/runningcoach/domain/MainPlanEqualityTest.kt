package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every plan of [PlanGrid] against the plan main (b131b522) generated for it, pinned in [PlanGrid.FINGERPRINTS] from
 * main's code: only the race-readiness and Daniels decisions, the weekly build-rise cap and the single-run spike guard may
 * change a plan. The plans built without the cap and the guard ([ProgressionRule.riseCapping] and
 * [RunSpikeGuard.generating] off) are compared with the pins as before them; every plan built with the cap is compared
 * with that one, and every plan built with both with the one built with the cap alone:
 *
 * - A plan none of whose full weeks, built without the cap, rises past 30% of the full week before it, and none of whose
 *   build levels rises past 30% of the level before it, is the same plan, byte for byte.
 * - Every other plan is the same as without the cap in every week before the first such week.
 *
 * - A plan none of whose runs, built without the guard, passes 1.3 times the longest of the 30 days before it is the
 *   same plan, byte for byte.
 * - Every other plan keeps the guard and is the same as without it in every week before the first week holding a run
 *   that passed it.
 *
 * Without the guard:
 *
 * - Every Singles plan is main's, byte for byte.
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
    private enum class Outcome { EQUAL, STARTER_EASY, UPPER, CAP_150, HOLD }

    /** The weeks of plans a listed decision changes compared with main's before the decision applies. */
    private var comparedWeeks = 0

    /** How a grid plan built with the spike guard compares with the one built without it. */
    private enum class Spike { SAME, SPIKE, SPIKE_BLOCKED }

    /** How a grid plan built with the build-rise cap compares with the one built without it. */
    private enum class Cap { SAME, CAPPED, CAPPED_HOLD }

    /** [block] with the generator building plans as it did before the spike guard. */
    private fun <T> withoutGuard(block: () -> T): T {
        RunSpikeGuard.generating = false
        try {
            return block()
        } finally {
            RunSpikeGuard.generating = true
        }
    }

    /** [block] with the generator building plans as it did before the build-rise cap. */
    private fun <T> withoutCap(block: () -> T): T {
        ProgressionRule.riseCapping = false
        try {
            return block()
        } finally {
            ProgressionRule.riseCapping = true
        }
    }

    private fun outcomes(): Map<PlanGrid.Case, Pair<Outcome, Boolean>> = withoutCap { withoutGuard(::unguardedOutcomes) }

    private fun unguardedOutcomes(): Map<PlanGrid.Case, Pair<Outcome, Boolean>> {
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
                val held =
                    when {
                        same -> Outcome.EQUAL
                        plan == null -> null
                        reasons.isNotEmpty() -> {
                            val (reason, from) = reasons.minBy { it.second }
                            val weeks = sameWeeks(plan, main, from)
                            if (weeks == null) null else reason.also { comparedWeeks += weeks }
                        }
                        sameWeeks(plan, main, Int.MAX_VALUE) != null &&
                            PlanGrid.shapeHash(outcome as PlanGrid.Outcome.Plan) == main.shape -> Outcome.STARTER_EASY
                        else -> null
                    }
                if (held == null) unexplained += "${case.key} ${reasons.map { "${it.first}@${it.second}" }}"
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
        // Every Singles plan is main's.
        assertEquals(outcomes.keys.count { it.method.id == MethodId.SINGLES }, counts[MethodId.SINGLES to Outcome.EQUAL])
        // Every Daniels plan is compared with main's: whole, byte for byte or but for Starter T days, or, where a listed
        // decision changes it, week by week until the decision applies. The counts are pinned exactly, so a change to
        // any of them is explained here.
        assertEquals(
            mapOf(
                (MethodId.DANIELS to Outcome.EQUAL) to DANIELS_EQUAL,
                (MethodId.DANIELS to Outcome.STARTER_EASY) to 389,
                (MethodId.DANIELS to Outcome.UPPER) to 419,
                (MethodId.DANIELS to Outcome.HOLD) to 202,
                (MethodId.DANIELS to Outcome.CAP_150) to 30,
                (MethodId.SINGLES to Outcome.EQUAL) to 1350,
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
                            outcome.first in setOf(Outcome.EQUAL, Outcome.STARTER_EASY)
                    }
                assertTrue(met >= 5, "$method ${distance}m: $met")
            }
        }
    }

    /**
     * The first week of [plan] holding a run, its race aside, over 1.3 times the longest of its basis's recent runs, a
     * Post-race plan's race and its own runs in the 30 days before it; null when none is.
     */
    private fun firstSpikeWeek(plan: GeneratedPlan): Int? {
        val unit = plan.spec.method.volumeUnit
        val history = RunSpikeGuard.withPostRace(plan.spec.basis.recentRuns, plan.intent, unit).toMutableList()
        for (run in plan.workouts.filter { it.kind != WorkoutKind.RACE }.sortedBy { it.date }) {
            val volume = PlanFixtures.stepVolume(run, unit)
            if (!RunSpikeGuard.passes(run.date, volume, history)) return run.weekIndex
            history += RunVolume(run.date, volume)
        }
        return null
    }

    /**
     * The first week of [plan], built without the cap, from which the cap may change it: the first full week whose build
     * level rises past 30% of the level before it, or that rises past 30% of the full week before it, as the generator
     * caps it (a down week counting as the week it replaced); none rising from full week 1, a regain tier, time away, a
     * limited day or a return window. Null when no week does, and in a plan that does not build.
     */
    private fun firstRiseWeek(plan: GeneratedPlan): Int? {
        val spec = plan.spec
        if (spec.goal.type != PlanType.RACE && spec.goal.type != PlanType.BASE) return null
        val levels = checkNotNull(plan.intent.levels).weeks
        val established = spec.basis.regainVolume
        val epsilon = 1e-6
        val held = plan.intent.heldWeekIndexes(spec.folderStart, spec.startDate)
        val level =
            (1 until spec.buildWeeks).firstOrNull { w ->
                !ProgressionRule.regaining(levels[w - 1], established) && levels[w] > ProgressionRule.riseCap(levels[w - 1]) + epsilon
            }
        // A down week's volume, as the cap reads it, is the week it replaced.
        val volume = { index: Int -> plan.intent.replacedVolumes[index]?.takeIf { plan.weeks[index].downWeek } ?: plan.weeks[index].volume }
        val week =
            (2..spec.buildWeeks).firstOrNull { fullWeek ->
                val index = spec.weekIndex(fullWeek)
                val previous = index - 1
                index !in held &&
                    previous !in held &&
                    !ProgressionRule.regaining(levels[fullWeek - 2], established) &&
                    volume(index) > ProgressionRule.riseCap(volume(previous)) + epsilon
            }
        return listOfNotNull(level?.let { spec.weekIndex(it + 1) }, week?.let(spec::weekIndex)).minOrNull()
    }

    @Test
    fun `the build-rise cap changes only the grid plans that rise past 30 percent, and those only from that week`() {
        var comparedWeeks = 0
        val unexplained = mutableListOf<String>()
        val caps =
            withoutGuard {
                PlanGrid.cases.associateWith { case ->
                    val uncapped = withoutCap { PlanGrid.outcome(case) }
                    val capped = PlanGrid.outcome(case)
                    val before = (uncapped as? PlanGrid.Outcome.Plan)?.plan
                    val after = (capped as? PlanGrid.Outcome.Plan)?.plan
                    val riseFrom = before?.let(::firstRiseWeek)
                    val same = PlanGrid.fingerprint(capped) == PlanGrid.fingerprint(uncapped)
                    when {
                        same -> Cap.SAME.takeIf { riseFrom == null }
                        riseFrom == null || after == null -> null
                        else -> {
                            // Capped short of its race's needs, a Daniels plan holds its levels 3 weeks: from its first rise.
                            val hold = after.spec.buildHoldWeeks.takeIf { it != before.spec.buildHoldWeeks }
                            val from = listOfNotNull(riseFrom, hold?.let { after.spec.weekIndex(it + 1) }).min()
                            val weekRuns = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex < from } }
                            val cap = if (hold == null) Cap.CAPPED else Cap.CAPPED_HOLD
                            cap.takeIf { weekRuns(after) == weekRuns(before) }.also { comparedWeeks += from }
                        }
                    } ?: Cap.SAME.also { unexplained += "${case.key} rise from $riseFrom same=$same blocked=${after == null}" }
                }
            }
        assertEquals(emptyList(), unexplained, "plans the cap changes with no rise past it, or before its week")
        val counts = caps.entries.groupingBy { (case, cap) -> case.method.id to cap }.eachCount()
        println("Build-rise cap outcomes: $counts, weeks compared before the first capped rise: $comparedWeeks")
        assertEquals(CAP_COUNTS, counts)
        assertEquals(CAP_COMPARED_WEEKS, comparedWeeks)
    }

    @Test
    fun `the spike guard changes only the grid plans with a run over it, and those only from its week`() {
        var comparedSpikeWeeks = 0
        val unexplained = mutableListOf<String>()
        val spikes =
            PlanGrid.cases.associateWith { case ->
                val unguarded = withoutGuard { PlanGrid.outcome(case) }
                val guarded = PlanGrid.outcome(case)
                val before = (unguarded as? PlanGrid.Outcome.Plan)?.plan
                val after = (guarded as? PlanGrid.Outcome.Plan)?.plan
                after?.let(PlanFixtures::assertNoRunSpikes)
                val spikeFrom = before?.let(::firstSpikeWeek)
                val same = PlanGrid.fingerprint(guarded) == PlanGrid.fingerprint(unguarded)
                when {
                    same -> Spike.SAME.takeIf { spikeFrom == null }
                    spikeFrom == null -> null
                    // Blocked only for a run the athlete's recent runs hold under the method's shortest.
                    after == null -> Spike.SPIKE_BLOCKED.takeIf { "no run may be more than 1.3 times" in guarded.toString() }
                    else -> {
                        val weekRuns = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex < spikeFrom } }
                        Spike.SPIKE.takeIf { weekRuns(after) == weekRuns(before) }.also { comparedSpikeWeeks += spikeFrom }
                    }
                } ?: Spike.SAME.also { unexplained += "${case.key} spike from $spikeFrom same=$same blocked=${after == null}" }
            }
        assertEquals(emptyList(), unexplained, "plans the spike guard changes without a run over it, or before its week")
        val counts = spikes.entries.groupingBy { (case, spike) -> case.method.id to spike }.eachCount()
        println("Spike guard outcomes: $counts, weeks compared before the first spike: $comparedSpikeWeeks")
        assertEquals(SPIKE_COUNTS, counts)
        assertEquals(SPIKE_COMPARED_WEEKS, comparedSpikeWeeks)
    }

    private companion object {
        /**
         * How many grid plans of each method the build-rise cap leaves, changes, or changes with a 3-week hold: capped, a
         * Daniels race plan may fall short of its needs and hold its levels 3 weeks.
         */
        val CAP_COUNTS =
            mapOf(
                (MethodId.DANIELS to Cap.SAME) to 866,
                (MethodId.DANIELS to Cap.CAPPED) to 448,
                (MethodId.DANIELS to Cap.CAPPED_HOLD) to 36,
                (MethodId.SINGLES to Cap.SAME) to 855,
                (MethodId.SINGLES to Cap.CAPPED) to 495,
            )

        /** Weeks of the plans the cap changes, compared with the plan without it before its first capped rise. */
        const val CAP_COMPARED_WEEKS = 3764

        /**
         * How many grid plans of each method the guard leaves, changes, or blocks. The blocked plans are Singles runners
         * of 6 mi a week at VDOT 50, whose 1.8 mi longest run is 15 min: 1.3 times that is under the 20 min shortest
         * Singles run.
         */
        val SPIKE_COUNTS =
            mapOf(
                (MethodId.DANIELS to Spike.SAME) to 1146,
                (MethodId.DANIELS to Spike.SPIKE) to 204,
                (MethodId.SINGLES to Spike.SAME) to 1075,
                (MethodId.SINGLES to Spike.SPIKE) to 200,
                (MethodId.SINGLES to Spike.SPIKE_BLOCKED) to 75,
            )

        /** Weeks of the plans the guard changes, compared with the plan without it before its first spike. */
        const val SPIKE_COMPARED_WEEKS = 1448

        /** Daniels plans byte for byte main's. */
        const val DANIELS_EQUAL = 310

        /** Weeks of Upper, 3-week-hold and capped plans compared with main's before their decision applies. */
        const val COMPARED_WEEKS = 2438
    }
}
