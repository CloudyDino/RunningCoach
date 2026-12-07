package com.runningcoach.testing

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.upstream.FAKE_ORIGIN
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import java.io.IOException

/**
 * A `MockEngine` serving [FakeIntervalsUpstream]: requests to any origin but the fake's fail as transport errors, and
 * a scripted transport failure surfaces as the `IOException` the client already handles.
 */
fun FakeIntervalsUpstream.mockEngine(): MockEngine =
    MockEngine { request ->
        val origin = Url(FAKE_ORIGIN)
        if (request.url.protocol != origin.protocol || request.url.host != origin.host) {
            throw IOException("Fake upstream refuses ${request.url.host}")
        }
        val upstreamRequest =
            UpstreamRequest(
                method = request.method.value,
                path = request.url.encodedPath,
                query =
                    request.url.parameters
                        .entries()
                        .associate { (name, values) -> name to values.joinToString(",") },
                // Ktor keeps the body's content type and length on the body, not in the request headers.
                headers =
                    request.headers.entries().associate { (name, values) -> name to values.joinToString(",") } +
                        listOfNotNull(
                            request.body.contentType?.let { HttpHeaders.ContentType to it.toString() },
                            request.body.contentLength?.let { HttpHeaders.ContentLength to it.toString() },
                        ),
                body = String(request.body.toByteArray()),
            )
        val response =
            try {
                handle(upstreamRequest)
            } catch (e: UpstreamTransportFailure) {
                throw IOException(e.message, e)
            }
        respond(
            response.body,
            HttpStatusCode.fromValue(response.status),
            headersOf(*response.headers.map { (name, value) -> name to listOf(value) }.toTypedArray()),
        )
    }

/** The production client on [mockEngine]; retry waits are appended to [delays] instead of being slept. */
fun FakeIntervalsUpstream.client(
    credential: FakeCredential,
    delays: MutableList<Long> = mutableListOf(),
    logger: (String) -> Unit = {},
): IntervalsClient =
    IntervalsClient(mockEngine(), ApiCredentials(credential.secret, credential.oauth), IntervalsClient.BASE_URL, { delays += it }, logger)
