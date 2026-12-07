package com.runningcoach.testing.upstream

import com.runningcoach.data.IntervalsJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.delay as coroutineDelay

/**
 * Ready-made [UpstreamBehavior]s for [FakeIntervalsUpstream.script]. Behaviours that call `proceed()` let the stateful
 * fake handle the request (so a write lands); the others answer without touching state.
 */
object Faults {
    fun status(
        status: Int,
        body: String = FakeIntervalsUpstream.error(status).body,
        headers: Map<String, String> = UpstreamResponse.JSON_HEADERS,
    ) = UpstreamBehavior { UpstreamResponse(status, body, headers) }

    fun unauthorized() = status(401)

    fun forbidden() = status(403)

    fun notFound() = status(404)

    fun rateLimited(retryAfterSeconds: Int = 2) =
        status(
            429,
            headers =
                UpstreamResponse.JSON_HEADERS + ("Retry-After" to "$retryAfterSeconds"),
        )

    fun serverError(status: Int = 503) = status(status)

    /** A Cloudflare edge error page: HTML, not JSON. */
    fun cloudflare(status: Int = 522) =
        status(
            status,
            "<html><body>synthetic cloudflare $status</body></html>",
            mapOf(
                "Content-Type" to "text/html",
                "Server" to "cloudflare",
            ),
        )

    /** The request never reached the server: no state change. */
    fun transportFailure(message: String = "synthetic connection reset") = UpstreamBehavior { throw UpstreamTransportFailure(message) }

    /** Delays by [millis] (virtual time under `runTest`), then proceeds. */
    fun delay(millis: Long) =
        UpstreamBehavior {
            coroutineDelay(millis)
            proceed()
        }

    /** Never answers; the caller's timeout or cancellation must end the request. */
    fun hang() = UpstreamBehavior { awaitCancellation() }

    /** Completes [entered] when the request arrives and waits for [release] before proceeding: a controllable interleaving. */
    fun pause(
        entered: CompletableDeferred<Unit>,
        release: Deferred<*>,
    ) = UpstreamBehavior {
        entered.complete(Unit)
        release.await()
        proceed()
    }

    /** The write lands, then the response is lost to [status]: the client sees a failure for a change that happened. */
    fun landThenFail(status: Int = 503) =
        UpstreamBehavior {
            proceed()
            FakeIntervalsUpstream.error(status)
        }

    /** The write lands, then a Cloudflare edge error page (HTML) replaces the response, as with a 524 origin timeout. */
    fun landThenCloudflare(status: Int = 524) =
        UpstreamBehavior {
            proceed()
            UpstreamResponse(status, "<html><body>synthetic cloudflare $status</body></html>", mapOf("Content-Type" to "text/html"))
        }

    /** The write lands, then the connection drops before the response arrives. */
    fun landThenDisconnect(message: String = "synthetic disconnect after commit") =
        UpstreamBehavior {
            proceed()
            throw UpstreamTransportFailure(message)
        }

    /** A 2xx whose body cannot be parsed; with [land] the change happened anyway. */
    fun unreadableBody(land: Boolean = true) =
        UpstreamBehavior {
            val response = if (land) proceed() else UpstreamResponse(200)
            response.copy(status = 200, body = "<synthetic unreadable body>")
        }

    /** Answers as if the write succeeded but keeps nothing: read-back finds the old state. Other changes are kept. */
    fun dropWrite() = UpstreamBehavior { proceedWithoutCommitting() }

    /** Another writer changes state just before this request is handled, for example between a review read and a write. */
    fun externalEditBefore(change: (UpstreamState) -> UpstreamState) =
        UpstreamBehavior {
            upstream.edit(change)
            proceed()
        }

    /** Another writer (or server normalisation) changes state right after this request: read-back will not match. */
    fun externalEditAfter(change: (UpstreamState) -> UpstreamState) =
        UpstreamBehavior {
            val response = proceed()
            upstream.edit(change)
            response
        }

    /** Rewrites a successful JSON response without touching stored state: the response disagrees with read-back. */
    fun rewriteJson(transform: (JsonElement) -> JsonElement) =
        UpstreamBehavior {
            val response = proceed()
            if (!response.isSuccess || response.body.isEmpty()) {
                response
            } else {
                val element = IntervalsJson.parseToJsonElement(response.body)
                response.copy(body = IntervalsJson.encodeToString(JsonElement.serializer(), transform(element)))
            }
        }
}
