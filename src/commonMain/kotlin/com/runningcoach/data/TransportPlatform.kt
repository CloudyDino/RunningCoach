package com.runningcoach.data

internal expect fun oauthEncode(value: String): String

internal expect val outgoingUserAgent: String?

/** Returns a safe transport failure or null for exceptions which must propagate unchanged. */
internal expect fun transportFailure(error: Throwable): Throwable?
