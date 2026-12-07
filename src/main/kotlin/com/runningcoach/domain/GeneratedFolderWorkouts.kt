package com.runningcoach.domain

/** This generated plan's workouts as its folder holds them, in its order. */
fun GeneratedPlan.folderWorkouts(): List<FolderWorkout> =
    workouts.map {
        FolderWorkout(it.day, it.date, it.name, it.description)
    }
