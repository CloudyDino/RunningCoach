package com.runningcoach.data

import io.ktor.client.engine.js.JsError

internal actual fun oauthEncode(value: String): String =
    js("encodeURIComponent(value).replace(/[!'()~]/g, c => '%' + c.charCodeAt(0).toString(16).toUpperCase()).replace(/%20/g, '+')")

internal actual val outgoingUserAgent: String? = null
internal actual val replayUncertainCreates: Boolean = false

internal actual fun transportFailure(error: Throwable): Throwable? =
    if (error is JsError || error.cause is JsError) Exception("network request failed") else null
