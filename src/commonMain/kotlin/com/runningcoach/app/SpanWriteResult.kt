package com.runningcoach.app

import com.runningcoach.domain.CalendarSpan

sealed interface SpanWriteResult {
    /** Written, and read back as sent: [span] is the event as intervals.icu holds it (AC 27). */
    data class Saved(
        val span: CalendarSpan,
    ) : SpanWriteResult

    /**
     * The write may have landed, but was not confirmed as sent (AC 28, 29, SPEC-2): [message] says how; [span] is the
     * event as last known, read back or as the write answered, null when it is not known. [externalId] is a browser
     * create's own match key, which a later Check again looks for even once the create has settled elsewhere.
     */
    data class Unconfirmed(
        val message: String,
        val span: CalendarSpan?,
        val externalId: String? = null,
    ) : SpanWriteResult

    /** Removed, and read back gone (AC 48). */
    data object Removed : SpanWriteResult

    /** The same entry is on the calendar already; nothing was sent (AC 26). */
    data object AlreadyThere : SpanWriteResult

    /** The event reads differently from what was shown; nothing was sent, and [fresh] is how it reads now (AC 40, 46). */
    data class Changed(
        val fresh: CalendarSpan,
    ) : SpanWriteResult

    /** The event is no longer in intervals.icu; nothing was sent (AC 41, 46). */
    data object Gone : SpanWriteResult

    /** A create not confirmed was looked for again and is not there as sent; nothing was sent (SEC-1). */
    data object NotThere : SpanWriteResult

    /** Nothing was sent, for [reason] (AC 42, 50, SPEC-3). */
    data class NotWritable(
        val reason: String,
    ) : SpanWriteResult

    /** A read failed before anything was sent, or the write failed and nothing is known to have landed (SPEC-1, AC 30, 47). */
    data class Failure(
        val message: String,
    ) : SpanWriteResult

    /** Another write for the athlete was in flight; nothing was sent (AC 51). */
    data object Busy : SpanWriteResult
}
