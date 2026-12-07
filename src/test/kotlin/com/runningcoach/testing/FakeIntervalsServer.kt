package com.runningcoach.testing

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic API key used by every test client; it is not a real intervals.icu key. */
const val TEST_API_KEY = "synthetic-test-key-7f3a"

/**
 * This request's body as text. A fake's handler reads its own request's body, never `requests.last()`: a background
 * refresh on a real IO dispatcher can record its request in between, and the last one recorded is then that read.
 */
suspend fun HttpRequestData.bodyText(): String = String(body.toByteArray())

/** A request seen by [FakeIntervalsServer]; [path] is relative to [IntervalsClient.BASE_URL]. */
data class RecordedRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val body: String,
    val headers: Map<String, String>,
)

private typealias Handler = suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData

/**
 * A `MockEngine` router standing in for intervals.icu. Registering the same method and path regex again queues
 * another handler: successive calls consume the queue and its last handler answers every later call.
 * Unmatched requests get 404 `{}`.
 */
class FakeIntervalsServer(
    dispatcher: CoroutineDispatcher? = null,
) {
    private class Route(
        val method: HttpMethod,
        val pathRegex: String,
    ) {
        val regex = Regex(pathRegex)
        val handlers = ArrayDeque<Handler>()

        fun next(): Handler = if (handlers.size > 1) handlers.removeFirst() else handlers.first()
    }

    private val routes = mutableListOf<Route>()
    private val recorded = mutableListOf<RecordedRequest>()
    private val basePath = Url(IntervalsClient.BASE_URL).encodedPath

    private val answering = AtomicInteger()

    val requests: List<RecordedRequest> get() = synchronized(this) { recorded.toList() }

    /** Requests received and not yet answered. */
    val inFlight: Int get() = answering.get()

    val engine =
        MockEngine(
            MockEngineConfig().apply {
                if (dispatcher != null) this.dispatcher = dispatcher
                addHandler { request ->
                    answering.incrementAndGet()
                    try {
                        val path = request.url.encodedPath.removePrefix(basePath)
                        val body = String(request.body.toByteArray())
                        val handler =
                            synchronized(this@FakeIntervalsServer) {
                                recorded += request.toRecorded(path, body)
                                routes.firstOrNull { it.method == request.method && it.regex.matches(path) }?.next()
                            }
                        handler?.invoke(this, request) ?: respondJson("{}", HttpStatusCode.NotFound)
                    } finally {
                        answering.decrementAndGet()
                    }
                }
            },
        )

    fun on(
        method: HttpMethod,
        pathRegex: String,
        handler: Handler,
    ) {
        synchronized(this) {
            val route =
                routes.firstOrNull { it.method == method && it.pathRegex == pathRegex }
                    ?: Route(method, pathRegex).also { routes += it }
            route.handlers.addLast(handler)
        }
    }

    fun onJson(
        method: HttpMethod,
        pathRegex: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        body: String,
    ) = on(method, pathRegex) { respondJson(body, status) }

    /** Every request that is not a GET, i.e. every request that could change intervals.icu state. */
    fun writes(): List<RecordedRequest> = requests.filter { it.method != HttpMethod.Get.value }

    private fun HttpRequestData.toRecorded(
        path: String,
        body: String,
    ) = RecordedRequest(
        method = method.value,
        path = path,
        query = url.parameters.entries().associate { (name, values) -> name to values.joinToString(",") },
        body = body,
        headers = headers.entries().associate { (name, values) -> name to values.joinToString(",") },
    )
}

private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

/** Responds with [body] as `application/json`, for custom [FakeIntervalsServer.on] handlers. */
fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData = respond(body, status, JSON_HEADERS)

/** Builds a client on [server]'s engine; retry waits are appended to [delays] instead of being slept. */
fun testClient(
    server: FakeIntervalsServer,
    apiKey: String = TEST_API_KEY,
    logger: (String) -> Unit = {},
    delays: MutableList<Long> = mutableListOf(),
): IntervalsClient = IntervalsClient(server.engine, ApiCredentials(apiKey), IntervalsClient.BASE_URL, { delays += it }, logger)
