package com.runningcoach.testing

import com.runningcoach.data.IntervalsJson
import com.runningcoach.testing.upstream.API_PREFIX
import com.runningcoach.testing.upstream.FAKE_ORIGIN
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamResponse
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.promise
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.js.Promise

private val StringMap = MapSerializer(String.serializer(), String.serializer())
private const val NETWORK_FAILURE = "network"

/**
 * Replaces `globalThis.fetch` with this fake while [block] runs, in Node and in Chrome. Requests to [FAKE_ORIGIN] are
 * handled by [FakeIntervalsUpstream.handle] on the caller's coroutine scope (so `runTest` virtual time drives scripted
 * delays); requests to any other origin and scripted transport failures reject with a `TypeError`, as a browser does
 * for network and CORS failures. The original `fetch` is always restored and unfinished fake requests are cancelled.
 */
suspend fun <T> FakeIntervalsUpstream.serveFetch(block: suspend () -> T): T =
    coroutineScope {
        val scope = this
        val original =
            installFetch(FAKE_ORIGIN) { method, path, query, headers, body ->
                scope.promise {
                    respond(
                        method.toString(),
                        path.toString(),
                        query.toString(),
                        headers.toString(),
                        body.toString(),
                    ).toJsString()
                }
            }
        try {
            block()
        } finally {
            restoreFetch(original)
            currentCoroutineContext().job.children.forEach { it.cancel() }
        }
    }

private suspend fun FakeIntervalsUpstream.respond(
    method: String,
    path: String,
    query: String,
    headers: String,
    body: String,
): String {
    val request =
        UpstreamRequest(
            method = method,
            path = path,
            query = IntervalsJson.decodeFromString(StringMap, query),
            headers = IntervalsJson.decodeFromString(StringMap, headers),
            body = body,
        )
    val result =
        try {
            val response = handle(request)
            buildJsonObject {
                put("status", response.status)
                put("body", response.body)
                put("headers", IntervalsJson.encodeToJsonElement(StringMap, response.headers))
            }
        } catch (e: UpstreamTransportFailure) {
            buildJsonObject { put("transport", JsonPrimitive(e.message)) }
        }
    return result.toString()
}

/**
 * Calls the fake through the global `fetch`, as a browser client would; network failures surface as
 * [UpstreamTransportFailure]. Only for use inside [serveFetch].
 */
suspend fun fetchUpstream(
    method: String,
    route: String,
    credential: FakeCredential,
    body: String? = null,
): UpstreamResponse {
    val text = fetchText("$FAKE_ORIGIN$API_PREFIX$route", method, credential.authorization, body).await<JsString>().toString()
    val (status, rest) = text.substringBefore("\n") to text.substringAfter("\n")
    if (status == NETWORK_FAILURE) throw UpstreamTransportFailure(rest)
    return UpstreamResponse(status.toInt(), rest)
}

private fun installFetch(
    origin: String,
    handler: (JsString, JsString, JsString, JsString, JsString) -> Promise<JsString>,
): JsAny? =
    js(
        """
        (() => {
            const original = globalThis.fetch;
            globalThis.fetch = async (input, init) => {
                const request = new Request(input, init);
                const url = new URL(request.url);
                if (url.origin !== origin) throw new TypeError("Fake upstream refuses " + url.origin);
                const headers = {};
                request.headers.forEach((value, name) => { headers[name] = value; });
                const query = {};
                url.searchParams.forEach((value, name) => { query[name] = value; });
                const body = request.method === "GET" || request.method === "HEAD" ? "" : await request.text();
                const result = JSON.parse(await handler(request.method, url.pathname, JSON.stringify(query), JSON.stringify(headers), body));
                if (result.transport !== undefined) throw new TypeError("Failed to fetch: " + result.transport);
                return new Response(result.body === "" ? null : result.body, {status: result.status, headers: result.headers});
            };
            return original === undefined ? null : original;
        })()
        """,
    )

private fun restoreFetch(original: JsAny?): Unit = js("{ globalThis.fetch = original === null ? undefined : original; }")

private fun fetchText(
    url: String,
    method: String,
    authorization: String,
    body: String?,
): Promise<JsString> =
    js(
        """
        fetch(url, {
            method,
            headers: body === null ? {Authorization: authorization} : {Authorization: authorization, "Content-Type": "application/json"},
            body: body === null ? undefined : body
        }).then(async response => response.status + "\n" + await response.text(), error => "network\n" + error.name + ": " + error.message)
        """,
    )
