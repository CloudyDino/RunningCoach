package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanReadiness
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The race-readiness report: the user's Daniels half (19 weeks, 5.8 mi a week, a 7.1 mi longest run, VDOT 33.8, blank
 * ceiling) at 4 and 5 runs, and three typical runners (5 runs, VDOT 45, blank ceiling, a longest run of 30% of the week):
 * weekly volumes, the longest run and the readiness note's lines. Opt-in: READINESS_REPORT=1 writes
 * build/reports/readiness-report.txt.
 */
class ReadinessReportTest {
    private data class Runner(
        val label: String,
        val case: PlanGrid.Case,
    )

    private fun daniels(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        longestMiles: Double,
        vdot: Double,
    ) = PlanGrid.Case(
        DanielsMethod(),
        distanceM,
        runs,
        weeks,
        miles,
        PlanGrid.Ceiling.BLANK,
        vdot,
        com.runningcoach.domain.DistanceUnit.MI,
        downWeeks = false,
        pastPeak = false,
        longestMiles = longestMiles,
    )

    private val runners =
        listOf(
            Runner("User's half, 4 runs", daniels(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8)),
            Runner("User's half, 5 runs", daniels(HALF_MARATHON_M, 5, 19, 5.8, 7.1, 33.8)),
            Runner("10K at 20 mi/week", daniels(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)),
            Runner("Half at 35 mi/week", daniels(HALF_MARATHON_M, 5, 16, 35.0, 10.5, 45.0)),
            Runner("Marathon at 45 mi/week", daniels(MARATHON_M, 5, 18, 45.0, 13.5, 45.0)),
        )

    @Test
    fun `write the readiness report`() {
        assumeTrue(System.getenv("READINESS_REPORT") == "1")
        val report =
            runners.joinToString("\n\n") { runner ->
                val outcome = PlanGrid.outcome(runner.case) as PlanGrid.Outcome.Plan
                val plan = outcome.plan
                val miles = { m: Double -> formatOneDecimal(m / METERS_PER_MILE) }
                buildString {
                    appendLine("## ${runner.label}")
                    appendLine("Default ceiling: ${outcome.default?.let(miles)} mi")
                    appendLine("Weekly volumes (mi): ${plan.weeks.joinToString(", ") { miles(it.volume) }}")
                    appendLine(
                        "Peak: ${miles(
                            PlanGrid.peak(plan),
                        )} mi; longest run: ${miles(PlanGrid.longest(plan))} mi; hold ${plan.spec.buildHoldWeeks} weeks",
                    )
                    noteLines(runner.case, plan).forEach { appendLine("Note: $it") }
                }.trimEnd()
            }
        val file = RepoFiles.file("build/reports/readiness-report.txt")
        file.parentFile.mkdirs()
        file.writeText(report + "\n")
        println(report)
    }

    private fun noteLines(
        case: PlanGrid.Case,
        plan: GeneratedPlan,
    ): List<String> {
        val request = PlanGrid.request(case)
        val start = plan.spec.startDate
        val signals =
            ReadinessSignals(
                weeklyDistanceM = case.miles * METERS_PER_MILE,
                longestRunM = case.longestMiles?.let { it * METERS_PER_MILE },
                runsPerWeek = case.runs,
                weeklyTimeSec = null,
                weeksWithRuns = RaceReadiness.HISTORY_WEEKS,
            )
        val note = RaceReadiness.note(case.distanceM, signals, request.method.id, start, checkNotNull(plan.spec.raceDate), goalSet = false)
        val units = Units.MILES
        val raceName = { m: Double -> distanceLabel(m, units).replaceFirstChar(Char::lowercase) }
        check(
            PlanRequestValidator.validate(
                request.copy(volumeCeiling = plan.spec.volumeCeiling),
            ) is com.runningcoach.domain.PlanValidation.Ok,
        )
        val fit = PlanReadiness.assess(request, plan)?.let(PlanReadinessState::Assessed)
        return note.lines(units::readinessValue, units::readinessThreshold, raceName, fit).map {
            (if (it.good) "[good] " else "[attention] ") +
                it.text
        }
    }
}
