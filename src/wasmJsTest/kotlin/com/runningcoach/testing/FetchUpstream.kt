package com.runningcoach.testing

import com.runningcoach.data.IntervalsJson
import com.runningcoach.testing.upstream.API_PREFIX
import com.runningcoach.testing.upstream.FAKE_ORIGIN
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamResponse
import com.runningcoach.testing.upstream.UpstreamTransportFailure
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.js.Js
import io.ktor.client.fetch.RequestInit
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.promise
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.w3c.fetch.Response
import kotlin.js.Promise

private val StringMap = MapSerializer(String.serializer(), String.serializer())

/**
 * Response headers a cross-origin page can read without `Access-Control-Expose-Headers`. Which further headers
 * intervals.icu exposes (for example `Retry-After`) has not been verified, so none are by default.
 */
val CORS_SAFELISTED_RESPONSE_HEADERS =
    setOf("cache-control", "content-language", "content-length", "content-type", "expires", "last-modified", "pragma")

/**
 * Replaces `globalThis.fetch` with this fake while [block] runs, in Node and in Chrome. Requests to [FAKE_ORIGIN] are
 * handled by [FakeIntervalsUpstream.handle] on the caller's coroutine scope; requests to any other origin and scripted
 * transport failures reject with a `TypeError`, as a browser does for network and CORS failures, and the original
 * `fetch` is never called. As for a real cross-origin response, the caller sees only
 * [CORS_SAFELISTED_RESPONSE_HEADERS] plus [exposedHeaders]. The original `fetch` is always restored and unfinished fake
 * requests are cancelled.
 *
 * Under `runTest`, virtual time jumps ahead whenever the test waits on real browser work (fetch bodies, IndexedDB, Web
 * Locks), so a timeout or delay in the code under test can fire spuriously; use [runHarnessTest] for such tests.
 */
suspend fun <T> FakeIntervalsUpstream.serveFetch(
    exposedHeaders: Set<String> = emptySet(),
    block: suspend () -> T,
): T =
    coroutineScope {
        val scope = this
        val visible = (CORS_SAFELISTED_RESPONSE_HEADERS + exposedHeaders.map { it.lowercase() }).toList()
        val original =
            installFetch(
                FAKE_ORIGIN,
                IntervalsJson.encodeToString(ListSerializer(String.serializer()), visible),
            ) { method, path, query, headers, body ->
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

/**
 * Supplies the real browser engine with a captured fake fetch, never the global live fetch. The engine is created only
 * inside [serveFetch], after the origin-blocking fake is installed, and cannot fall back to the network.
 */
suspend fun <T> FakeIntervalsUpstream.serveFetchWithClientEngine(block: suspend (() -> HttpClientEngine) -> T): T =
    serveFetch {
        val fakeFetch = captureFetch()
        block { fakeFetchEngine(fakeFetch) }
    }

/**
 * For a mutant only: the browser engine on the captured fake fetch, sending a failed or unanswered PUT once more at
 * once, as an unsafe HTTP retry would. Call it inside [serveFetch].
 */
internal fun retryingPutEngine(): HttpClientEngine = fakeFetchEngine(retryingPuts(captureFetch()))

/** The browser engine on [fakeFetch], the one place a real engine is built. */
private fun fakeFetchEngine(fakeFetch: JsAny): HttpClientEngine = Js.create { fetch = { input, init -> callFetch(fakeFetch, input, init) } }

private fun captureFetch(): JsAny = js("globalThis.fetch")

/** [fetch], sending a PUT that failed or was not answered once more at once. */
private fun retryingPuts(fetch: JsAny): JsAny =
    js(
        """async (input, init) => {
            const put = init && String(init.method).toUpperCase() === 'PUT';
            try {
                const response = await fetch(input, init);
                return put && !response.ok ? await fetch(input, init) : response;
            } catch (e) {
                if (put) return await fetch(input, init);
                throw e;
            }
        }""",
    )

private fun callFetch(
    fetch: JsAny,
    input: String,
    init: RequestInit?,
): Promise<Response> = js("fetch(input, init)")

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
 * Calls the fake through the global `fetch`, as a browser client would, returning only the headers the browser lets
 * the page read; network failures surface as [UpstreamTransportFailure]. Only for use inside [serveFetch].
 */
suspend fun fetchUpstream(
    method: String,
    route: String,
    credential: FakeCredential,
    body: String? = null,
): UpstreamResponse {
    val result =
        IntervalsJson
            .parseToJsonElement(
                fetchText("$FAKE_ORIGIN$API_PREFIX$route", method, credential.authorization, body).await<JsString>().toString(),
            ).jsonObject
    result["network"]?.let { throw UpstreamTransportFailure(it.jsonPrimitive.content) }
    return UpstreamResponse(
        status = result.getValue("status").jsonPrimitive.int,
        body = result.getValue("body").jsonPrimitive.content,
        headers = IntervalsJson.decodeFromJsonElement(StringMap, result.getValue("headers")),
    )
}

private fun installFetch(
    origin: String,
    visibleHeaders: String,
    handler: (JsString, JsString, JsString, JsString, JsString) -> Promise<JsString>,
): JsAny? =
    js(
        """
        (() => {
            const original = globalThis.fetch;
            const visible = new Set(JSON.parse(visibleHeaders));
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
                const exposed = Object.fromEntries(Object.entries(result.headers).filter(([name]) => visible.has(name.toLowerCase())));
                return new Response(result.body === "" ? null : result.body, {status: result.status, headers: exposed});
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
        }).then(
            async response => JSON.stringify({
                status: response.status,
                body: await response.text(),
                headers: Object.fromEntries(response.headers.entries())
            }),
            error => JSON.stringify({network: error.name + ": " + error.message})
        )
        """,
    )
