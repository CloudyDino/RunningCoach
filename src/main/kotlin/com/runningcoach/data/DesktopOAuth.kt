package com.runningcoach.data

import com.runningcoach.oauth.OAUTH_SCOPES
import com.runningcoach.oauth.authorizationCode
import java.awt.Desktop
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Public identifier of the registered intervals.icu application. */
const val OAUTH_CLIENT_ID = "2225"

internal fun randomOAuthValue(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal fun pkceChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
    )

internal fun oauthEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

internal fun authorizationUrl(
    clientId: String,
    redirect: String,
    state: String,
    challenge: String,
): URI {
    val values =
        mapOf(
            "client_id" to clientId,
            "redirect_uri" to redirect,
            "scope" to OAUTH_SCOPES,
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        )
    return URI("https://intervals.icu/oauth/authorize?" + values.entries.joinToString("&") { "${it.key}=${oauthEncode(it.value)}" })
}

/** A single-use IPv4 loopback callback. The socket is closed on success, error or timeout. */
internal class OAuthLoopback(
    timeoutMillis: Int = 120_000,
) : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = timeoutMillis }
    val redirectUri = "http://127.0.0.1:${listener.localPort}/"

    fun receive(expectedState: String): String =
        try {
            listener.accept().use { socket ->
                socket.soTimeout = listener.soTimeout
                val input = socket.getInputStream()
                val deadline = System.nanoTime() + listener.soTimeout.toLong() * 1_000_000
                var total = 0

                fun line(): String {
                    val text = StringBuilder()
                    while (true) {
                        val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                        if (remainingMillis <= 0) throw SocketTimeoutException()
                        socket.soTimeout = remainingMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                        val next = input.read()
                        require(next >= 0 && ++total <= 16_384) { "Invalid sign-in response. Try again." }
                        if (next == '\n'.code) return text.toString()
                        if (next != '\r'.code) text.append(next.toChar())
                    }
                }
                val parts = line().split(' ')
                require(parts.size == 3 && parts[0] == "GET" && parts[1].startsWith("/?")) {
                    "Invalid sign-in response. Try again."
                }
                while (line().isNotEmpty()) Unit
                val parameters =
                    parts[1].substringAfter('?').split('&').groupBy(
                        { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) },
                        { URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8) },
                    )
                val code =
                    try {
                        authorizationCode(parameters, expectedState)
                    } catch (e: IllegalArgumentException) {
                        respond(socket.getOutputStream(), false)
                        throw e
                    }
                respond(socket.getOutputStream(), true)
                code
            }
        } catch (e: SocketTimeoutException) {
            throw IllegalStateException("Sign-in timed out. If the app is pending approval, use an API key until it is approved.", e)
        } finally {
            close()
        }

    override fun close() = listener.close()

    private fun respond(
        output: java.io.OutputStream,
        success: Boolean,
    ) {
        val text = if (success) "Sign-in received. You can close this tab." else "Sign-in failed. Return to RunningCoach."
        val body = "<!doctype html><title>RunningCoach</title><p>$text</p>".toByteArray(Charsets.UTF_8)
        output.write(
            (
                "HTTP/1.1 ${if (success) "200 OK" else "400 Bad Request"}\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                    "Cache-Control: no-store\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\n\r\n"
            ).toByteArray(),
        )
        output.write(body)
        output.flush()
    }
}

internal fun openOAuthBrowser(uri: URI) {
    check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        "Could not open a browser for sign-in."
    }
    Desktop.getDesktop().browse(uri)
}

class OAuthAuthorization(
    val code: String,
    val verifier: String,
) {
    override fun toString(): String = "OAuthAuthorization(***)"
}

internal fun authorizeDesktopOAuth(clientId: String): OAuthAuthorization {
    val verifier = randomOAuthValue()
    val state = randomOAuthValue()
    return OAuthLoopback().use { listener ->
        openOAuthBrowser(authorizationUrl(clientId, listener.redirectUri, state, pkceChallenge(verifier)))
        OAuthAuthorization(listener.receive(state), verifier)
    }
}
