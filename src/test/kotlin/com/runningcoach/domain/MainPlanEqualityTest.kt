package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every plan of [PlanGrid] against the plan main (b131b522) generated for it, pinned in [PlanGrid.FINGERPRINTS] from
 * main's code: only the race-readiness and Daniels decisions may change a plan.
 *
 * - Every Singles plan is main's, byte for byte.
 * - A Daniels plan whose main plan held a run past 150 minutes at easy pace ([DanielsBands.maxRun]), peaked in or
 *   near the Upper band (40+ mi), or fell short of its race's needs and now holds its levels 3 weeks may change.
 * - Every other Daniels plan is main's byte for byte, but for its Starter T sessions run easy: those keep main's days and
 *   volumes, so the plan keeps main's shape (every workout's day and volume, its weeks and intent) and every other
 *   workout exactly.
 *
 * The pins were written by [PlanGrid.pinnedLine] on main's code, the stored Daniels cap left out ([PlanGrid]).
 */
class MainPlanEqualityTest {
    private val nearUpper = DanielsBands.UPPER_FROM_M - ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

    /** How a grid plan compares with main's: the reasons a Daniels plan may differ, or how it was held equal. */
    private enum class Outcome { EQUAL, STARTER_EASY, UPPER, CAP_150, HOLD }

    private fun outcomes(): Map<PlanGrid.Case, Pair<Outcome, Boolean>> {
        val pinned = PlanGrid.readPinned()
        assertEquals(PlanGrid.cases.map { it.key }.toSet(), pinned.keys, "grid and pinned keys")
        val unexplained = mutableListOf<String>()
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
                val reason =
                    when {
                        case.method.id == MethodId.SINGLES -> null
                        (main.peak ?: 0.0) >= nearUpper -> Outcome.UPPER
                        plan != null && (main.maxRun ?: 0.0) > checkNotNull(plan.intent.danielsMaxRun) + 1e-6 -> Outcome.CAP_150
                        !metOnMain && plan?.spec?.buildHoldWeeks == ProgressionRule.SHORT_BUILD_HOLD_WEEKS -> Outcome.HOLD
                        else -> null
                    }
                val held =
                    when {
                        reason != null -> reason
                        same -> Outcome.EQUAL
                        plan != null &&
                            main.tDays.isNotEmpty() &&
                            starterEasy(
                                outcome as PlanGrid.Outcome.Plan,
                                main,
                            ) -> Outcome.STARTER_EASY
                        else -> {
                            unexplained += case.key
                            Outcome.EQUAL
                        }
                    }
                held to metOnMain
            }
        assertEquals(emptyList(), unexplained, "plans that differ from main with no listed decision to change them")
        return result
    }

    /**
     * Whether [outcome] is [main]'s plan but for T sessions run easy on main's T days: main's shape and every other
     * workout, and each T day's workout an easy run with no T work, or main's session as it was.
     */
    private fun starterEasy(
        outcome: PlanGrid.Outcome.Plan,
        main: PlanGrid.Pinned,
    ): Boolean {
        val plan = outcome.plan
        val tDaysKept =
            main.tDays.all { day ->
                val run = plan.workouts.single { it.day == day }
                val easy = run.kind == WorkoutKind.EASY && PlanFixtures.zoneVolume(run, Zone.T, plan.bands, VolumeUnit.DISTANCE_M) == 0.0
                easy || PlanGrid.workoutsHash(plan, setOf(day), others = false) == main.tWorkouts[day]
            }
        return PlanGrid.shapeHash(outcome) == main.shape && PlanGrid.workoutsHash(plan, main.tDays, others = true) == main.rest && tDaysKept
    }

    @Test
    fun `only the listed decisions change a grid plan`() {
        val outcomes = outcomes()
        val counts = outcomes.entries.groupingBy { (case, outcome) -> case.method.id to outcome.first }.eachCount()
        println("Grid outcomes: $counts")
        // Every Singles plan is main's.
        assertEquals(outcomes.keys.count { it.method.id == MethodId.SINGLES }, counts[MethodId.SINGLES to Outcome.EQUAL])
        // Daniels plans compared with main, byte for byte or but for Starter T days, are most of the Daniels grid.
        val danielsCompared = (counts[MethodId.DANIELS to Outcome.EQUAL] ?: 0) + (counts[MethodId.DANIELS to Outcome.STARTER_EASY] ?: 0)
        assertTrue(danielsCompared >= 600, "Daniels plans compared with main: $danielsCompared")
        assertTrue((counts[MethodId.DANIELS to Outcome.EQUAL] ?: 0) >= 300, "Daniels plans byte for byte main's: $counts")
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
}
