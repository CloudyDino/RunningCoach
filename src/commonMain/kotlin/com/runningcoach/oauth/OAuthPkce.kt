package com.runningcoach.oauth

import com.runningcoach.data.oauthEncode
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.io.encoding.Base64

/** The intervals.icu page that asks the user to grant access. */
const val OAUTH_AUTHORIZE_URL = "https://intervals.icu/oauth/authorize"

private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

/** A new unpredictable 256-bit value, base64url without padding: a PKCE verifier (RFC 7636 §4.1) or an OAuth state. */
fun newOAuthSecret(): String = base64Url.encode(secureRandomBytes(32))

/** The S256 code challenge of [verifier] (RFC 7636 §4.2). */
fun pkceS256Challenge(verifier: String): String = base64Url.encode(SHA256().digest(verifier.encodeToByteArray()))

/** The authorize URL for the public client [clientId]; every value is form-encoded, and no secret is ever part of it. */
fun oauthAuthorizeUrl(
    clientId: String,
    redirectUri: String,
    state: String,
    challenge: String,
): String {
    val values =
        listOf(
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "scope" to OAUTH_SCOPES,
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        )
    return "$OAUTH_AUTHORIZE_URL?" + values.joinToString("&") { (name, value) -> "$name=${oauthEncode(value)}" }
}

/** [size] bytes from the platform's cryptographically secure generator; throws rather than fall back to a weaker one. */
internal expect fun secureRandomBytes(size: Int): ByteArray
