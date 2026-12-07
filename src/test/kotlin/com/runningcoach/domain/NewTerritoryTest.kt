package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.spec
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The new-territory cap and holds above the athlete's biggest week of the past year (DOMAIN "New territory"). */
class NewTerritoryTest {
    private val method = DanielsMethod()
    private val mile = METERS_PER_MILE

    /** The user's case: never more than 18 mi a week in the past year, now 15 mi, a 16-week Base plan at [ceilingMiles]. */
    private fun base(
        ceilingMiles: Double? = null,
        peakWeekMiles: Double? = PEAK_WEEK_MILES,
        type: PlanType = PlanType.BASE,
        weeks: Int = BASE_WEEKS,
    ): PlanRequest =
        PlanFixtures
            .request(
                method,
                weeks = weeks,
                ceiling = ceilingMiles?.times(mile),
                currentVolume = CURRENT_MILES * mile,
                recentLongestRun = LONGEST_RUN_MILES * mile,
                planType = type,
                baseWeeks = weeks,
            ).withBasis { copy(peakWeek = peakWeekMiles?.times(mile)) }

    private fun planAt(request: PlanRequest): GeneratedPlan {
        val default = checkNotNull(PlanRequestValidator.defaultCeiling(request))
        return PlanFixtures.generate(request.copy(volumeCeiling = request.volumeCeiling ?: default))
    }

    @Test
    fun `the default target stops at 1_5 x the biggest week of the past year, 18 mi to 27 mi`() {
        val request = base()
        val safeRampPeak = PlanGenerator.safeRampPeak(spec(request.copy(volumeCeiling = PlanFixtures.GENEROUS_CEILING)))

        assertTrue(safeRampPeak > 29 * mile, "the safe ramp alone would go past the cap: ${safeRampPeak / mile} mi")
        assertEquals(27 * mile, assertNotNull(PlanRequestValidator.defaultCeiling(request)), 1e-6)
    }

    @ParameterizedTest
    @EnumSource(PlanType::class)
    fun `without history the default target is today's, for every plan type`(type: PlanType) {
        val request =
            if (type ==
                PlanType.POST_RACE
            ) {
                PlanFixtures.postRaceRequest(method, TEN_K_M)
            } else {
                base(peakWeekMiles = null, type = type)
            }
        val spec = spec(request.copy(volumeCeiling = request.volumeCeiling ?: PlanFixtures.GENEROUS_CEILING))

        assertEquals(PlanGenerator.safeRampPeak(spec), PlanRequestValidator.defaultCeiling(request))
    }

    @Test
    fun `a Maintenance plan's default stays the current volume, and a typed current volume past the cap is never cut`() {
        val maintenance = base(type = PlanType.MAINTENANCE)
        val typed = base(peakWeekMiles = 8.0).withBasis { copy(currentVolumeEdited = true) }

        assertEquals(CURRENT_MILES * mile, PlanRequestValidator.defaultCeiling(maintenance))
        assertEquals(CURRENT_MILES * mile, PlanRequestValidator.defaultCeiling(typed))
    }

    @Test
    fun `a target the user raises past the cap builds, with a non-blocking warning naming the cap`() {
        val atDefault = planAt(base(weeks = 30))
        val raised = planAt(base(ceilingMiles = 34.2, weeks = 30))
        val withinRounding = planAt(base(ceilingMiles = 27.1))

        assertNull(NewTerritory.warning(atDefault))
        assertNull(NewTerritory.warning(withinRounding))
        val warning = assertNotNull(NewTerritory.warning(raised))
        assertEquals(raised.weeks.maxOf { it.volume }, warning.reachedPeak)
        assertEquals(
            "This plan peaks at ${formatVolume(method, warning.reachedPeak)}, above 1.5 × your biggest week in the past year " +
                "(18.0 mi → cap 27.0 mi) and your current volume (15.0 mi). Going well beyond your usual weekly distance adds " +
                "injury risk even on a gradual ramp; the plan holds each new level 4 weeks.",
            warning.message { formatVolume(method, it) },
        )
        assertNull(NewTerritory.warning(planAt(base(ceilingMiles = 34.2, type = PlanType.MAINTENANCE))))
        assertNull(NewTerritory.warning(planAt(base(ceilingMiles = 34.2, peakWeekMiles = null))))
    }

    @Test
    fun `a target above the cap does not warn when the generated plan peaks below the cap`() {
        val request =
            PlanFixtures
                .request(
                    method,
                    weeks = 8,
                    runsPerWeek = 4,
                    ceiling = 30.0 * mile,
                    currentVolume = 15.0 * mile,
                    recentLongestRun = 6.0 * mile,
                ).withBasis { copy(peakWeek = 18.0 * mile) }
        val plan = planAt(request)

        assertTrue(plan.spec.volumeCeiling > 1.5 * 18.0 * mile)
        assertTrue(PlanGenerator.safeRampPeak(plan.spec) < 1.5 * 18.0 * mile)
        assertTrue(plan.weeks.maxOf { it.volume } <= 1.5 * 18.0 * mile)
        assertNull(NewTerritory.warning(plan))
    }

