package com.runningcoach.oauth

/** The permissions used by the desktop app; WRITE includes READ on intervals.icu. */
const val OAUTH_SCOPES = "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE"

class OAuthAuthorizationError(
    message: String,
) : IllegalArgumentException(message)

/** Validates the redirect before any authorization code can be exchanged. */
fun authorizationCode(
    parameters: Map<String, List<String>>,
    expectedState: String,
): String {
    val states = parameters["state"]
    val errors = parameters["error"]
    if (errors != null) {
        require(states == null || states.singleOrNull() == expectedState) { "Sign-in state did not match. Try again." }
        val error =
            errors.singleOrNull()?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Invalid sign-in response. Try again.")
        throw OAuthAuthorizationError(
            if (error == "access_denied") "Sign-in was declined." else "Sign-in failed at intervals.icu.",
        )
    }
    require(states?.singleOrNull() == expectedState) { "Sign-in state did not match. Try again." }
    return parameters["code"]?.singleOrNull()?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("The sign-in response did not contain a code. Try again.")
}
