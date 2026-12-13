package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals

class FitnessProjectionTest {
    @Test
    fun `starting values prefer projected day before future start and today's values for past starts`() {
        val today = LocalDate(2026, 12, 10)
        val projectedDate = LocalDate(2026, 12, 14)
        val records =
            listOf(
                record(today, 40.0, 45.0),
                record(projectedDate, 44.0, 53.0),
            )

        val future = FitnessProjection.startingValues(records, today, LocalDate(2026, 12, 15))
        val past = FitnessProjection.startingValues(records, today, LocalDate(2026, 12, 9))

        assertEquals(projectedDate, future.date)
        assertEquals(44.0, future.fitness)
        assertEquals(53.0, future.fatigue)
        assertEquals(FitnessStartSource.PROJECTED, future.source)
        assertEquals(today, past.date)
        assertEquals(40.0, past.fitness)
        assertEquals(45.0, past.fatigue)
        assertEquals(FitnessStartSource.TODAY, past.source)
    }

    @Test
    fun `missing projection decays latest complete pair with distinct ctl and atl constants`() {
        val today = LocalDate(2026, 12, 10)
        val latest = LocalDate(2026, 12, 12)
        val planStart = LocalDate(2026, 12, 15)
        val projectionDate = planStart.minus(1, kotlinx.datetime.DateTimeUnit.DAY)
        val result =
            FitnessProjection.startingValues(
                listOf(record(today, 40.0, 50.0), record(latest, 42.0, 56.0)),
                today,
                planStart,
            )

        assertEquals(projectionDate, result.date)
        assertEquals(42.0 * exp(-2.0 / 42.0), result.fitness, 0.0001)
        assertEquals(56.0 * exp(-2.0 / 7.0), result.fatigue, 0.0001)
        assertEquals(FitnessStartSource.DECAYED, result.source)
    }

    @Test
    fun `missing start-day wellness carries latest values with estimated loads from projected runs`() {
        val today = LocalDate(2026, 12, 10)
        val latest = LocalDate(2026, 12, 11)
        val start = LocalDate(2026, 12, 15)
        val target = start.minus(1, kotlinx.datetime.DateTimeUnit.DAY)
        val loads =
            mapOf(
                LocalDate(2026, 12, 12) to 30.0,
                LocalDate(2026, 12, 13) to 10.0,
                LocalDate(2026, 12, 14) to 40.0,
            )
        val expected =
            FitnessProjection
                .project(
                    startDate = latest.plus(1, kotlinx.datetime.DateTimeUnit.DAY),
                    endDate = target,
                    anchorDate = latest,
                    startingFitness = 42.0,
                    startingFatigue = 56.0,
                    dailyLoads = loads,
                ).last()

        val result =
            FitnessProjection.startingValues(
                listOf(record(today, 40.0, 50.0), record(latest, 42.0, 56.0)),
                today,
                start,
                projectedLoads = loads,
            )

        assertEquals(target, result.date)
        assertEquals(expected.fitness, result.fitness, 0.0001)
        assertEquals(expected.fatigue, result.fatigue, 0.0001)
        assertEquals(FitnessStartSource.PROJECTED_RUNS, result.source)
    }

    @Test
    fun `projected loads start from zero when there is no wellness history`() {
        val today = LocalDate(2026, 12, 10)
        val start = LocalDate(2026, 12, 15)
        val target = start.minus(1, kotlinx.datetime.DateTimeUnit.DAY)
        val loads = mapOf(LocalDate(2026, 12, 12) to 30.0, LocalDate(2026, 12, 14) to 40.0)
        val expected =
            FitnessProjection
                .project(
                    startDate = today,
                    endDate = target,
                    anchorDate = today.minus(1, kotlinx.datetime.DateTimeUnit.DAY),
                    startingFitness = 0.0,
                    startingFatigue = 0.0,
                    dailyLoads = loads,
                ).last()

        val result = FitnessProjection.startingValues(emptyList(), today, start, projectedLoads = loads)

        assertEquals(expected.fitness, result.fitness, 0.0001)
        assertEquals(expected.fatigue, result.fatigue, 0.0001)
        assertEquals(FitnessStartSource.PROJECTED_RUNS_NO_HISTORY, result.source)

        val unavailable = FitnessProjection.startingValues(emptyList(), today, start, wellnessAvailable = false, projectedLoads = loads)
        assertEquals(FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE, unavailable.source)
        assertEquals(expected.fitness, unavailable.fitness, 0.0001)
        assertEquals(expected.fatigue, unavailable.fatigue, 0.0001)
    }

    @Test
    fun `no wellness history defaults both starts to zero and identifies that source`() {
        val today = LocalDate(2026, 12, 10)
        val result = FitnessProjection.startingValues(emptyList(), today, LocalDate(2026, 12, 15))

        assertEquals(0.0, result.fitness)
        assertEquals(0.0, result.fatigue)
        assertEquals(FitnessStartSource.NO_HISTORY, result.source)
    }

    @Test
    fun `unavailable wellness also defaults to zero but does not claim that history is empty`() {
        val today = LocalDate(2026, 12, 10)
        val result = FitnessProjection.startingValues(emptyList(), today, LocalDate(2026, 12, 15), wellnessAvailable = false)

        assertEquals(0.0, result.fitness)
        assertEquals(0.0, result.fatigue)
        assertEquals(FitnessStartSource.UNAVAILABLE, result.source)
    }

    @Test
    fun `projection applies each day's load with exponential ctl and atl smoothing`() {
        val start = LocalDate(2026, 12, 11)
        val anchor = LocalDate(2026, 12, 10)
        val result =
            FitnessProjection.project(
                startDate = start,
                endDate = LocalDate(2026, 12, 12),
                anchorDate = anchor,
                startingFitness = 40.0,
                startingFatigue = 50.0,
                dailyLoads = mapOf(start to 42.0, start.plus(1, kotlinx.datetime.DateTimeUnit.DAY) to 0.0),
            )

        assertEquals(3, result.size)
        assertEquals(0.0, result[0].load)
        assertEquals(42.0, result[1].load)
        assertEquals(40.0 + (42.0 - 40.0) * (1.0 - exp(-1.0 / 42.0)), result[1].fitness, 0.0001)
        assertEquals(50.0 + (42.0 - 50.0) * (1.0 - exp(-1.0 / 7.0)), result[1].fatigue, 0.0001)
        assertEquals(result[2].fitness - result[2].fatigue, result[2].form, 0.0001)
        assertEquals(0.0, result[2].load)
    }

    @Test
    fun `loads scheduled before the selected plan start are not applied`() {
        val anchor = LocalDate(2026, 12, 10)
        val start = LocalDate(2026, 12, 12)
        val result =
            FitnessProjection.project(
                start,
                LocalDate(2026, 12, 12),
                anchor,
                40.0,
                50.0,
                mapOf(LocalDate(2026, 12, 11) to 100.0, start to 42.0),
            )

        assertEquals(0.0, result[1].load)
        assertEquals(42.0, result[2].load)
    }

    private fun record(
        date: LocalDate,
        ctl: Double,
        atl: Double,
    ) = WellnessRecord(date, mapOf("ctl" to ctl, "atl" to atl))
}
