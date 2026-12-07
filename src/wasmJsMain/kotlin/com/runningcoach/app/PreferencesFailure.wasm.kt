package com.runningcoach.app

internal actual fun platformPreferencesFailure(
    verb: String,
    error: Throwable,
): PreferencesException? = null
