package com.runningcoach.oauth

/** The permissions used by the desktop app; WRITE includes READ on intervals.icu. */
const val OAUTH_SCOPES = "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"

/** Validates the redirect before any authorization code can be exchanged. */
fun authorizationCode(
    parameters: Map<String, List<String>>,
    expectedState: String,
): String {
    require(parameters["state"]?.singleOrNull() == expectedState) { "Sign-in state did not match. Try again." }
    val error = parameters["error"]?.singleOrNull()
    require(error == null) { "Sign-in was declined or unavailable. The app may be awaiting intervals.icu approval." }
    return parameters["code"]?.singleOrNull()?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("The sign-in response did not contain a code. Try again.")
}
