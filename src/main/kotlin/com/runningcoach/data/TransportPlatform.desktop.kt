package com.runningcoach.data

import java.io.IOException
import java.nio.channels.UnresolvedAddressException

internal actual val outgoingUserAgent: String? = AppInfo.USER_AGENT
internal actual val replayUncertainCreates: Boolean = true

internal actual fun transportFailure(error: Throwable): Throwable? =
    when (error) {
        is IOException -> error
        is UnresolvedAddressException -> IOException("unresolved address", error)
        else -> null
    }
