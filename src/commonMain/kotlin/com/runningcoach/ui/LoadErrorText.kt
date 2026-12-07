package com.runningcoach.ui

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.oauth.OAUTH_SIGN_IN_EXPIRED
import io.ktor.http.encodeURLPathPart

internal fun browserReadErrorText(
    e: IntervalsApiException,
    oauth: Boolean,
    coachedIds: List<String>,
    nameOf: (String) -> String,
): String {
    if (!oauth && e.status in listOf(401, 403)) {
        return "intervals.icu refused the API key (HTTP ${e.status}). Disconnect in Settings and connect again with a current key."
    }
    return readLoadErrorText(e, oauth, coachedIds, nameOf).replace("Settings → Account", "Settings")
}

internal fun readLoadErrorText(
    e: IntervalsApiException,
    oauth: Boolean = false,
    coachedIds: List<String> = emptyList(),
    nameOf: (String) -> String = { it },
): String {
    val status = e.status ?: return "intervals.icu could not be reached. Check your connection, then refresh to try again."
    val athlete =
        coachedIds.firstOrNull {
            val path = "/athlete/${it.encodeURLPathPart()}"
            e.path == path || e.path.startsWith("$path/")
        }
    return when {
        oauth && status == 401 -> OAUTH_SIGN_IN_EXPIRED
        oauth && status == 403 && athlete != null ->
            "${nameOf(athlete)} hasn't allowed apps used by their coach to see their data. " +
                "They can turn it on in intervals.icu Settings → Apps."
        oauth && status == 403 ->
            "intervals.icu refused this request (HTTP 403). Check your sign-in permissions in intervals.icu Settings → Apps."
        status == 401 || status == 403 ->
            "intervals.icu refused the API key (HTTP $status). Check it in Settings, then refresh."
        status == 429 -> "intervals.icu is busy (HTTP $status). Wait a moment, then refresh."
        status >= 500 -> "intervals.icu had a problem answering (HTTP $status). Refresh to try again."
        else -> "intervals.icu could not answer this request (HTTP $status). Refresh to try again."
    }
}
