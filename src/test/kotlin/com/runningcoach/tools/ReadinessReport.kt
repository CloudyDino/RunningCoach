package com.runningcoach.tools

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanReadiness
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.RaceReadiness
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.RepoFiles
import com.runningcoach.ui.Units
import com.runningcoach.ui.distanceLabel
import com.runningcoach.ui.readinessThreshold
import com.runningcoach.ui.readinessValue
import kotlinx.coroutines.runBlocking

/**
 * The race-readiness report (`./gradlew readinessReport`): for each example runner, the plan the builder builds (blank
 * ceiling), its weekly volumes and longest run, and the readiness note it shows, written to
 * build/reports/readiness-report.txt.
 */
private class Runner(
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
    DistanceUnit.MI,
    downWeeks = false,
    pastPeak = false,
    longestMiles = longestMiles,
)

private val RUNNERS =
    listOf(
        Runner("User's half, 4 runs (VDOT 33.8)", daniels(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8)),
        Runner("User's half, 5 runs (VDOT 33.8)", daniels(HALF_MARATHON_M, 5, 19, 5.8, 7.1, 33.8)),
        Runner("10K at 20 mi/week (5 runs, VDOT 45)", daniels(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)),
        Runner("Half at 35 mi/week (5 runs, VDOT 45)", daniels(HALF_MARATHON_M, 5, 16, 35.0, 10.5, 45.0)),
        Runner("Marathon at 45 mi/week (5 runs, VDOT 45)", daniels(MARATHON_M, 5, 18, 45.0, 13.5, 45.0)),
        Runner("Slow half at 30 mi/week (5 runs, VDOT 24)", daniels(HALF_MARATHON_M, 5, 16, 30.0, 9.0, 24.0)),
        Runner("Half at 60 mi/week on 4 runs (VDOT 38)", daniels(HALF_MARATHON_M, 4, 16, 60.0, 18.0, 38.0)),
        Runner("Half at 60 mi/week on 3 runs (VDOT 38)", daniels(HALF_MARATHON_M, 3, 16, 60.0, 18.0, 38.0)),
        Runner("Marathon at 25 mi/week on 4 runs (VDOT 30)", daniels(MARATHON_M, 4, 18, 25.0, 8.0, 30.0)),
        Runner("Marathon at 60 mi/week on 4 runs (VDOT 30)", daniels(MARATHON_M, 4, 18, 60.0, 15.0, 30.0)),
    )

fun main() {
    val report = RUNNERS.joinToString("\n\n") { describe(it) }
    val file = RepoFiles.file("build/reports/readiness-report.txt")
    file.parentFile.mkdirs()
    file.writeText(report + "\n")
    println(report)
}

private fun describe(runner: Runner): String {
    val outcome = PlanGrid.outcome(runner.case) as PlanGrid.Outcome.Plan
    val plan = outcome.plan
    val miles = { m: Double -> formatOneDecimal(m / METERS_PER_MILE) }
    return buildString {
        appendLine("## ${runner.label}")
        appendLine("Default ceiling: ${outcome.default?.let(miles)} mi; build hold ${plan.spec.buildHoldWeeks} weeks")
        appendLine("Weekly volumes (mi): ${plan.weeks.joinToString(", ") { miles(it.volume) }}")
        appendLine("Peak: ${miles(PlanGrid.peak(plan))} mi; longest run: ${miles(PlanGrid.longest(plan))} mi")
        noteLines(runner.case, plan).forEach { appendLine("Note: $it") }
    }.trimEnd()
}

private fun noteLines(
    case: PlanGrid.Case,
    plan: GeneratedPlan,
): List<String> {
    val signals =
        ReadinessSignals(
            weeklyDistanceM = case.miles * METERS_PER_MILE,
            longestRunM = case.longestMiles?.let { it * METERS_PER_MILE },
            runsPerWeek = case.runs,
            weeklyTimeSec = null,
            weeksWithRuns = RaceReadiness.HISTORY_WEEKS,
        )
    val note =
        RaceReadiness.note(
            case.distanceM,
            signals,
            case.method.id,
            plan.spec.startDate,
            checkNotNull(plan.spec.raceDate),
            goalSet = false,
        )
    val fit = runBlocking { PlanReadiness.assess(PlanGrid.request(case), plan) }?.let(PlanReadinessState::Assessed)
    val units = Units.MILES
    val raceName = { m: Double -> distanceLabel(m, units).replaceFirstChar(Char::lowercase) }
    return note.lines(units::readinessValue, units::readinessThreshold, raceName, fit).map {
        (if (it.good) "[good] " else "[attention] ") +
            it.text
    }
}
