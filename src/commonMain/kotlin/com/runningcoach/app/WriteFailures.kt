package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException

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
