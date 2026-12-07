package com.runningcoach.data

internal expect fun oauthEncode(value: String): String

internal expect val outgoingUserAgent: String?

/** A browser cannot assume a failed write request has stopped running at the server. */
internal expect val replayUncertainWrites: Boolean

/** Returns a safe transport failure or null for exceptions which must propagate unchanged. */
internal expect fun transportFailure(error: Throwable): Throwable?
