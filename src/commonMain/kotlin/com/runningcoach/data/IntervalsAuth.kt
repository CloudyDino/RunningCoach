package com.runningcoach.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64

/** The intervals.icu API key or OAuth token; `toString()` never reveals it. */
class ApiCredentials(
    val apiKey: String,
    val oauth: Boolean = false,
) {
    internal fun authorizationHeader(): String =
        if (oauth) "Bearer $apiKey" else "Basic " + Base64.Default.encode("API_KEY:$apiKey".encodeToByteArray())

    override fun toString(): String = "ApiCredentials(secret=***, oauth=$oauth)"
}

@Serializable
class OAuthTokenResponse(
    @SerialName("token_type") val tokenType: String,
    @SerialName("access_token") val accessToken: String,
    val scope: String,
    val athlete: OAuthAthlete,
) {
    override fun toString(): String = "OAuthTokenResponse(accessToken=***)"
}

@Serializable
class OAuthAthlete(
    val id: String,
    val name: String? = null,
)

/** How the client's last request went, for the sidebar's connection line. */
enum class ConnectionStatus {
    /** No request has finished yet. */
    UNKNOWN,

    /** The last request got a response, whatever its HTTP status. */
    CONNECTED,

    /** A request failed and waits to be retried. */
    RECONNECTING,

    /** The last request failed on the network with no retry left. */
    OFFLINE,
}
