package com.runningcoach.ui

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RunPattern
import com.runningcoach.domain.VolumeUnit
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.junit.jupiter.api.Test

/**
 * Read-only Kotlin behavior for slice 03 batch 1a. This exporter is injected into the oracle
 * test source set, so no Kotlin source is changed and no plan/history persistence is consulted.
 */
class GeneratorFixtureExporter {
    @Test
    fun exportGeneratorFixtures() {
        val output = Path.of(checkNotNull(System.getenv("RC_PARITY_OUTPUT_DIR")))
        Files.createDirectories(output)
        val today = LocalDate(2026, 12, 9)
        val basis = ProgressionBasis(currentVolume = 20.0 * METERS_PER_MILE, recentLongestRun = 5.0 * METERS_PER_MILE)
        val pattern = RunPattern(4, setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY, DayOfWeek.SUNDAY), DayOfWeek.SUNDAY)
        val weekdays =
            DayOfWeek.entries.associateWith { DayAvailability.NORMAL }.toMutableMap().apply {
                this[DayOfWeek.TUESDAY] =
                    DayAvailability(Availability.UNAVAILABLE, null)
                this[DayOfWeek.THURSDAY] =
                    DayAvailability(Availability.LIMITED, 2_700)
            }
        val loaded =
            LoadedInputs(
                today = today,
                bases = VolumeUnit.entries.associateWith { basis },
                pattern = pattern,
                weekdays = weekdays,
                takenNames = setOf("5K · Dec 2026"),
            )
        val applied = GeneratorDefaults.apply(GeneratorState(), loaded, emptySet())
        val touched = GeneratorDefaults.apply(
            GeneratorState(
                runsPerWeek = 3,
                unavailableDays = setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY),
                longRunDay = DayOfWeek.SATURDAY,
            ),
            loaded,
            setOf(Prefill.RUN_PATTERN),
        )
        val missing =
            GeneratorRequest.read(
                GeneratorState(
                    method = MethodId.DANIELS,
                    startDate = today.plus(DatePeriod(days = 7)),
                ),
                loaded,
            )
        val anchor =
            AnchorCandidate(
                AnchorSource.RACE,
                today.minus(DatePeriod(days = 21)),
                FIVE_K_M,
                1_500.0,
                "synthetic-race",
            )
        val ready =
            GeneratorDefaults.apply(
                GeneratorState(
                    method = MethodId.DANIELS,
                    startDate = LocalDate(2026, 12, 14),
                    raceDate = LocalDate(2027, 3, 21),
                    raceDistanceM = FIVE_K_M,
                    selectedAnchor = anchor,
                    baseAnchor = anchor,
                    computedCurrentVolume = basis.currentVolume,
                    computedRecentLongestRun = basis.recentLongestRun,
                    distanceUnit = DistanceUnit.MI,
                ),
                loaded,
                emptySet(),
            )
        val (request, requestErrors) = GeneratorRequest.read(ready, loaded)
        check(requestErrors.isEmpty())
        val plan = PlanRequestValidator.plan(checkNotNull(request))
        checkNotNull(plan)

        val rows =
            listOf(
                "# type\tcase\tpayload",
                "DEFAULT\tstart\t${applied.startDate}",
                "DEFAULT\truns\t${applied.runsPerWeek}",
                "DEFAULT\tunavailable\t${applied.unavailableDays.joinToString(",") { it.name }}",
                "DEFAULT\tlongDay\t${applied.longRunDay.name}",
                "DEFAULT\tlimited\t${applied.limitedWeekdays[DayOfWeek.THURSDAY]}",
                "DEFAULT\tname\t${applied.name}",
                "DEFAULT\tprefill\t${applied.prefilled.sortedBy { it.ordinal }.joinToString(",")}",
                "TOUCHED\truns\t${touched.runsPerWeek}",
                "TOUCHED\tunavailable\t${touched.unavailableDays.joinToString(",") { it.name }}",
                "TOUCHED\tlongDay\t${touched.longRunDay.name}",
                "ERROR\tfields\t${missing.second.keys.sorted().joinToString(",")}",
                "READY\tweeks\t${plan.spec.weeks}",
                "READY\tworkouts\t${plan.workouts.size}",
                "READY\tstart\t${plan.spec.startDate}",
                "READY\tceiling\t${bits(plan.spec.volumeCeiling)}",
                "READY\tvdot\t${bits(AnchorSelector.anchorVdot(checkNotNull(plan.spec.anchor)))}",
                "READY\tname\t${plan.spec.name}",
            )
        Files.write(
            output.resolve("generator-corpus.tsv"),
            rows.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun bits(value: Double): String =
        java.lang.Double.doubleToRawLongBits(value).toULong().toString(16)
}
