package com.runningcoach.data

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class IntervalsAuthTest {
    @Test
    fun credentialsAndTokenNeverPrintTheirSecrets() {
        val secret = "synthetic-secret"
        assertFalse(ApiCredentials(secret).toString().contains(secret))
        assertFalse(ApiCredentials(secret, oauth = true).toString().contains(secret))
        assertFalse(OAuthTokenResponse("Bearer", secret, "read", OAuthAthlete("i1")).toString().contains(secret))
    }

    @Test
    fun tokenResponseUsesProviderFieldNames() {
        val response =
            Json.decodeFromString<OAuthTokenResponse>(
                """{"token_type":"Bearer","access_token":"synthetic","scope":"read","athlete":{"id":"i1"}}""",
            )
        assertEquals("Bearer", response.tokenType)
        assertEquals("synthetic", response.accessToken)
        assertEquals("i1", response.athlete.id)
    }
}
