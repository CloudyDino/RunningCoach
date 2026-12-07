package com.runningcoach.data

/**
 * A failed intervals.icu call; [status] is the last HTTP status, or null for a transport failure.
 * [writeOutcomeUncertain] means the write may have landed even if its status suggests rejection.
 */
class IntervalsApiException(
    val method: String,
    val path: String,
    val status: Int?,
    message: String,
    cause: Throwable? = null,
    val writeOutcomeUncertain: Boolean = false,
) : Exception(message, cause)
