package com.runningcoach.ui

/** A platform write failure that has a shared calendar message, or null for an unexpected error. */
internal expect fun calendarWriteFailure(error: Throwable): String?
