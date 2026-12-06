package com.runningcoach.data

import com.runningcoach.oauth.authorizationCode
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.respondJson
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OAuthTest {
    @Test
    fun `PKCE follows RFC 7636 and generates distinct valid verifiers`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        val first = randomOAuthValue()
        assertTrue(first.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertNotEquals(first, randomOAuthValue())
    }

    @Test
    fun `state and code must each appear exactly once`() {
        assertEquals("synthetic-code", authorizationCode(mapOf("state" to listOf("state"), "code" to listOf("synthetic-code")), "state"))
        assertFailsWith<IllegalArgumentException> {
            authorizationCode(
                mapOf("state" to listOf("wrong"), "code" to listOf("code")),
                "state",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            authorizationCode(mapOf("state" to listOf("state", "state"), "code" to listOf("code")), "state")
        }
        val error =
            assertFailsWith<IllegalArgumentException> {
                authorizationCode(mapOf("state" to listOf("state"), "error" to listOf("access_denied")), "state")
            }
        assertTrue(error.message.orEmpty().contains("approval"))
    }

    @Test
    fun `loopback listens only on IPv4 localhost and accepts one validated callback`() {
        OAuthLoopback(2000).use { listener ->
            val uri = URI(listener.redirectUri)
            assertEquals("127.0.0.1", uri.host)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<String> { listener.receive("synthetic-state") }
                Socket(uri.host, uri.port).use { socket ->
                    socket.getOutputStream().write(
                        "GET /?code=synthetic-code&state=synthetic-state HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(),
                    )
                    assertTrue(
                        socket
                            .getInputStream()
                            .bufferedReader()
                            .readText()
                            .contains("You can close this tab"),
                    )
                }
                assertEquals("synthetic-code", result.get(3, TimeUnit.SECONDS))
                assertFailsWith<java.net.ConnectException> { Socket(uri.host, uri.port).close() }
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `loopback times out`() {
        OAuthLoopback(30).use { listener ->
            val error = assertFailsWith<IllegalStateException> { listener.receive("state") }
            assertTrue(error.message.orEmpty().contains("pending approval"))
        }
    }

    @Test
    fun `loopback rejects an incorrect state and closes`() {
        OAuthLoopback(2000).use { listener ->
            val uri = URI(listener.redirectUri)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<String> { listener.receive("expected") }
                Socket(uri.host, uri.port).use { socket ->
                    socket.getOutputStream().write("GET /?code=code&state=wrong HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    assertTrue(
                        socket
                            .getInputStream()
                            .bufferedReader()
                            .readText()
                            .contains("400 Bad Request"),
                    )
                }
                val failure = assertFailsWith<java.util.concurrent.ExecutionException> { result.get(3, TimeUnit.SECONDS) }
                assertTrue(failure.cause is IllegalArgumentException)
                assertFailsWith<java.net.ConnectException> { Socket(uri.host, uri.port).close() }
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `token exchange sends no secret and bearer is used for revocation`() =
        runTest {
            val server = FakeIntervalsServer()
            server.on(HttpMethod.Post, "/api/oauth/token") {
                respondJson(
                    """{"token_type":"Bearer","access_token":"synthetic-token","scope":"ACTIVITY:READ","athlete":{"id":"i123","name":"Runner"}}""",
                )
            }
            val messages = mutableListOf<String>()
            IntervalsClient(server.engine, ApiCredentials(""), IntervalsClient.BASE_URL, {}, messages::add).use { client ->
                val token = client.exchangeOAuthCode("public-id", "synthetic-code", "synthetic-verifier")
                assertEquals("i123", token.athlete.id)
                assertEquals("synthetic-token", token.accessToken)
                assertFalse(token.toString().contains("synthetic-token"))
            }
            val exchange = server.requests.single()
            assertEquals("client_id=public-id&code=synthetic-code&code_verifier=synthetic-verifier", exchange.body)
            assertFalse(exchange.headers.containsKey(HttpHeaders.Authorization))
            assertTrue(messages.none { "synthetic" in it })
            server.onJson(HttpMethod.Delete, "/disconnect-app", body = "{}")
            val bearerClient = IntervalsClient(server.engine, ApiCredentials("synthetic-token", true), IntervalsClient.BASE_URL, {}, {})
            bearerClient.use { client ->
                client.revokeOAuth()
            }
            assertEquals("Bearer synthetic-token", server.requests.last().headers[HttpHeaders.Authorization])
        }

    @Test
    fun `invalid token response and revoke failures are reported without exposing response`() =
        runTest {
            val server = FakeIntervalsServer()
            server.onJson(HttpMethod.Post, "/api/oauth/token", body = """{"access_token":"synthetic-private-token"}""")
            IntervalsClient(server.engine, ApiCredentials(""), IntervalsClient.BASE_URL, {}, {}).use { client ->
                val error = assertFailsWith<IntervalsApiException> { client.exchangeOAuthCode("id", "code", "verifier") }
                assertFalse(error.message.orEmpty().contains("synthetic-private-token"))
            }
            server.onJson(HttpMethod.Delete, "/disconnect-app", HttpStatusCode.Forbidden, "{}")
            val bearerClient = IntervalsClient(server.engine, ApiCredentials("synthetic-token", true), IntervalsClient.BASE_URL, {}, {})
            bearerClient.use { client ->
                assertEquals(403, assertFailsWith<IntervalsApiException> { client.revokeOAuth() }.status)
            }
        }
}
