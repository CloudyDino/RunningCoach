package com.runningcoach.domain

/** What a revised plan does to its workout [workoutId] (SPEC AC 63–67). */
sealed interface RevisionOp {
    val workoutId: Long

    /** Drops the workout. */
    data class Remove(
        override val workoutId: Long,
    ) : RevisionOp

    /** Keeps the workout's date with [name] and the workout text [description] in its place. */
    data class Replace(
        override val workoutId: Long,
        val name: String,
        val description: String,
    ) : RevisionOp
}
