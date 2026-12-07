package com.runningcoach.domain

/** Classifies a workout's kind in priority order, using its labels and its race-day status. */
internal object WorkoutKindClassifier {
    private const val LONG_RUN_TITLE = "Long Run"
    private const val TIME_TRIAL_MARKER = "time trial"
    private val QUALITY_ZONES = setOf(Zone.T, Zone.I, Zone.R, Zone.SUB_T)

    fun classify(
        workout: PlanWorkout,
        zones: Set<Zone>,
        onRaceDay: Boolean,
    ): WorkoutKind {
        val leaves = workout.doc?.leaves().orEmpty()
        return when {
            onRaceDay || mentions(workout, StepLabels.RACE) -> WorkoutKind.RACE
            workout.name.trimStart().startsWith(LONG_RUN_TITLE, ignoreCase = true) -> WorkoutKind.LONG
            zones.any { it in QUALITY_ZONES } || mentions(workout, TIME_TRIAL_MARKER) -> WorkoutKind.QUALITY
            workout.name.contains(StepLabels.LONG, ignoreCase = true) || leaves.any { it.hasLabel(StepLabels.LONG) } -> WorkoutKind.LONG
            else -> WorkoutKind.EASY
        }
    }

    fun mentions(
        workout: PlanWorkout,
        marker: String,
    ): Boolean =
        workout.name.contains(marker, ignoreCase = true) ||
            workout.doc
                ?.leaves()
                .orEmpty()
                .any { it.label.orEmpty().contains(marker, ignoreCase = true) }
}
