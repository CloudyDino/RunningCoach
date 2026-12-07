package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException

/**
 * Whether the request reached intervals.icu and succeeded although its body was unreadable: the client reports that
 * as an exception with the 2xx status, so the write most likely landed.
 */
internal val IntervalsApiException.answeredSuccess: Boolean get() = status != null && status in SUCCESS_STATUSES

/** Whether the write may have landed, including platform-reported uncertain outcomes. */
internal val IntervalsApiException.mayHaveLanded: Boolean
    get() = writeOutcomeUncertain || answeredSuccess || status == null || status >= FIRST_SERVER_ERROR

/** [block]'s value, or null when its request failed. */
internal suspend fun <T> runCatchingApi(block: suspend () -> T): T? =
    try {
        block()
    } catch (e: IntervalsApiException) {
        null
    }

private val SUCCESS_STATUSES = 200..299
private const val FIRST_SERVER_ERROR = 500
