package com.runningcoach.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.promise
import kotlin.js.Promise

/** Resource names used by every same-origin write, including preference imports. */
internal object BrowserWriteResources {
    fun ownerLibrary(ownerId: String): String {
        require(ownerId.isNotBlank())
        return "owner-library:$ownerId"
    }

    fun athlete(athleteId: String): String {
        require(athleteId.isNotBlank())
        return "athlete:$athleteId"
    }
}

/** Serializes one athlete in this tab and guards the athlete and owner's library across same-origin tabs. */
internal class BrowserWriteCoordinator(
    private val ownerId: String,
    private val coordinator: WriteCoordinator = WriteCoordinator(),
    private val guard: BrowserWriteGuard = BrowserWriteGuard(),
) : WriteAccess by coordinator {
    init {
        require(ownerId.isNotBlank())
    }

    override suspend fun <T> runOrBusy(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T =
        coordinator.runOrBusy(athleteId, busy) {
            guard.runOrBusy(
                setOf(BrowserWriteResources.athlete(athleteId), BrowserWriteResources.ownerLibrary(ownerId)),
                busy,
                block,
            )
        }
}

/**
 * Same-origin non-waiting locks. Callers must also re-read and validate the reviewed state under the guard, persist
 * write progress, and reconcile uncertain remote outcomes; locks cannot protect against external writers.
 */
internal class BrowserWriteGuard {
    suspend fun <T> runOrBusy(
        resources: Set<String>,
        busy: T,
        block: suspend () -> T,
    ): T {
        require(resources.isNotEmpty() && resources.none { it.isBlank() })
        return acquire(resources.sorted(), 0, busy, block)
    }

    private suspend fun <T> acquire(
        resources: List<String>,
        index: Int,
        busy: T,
        block: suspend () -> T,
    ): T {
        if (index == resources.size) return block()
        return coroutineScope {
            val results = mutableListOf<Result<T>>()
            val request =
                requestLock("RunningCoach:${resources[index]}") {
                    promise {
                        try {
                            results.add(Result.success(acquire(resources, index + 1, busy, block)))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            results.add(Result.failure(e))
                        }
                        null
                    }
                }
            if (stringValue(request.await()) == "busy") busy else results.single().getOrThrow()
        }
    }
}

private fun stringValue(value: JsString): String = js("value")

private fun requestLock(
    name: String,
    run: () -> Promise<JsAny?>,
): Promise<JsString> =
    js(
        """
        (() => {
            if (!globalThis.navigator || !navigator.locks) {
                return Promise.reject(new Error("Cross-tab write locking is unavailable"));
            }
            return navigator.locks.request(name, {mode: "exclusive", ifAvailable: true}, lock => {
                if (!lock) return "busy";
                return run().then(() => "finished");
            });
        })()
        """,
    )
