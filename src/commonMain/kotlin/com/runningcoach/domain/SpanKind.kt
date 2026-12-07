package com.runningcoach.domain

/**
 * A multi-day calendar category; an [illness] span is SICK or INJURED. AWAY is an away period kept in the app's
 * preferences, never an intervals.icu category.
 */
enum class SpanKind(
    val illness: Boolean,
) {
    SICK(true),
    INJURED(true),
    HOLIDAY(false),
    AWAY(false),
}
