package com.runningcoach.app

import java.io.IOException

internal actual fun platformPreferencesFailure(
    verb: String,
    error: Throwable,
): PreferencesException? =
    if (error is IOException) PreferencesException("Could not $verb the preferences file: ${error.message}", error) else null
