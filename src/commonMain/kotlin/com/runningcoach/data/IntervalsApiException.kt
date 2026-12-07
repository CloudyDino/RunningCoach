package com.runningcoach.data

/** A failed intervals.icu call; [status] is the last HTTP status, or null when the last attempt failed in transport. */
class IntervalsApiException(
    val method: String,
    val path: String,
    val status: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
