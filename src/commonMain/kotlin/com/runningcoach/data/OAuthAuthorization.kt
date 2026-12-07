package com.runningcoach.data

/** Public identifier of the registered intervals.icu application; the client has no secret. */
const val OAUTH_CLIENT_ID = "2225"

/** An authorization code and the PKCE verifier its exchange needs; `toString()` reveals neither. */
class OAuthAuthorization(
    val code: String,
    val verifier: String,
) {
    override fun toString(): String = "OAuthAuthorization(***)"
}