    @Test
    fun `a default held to current volume above the cap does not warn`() {
        val plan = planAt(base(peakWeekMiles = 8.0))
        val raised = planAt(base(ceilingMiles = 22.0, peakWeekMiles = 8.0, weeks = 30))

        assertEquals(15.0 * mile, plan.spec.volumeCeiling, 1e-6)
        assertTrue(plan.spec.currentVolume > 1.5 * 8.0 * mile)
        assertTrue(plan.weeks.maxOf { it.volume } <= plan.spec.currentVolume)
        assertNull(NewTerritory.warning(plan))
        assertTrue(raised.weeks.maxOf { it.volume } > raised.spec.currentVolume)
        assertNotNull(NewTerritory.warning(raised))
    }

    @Test
    fun `each level above the biggest week is held 4 weeks, and the levels below keep their holds`() {
        val plan = planAt(base(ceilingMiles = 34.2))
        val levels = assertNotNull(plan.intent.levels).weeks.map { minOf(it, plan.spec.volumeCeiling) }
        // The levels never fall, so each one's count is how long it is held.
        val holds = levels.groupingBy { it }.eachCount()

        assertTrue(holds.keys.any { it > PEAK_WEEK_MILES * mile }, "$levels")
        // Every level but the last, which the plan ends on, is held 4 weeks, above the biggest week and below it.
        holds.values
            .toList()
            .dropLast(1)
            .forEach { assertEquals(ProgressionRule.BUILD_HOLD_WEEKS, it, "$levels") }
        assertNull(NewTerritory.shortHoldWeek(plan))
        // Regain tiers below an established volume keep their 2-week hold.
        assertEquals(listOf(10.0, 10.0, 15.0, 15.0, 20.0), ProgressionRule.levels(10.0, 20.0, 5, 1.0, 5))
    }

    @Test
    fun `a rise from a level above the biggest week held under 4 weeks fails the hold, one below it does not`() {
        val plan = planAt(base(ceilingMiles = 34.2))

        fun held(vararg miles: Double) =
            plan.copy(intent = plan.intent.copy(levels = WeekLevels(CURRENT_MILES * mile, miles.map { it * mile })))

        assertEquals(4, NewTerritory.shortHoldWeek(held(15.0, 20.0, 20.0, 25.0, 25.0, 25.0, 25.0)))
        assertNull(NewTerritory.shortHoldWeek(held(15.0, 15.0, 17.0, 20.0, 20.0, 20.0, 20.0, 25.0)))
        assertNull(NewTerritory.shortHoldWeek(held(20.0, 20.0, 20.0, 20.0, 25.0, 25.0)))
    }

    @Test
    fun `generated plans at the cap and past it raise no rule-1 or other plan-check finding`() {
        PlanFixtures.assertIntentHolds(planAt(base()))
        PlanFixtures.assertIntentHolds(planAt(base(ceilingMiles = 34.2)))
        PlanFixtures.assertIntentHolds(planAt(base(type = PlanType.RACE)))
    }

    @Test
    fun `the biggest week changes no generated plan, so plans without history are byte-identical`() {
        val spec = spec(base(ceilingMiles = 34.2, peakWeekMiles = null))
        val without = PlanGenerator.generate(spec)
        val with = PlanGenerator.generate(spec.withBasis { copy(peakWeek = PEAK_WEEK_MILES * mile) })

        assertEquals(without.written(), with.written())
        assertEquals(without.weeks, with.weeks)
        assertEquals(without.intent, with.intent)
    }

    @Test
    fun `Base, Maintenance and Post-race plans show no race-only check, a Race plan shows both`() {
        val raceOnly = setOf(Rule.R4, Rule.R5)
        val rules = { request: PlanRequest ->
            RulesEngine.planChecks(planAt(request), PlanFixtures.TODAY.toKotlinLocalDate()).map { it.rule }.toSet()
        }

        assertEquals(raceOnly, raceOnly intersect rules(base(type = PlanType.RACE)))
        assertEquals(emptySet(), raceOnly intersect rules(base()))
        assertEquals(emptySet(), raceOnly intersect rules(base(type = PlanType.MAINTENANCE)))
        assertEquals(emptySet(), raceOnly intersect rules(PlanFixtures.postRaceRequest(method, TEN_K_M)))
    }

    private companion object {
        const val BASE_WEEKS = 16
        const val CURRENT_MILES = 15.0
        const val PEAK_WEEK_MILES = 18.0
        const val LONGEST_RUN_MILES = 6.0
    }
}
