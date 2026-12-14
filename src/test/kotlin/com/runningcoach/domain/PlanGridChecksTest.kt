package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every generated plan passes its own Checks card and pre-write checks (SPEC AC 178, 179): the whole [PlanGrid], plus
 * runners deep in Daniels' Upper band (55 and 70 mi a week, 3–7 runs, slow and fast) and plans around limited days,
 * so Upper-band, 3-run and 3-week-hold plans are all among them.
 */
class PlanGridChecksTest {
    private val upperRunners =
        buildList {
            for (distance in listOf(TEN_K_M, HALF_MARATHON_M, MARATHON_M)) {
                for (runs in 3..7) {
                    for (miles in listOf(55.0, 70.0)) {
                        for (vdot in listOf(33.8, 50.0)) {
                            add(
                                PlanGrid.Case(
                                    DanielsMethod(),
                                    distance,
                                    runs,
                                    18,
                                    miles,
                                    PlanGrid.Ceiling.BLANK,
                                    vdot,
                                    if (runs % 2 == 0) DistanceUnit.KM else DistanceUnit.MI,
                                    downWeeks = runs == 5,
                                    pastPeak = vdot > 40,
                                ),
                            )
                        }
                    }
                }
            }
        }

    private fun failures(cases: List<PlanGrid.Case>): List<String> =
        cases.mapNotNull { case ->
            val plan = (PlanGrid.outcome(case) as? PlanGrid.Outcome.Plan)?.plan ?: return@mapNotNull null
            runCatching { PlanFixtures.assertIntentHolds(plan) }.exceptionOrNull()?.let { "${case.key}: ${it.message?.take(300)}" }
        }

    @Test
    fun `a spike guard limit under the Singles minimum blocks the plan and says why`() {
        // 6 mi a week at VDOT 50, a mile at 8 min: the 1.8 mi longest run is 14 min, and 1.3 times that is under 20.
        val case =
            PlanGrid.Case(
                SinglesMethod(),
                PlanGrid.MILE_M,
                3,
                8,
                6.0,
                PlanGrid.Ceiling.TIMES_1_3,
                50.0,
                DistanceUnit.KM,
                downWeeks = true,
                pastPeak = true,
            )
        val outcome = PlanGrid.outcome(case)
        val blocked = assertIs<PlanGrid.Outcome.NotOk>(outcome)
        assertContains(blocked.validation, "Your runs of the past 30 days allow no run longer than 18 min")
        assertContains(blocked.validation, "this method's shortest run is 20 min. Run a little longer first.")
    }

    @Test
    fun `every grid plan passes its own checks`() {
        assertEquals(emptyList(), failures(PlanGrid.cases))
    }

    @Test
    fun `every Upper-band plan passes its own checks`() {
        val plans = upperRunners.mapNotNull { (PlanGrid.outcome(it) as? PlanGrid.Outcome.Plan)?.plan }
        assertTrue(plans.count { p -> p.weeks.any { it.volume >= DanielsBands.UPPER_FROM_M } } > upperRunners.size / 2, "Upper-band plans")
        assertEquals(emptyList(), failures(upperRunners))
    }

    @Test
    fun `plans around limited days pass their own checks`() {
        var built = 0
        val failing =
            listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                listOf(4, 5, 6).flatMap { runs ->
                    listOf(20.0, 45.0, 60.0).mapNotNull { miles ->
                        val mile = PlanGrid.mile(method, 45.0)
                        val request =
                            PlanFixtures
                                .request(
                                    method,
                                    weeks = 16,
                                    runsPerWeek = runs,
                                    raceDistanceM = HALF_MARATHON_M,
                                    ceiling = null,
                                    anchor = PlanGrid.anchor(45.0),
                                    currentVolume = miles * mile,
                                    recentLongestRun = miles * 0.3 * mile,
                                    limitedWeekdays = mapOf(java.time.DayOfWeek.WEDNESDAY to 45 * SECONDS_PER_MINUTE),
                                )
                        val ok = PlanRequestValidator.validate(request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request)))
                        val plan =
                            (ok as? PlanValidation.Ok)?.let { PlanGenerator.generate(it.spec) }
                                ?: return@mapNotNull "${method.id} r$runs v$miles: $ok"
                        built++
                        runCatching {
                            PlanFixtures.assertIntentHolds(
                                plan,
                            )
                        }.exceptionOrNull()?.let { "${method.id} r$runs v$miles: ${it.message}" }
                    }
                }
            }
        assertEquals(emptyList(), failing)
        assertEquals(18, built)
    }
}
