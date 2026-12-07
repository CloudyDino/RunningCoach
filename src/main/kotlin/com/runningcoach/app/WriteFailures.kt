package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException

/**
 * Whether the request reached intervals.icu and succeeded although its body was unreadable: the client reports that
 * as an exception with the 2xx status, so the write most likely landed.
 */
internal val IntervalsApiException.answeredSuccess: Boolean get() = status != null && status in SUCCESS_STATUSES

/** Whether the write may have landed: it answered 2xx, failed in transport, or answered a server error. */
internal val IntervalsApiException.mayHaveLanded: Boolean
    get() = answeredSuccess || status == null || status >= FIRST_SERVER_ERROR

/** [block]'s value, or null when its request failed. */
internal suspend fun <T> runCatchingApi(block: suspend () -> T): T? =
    try {
        block()
    } catch (e: IntervalsApiException) {
        null
    }

/**
 * [call] failed with [e] after [written]: [target] counts as written when the call answered 2xx, and as uncertain
 * when it may have reached the server before failing.
 */
internal fun writeFailure(
    call: String,
    written: List<WrittenObject>,
    target: WrittenObject,
    e: IntervalsApiException,
): AcceptResult.Failure =
    when {
        e.answeredSuccess -> AcceptResult.Failure(call, written + target, "$call failed (${e.message}).")
        e.mayHaveLanded ->
            AcceptResult.Failure(call, written, "$call failed (${e.message}); it may still have been applied.", listOf(target))
        else -> AcceptResult.Failure(call, written, "$call failed (${e.message}).")
    }

private val SUCCESS_STATUSES = 200..299
private const val FIRST_SERVER_ERROR = 500
