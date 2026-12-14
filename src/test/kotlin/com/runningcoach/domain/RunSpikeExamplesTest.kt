package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertTrue

class RunSpikeExamplesTest {
    @Test
    fun `report before and after examples and keep generated training runs within the guard`() {
        val mile = METERS_PER_MILE
        val cases =
            listOf(
                example(
                    label = "2 mi beginner",
                    vdot = 33.8,
                    distance = FIVE_K_M,
                    weeks = 12,
                    runs = 3,
                    weeklyVolume = 6 * mile,
                    recentLongest = 2 * mile,
                ),
                example(
                    label = "user half-marathon",
                    vdot = 33.8,
                    distance = HALF_MARATHON_M,
                    weeks = 19,
                    runs = 4,
                    weeklyVolume = 5.8 * mile,
                    recentLongest = 7.1 * mile,
                ),
                example(
                    label = "40 mi runner",
                    vdot = 50.0,
                    distance = HALF_MARATHON_M,
                    weeks = 19,
                    runs = 5,
                    weeklyVolume = 40 * mile,
                    recentLongest = 12 * mile,
                ),
            )

        cases.forEach { (label, spec) ->
            val methodBuilder =
                when (spec.method.id) {
                    MethodId.DANIELS -> DanielsPlanBuilder
                    MethodId.SINGLES -> SinglesPlanBuilder
                }
            val context = PlanContext(spec, spec.method.bands(spec.anchorVdot), schedule(spec), methodBuilder)
            val before = context.layout().workouts()
            val after = PlanGenerator.generate(spec)
            val history = RunSpikeGuard.withPostRace(spec.basis.recentRuns, after.intent, spec.method.volumeUnit).toMutableList()
            after.workouts.sortedBy { it.date }.forEach { run ->
                if (run.kind != WorkoutKind.RACE) {
                    assertTrue(
                        RunSpikeGuard.passes(run.date, run.volume, history),
                        "$label ${run.date} ${run.volume} exceeds the recent-run guard",
                    )
                }
                history += RunVolume(run.date, run.volume)
            }
            val beforeByDate = before.associateBy { it.date }
            val changed =
                after.workouts.count { run ->
                    val original = beforeByDate[run.date]
                    original == null ||
                        abs(original.volume - run.volume) > VolumeMath.VOLUME_EPSILON ||
                        original.steps != run.steps
                }
            println(
                "$label before: ${summaryDrafts(spec, before)}; after: ${summaryWorkouts(spec, after.workouts)}; " +
                    "changed runs $changed",
            )
        }
    }

    private fun example(
        label: String,
        vdot: Double,
        distance: Double,
        weeks: Int,
        runs: Int,
        weeklyVolume: Double,
        recentLongest: Double,
    ): Pair<String, PlanSpec> {
        val method = DanielsMethod()
        val request =
            PlanFixtures.request(
                method = method,
                weeks = weeks,
                runsPerWeek = runs,
                raceDistanceM = distance,
                ceiling = null,
                anchor = PlanGrid.anchor(vdot),
                currentVolume = weeklyVolume,
                recentLongestRun = recentLongest,
            )
        val ceiling = request.volumeCeiling ?: PlanRequestValidator.defaultCeiling(request)
        val spec =
            when (val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = ceiling))) {
                is PlanValidation.Ok -> validation.spec
                else -> error("$label: $validation")
            }
        return label to
            spec.copy(
                basis =
                    spec.basis.copy(
                        recentRuns = listOf(RunVolume(PlanFixtures.TODAY.toKotlinLocalDate(), recentLongest)),
                    ),
            )
    }

    private fun summaryDrafts(
        spec: PlanSpec,
        drafts: List<Draft>,
    ): String {
        val unit = spec.method.volumeUnit
        val weekly =
            drafts
                .groupBy { weekIndexFrom(spec.folderStart, it.date) }
                .mapValues { (_, runs) -> runs.sumOf { it.volume } }
        val longest = drafts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume } ?: 0.0

        fun shown(value: Double): String =
            if (unit == VolumeUnit.DISTANCE_M) {
                "${formatDecimal(value / METERS_PER_MILE)} mi"
            } else {
                "${formatDecimal(value / SECONDS_PER_MINUTE)} min"
            }
        return "${drafts.size} runs, peak ${shown(weekly.values.maxOrNull() ?: 0.0)}, longest ${shown(longest)}"
    }

    private fun summaryWorkouts(
        spec: PlanSpec,
        workouts: List<PlannedWorkout>,
    ): String {
        val unit = spec.method.volumeUnit
        val weekly = workouts.groupBy { it.weekIndex }.mapValues { (_, runs) -> runs.sumOf { it.volume } }
        val longest = workouts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume } ?: 0.0

        fun shown(value: Double): String =
            if (unit == VolumeUnit.DISTANCE_M) {
                "${formatDecimal(value / METERS_PER_MILE)} mi"
            } else {
                "${formatDecimal(value / SECONDS_PER_MINUTE)} min"
            }
        return "${workouts.size} runs, peak ${shown(weekly.values.maxOrNull() ?: 0.0)}, longest ${shown(longest)}"
    }
}
