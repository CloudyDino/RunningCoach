package com.runningcoach.ui

import kotlinx.coroutines.Job

/** A load step that failed outside intervals.icu; [message] is shown to the user. */
internal class LoadException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** A job that has already completed: what an action that has nothing to do returns. */
internal fun completedJob(): Job = Job().apply { complete() }
