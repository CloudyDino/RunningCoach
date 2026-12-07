package com.runningcoach.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class BrowserWriteGuardTest {
    @Test
    fun browserCoordinatorProvidesTheSameGateAndLifecycleAsDesktop() =
        runTest {
            installFakeLocksIfNeeded()
            val owner = Uuid.random().toString()
            val writes: WriteAccess = BrowserWriteCoordinator(owner)
            BrowserWriteGuard().runOrBusy(setOf(BrowserWriteResources.ownerLibrary(owner)), Unit) {
                var ran = false
                assertEquals(
                    "busy",
                    writes.runOrBusy("athlete", "busy") {
                        ran = true
                        "written"
                    },
                )
                assertFalse(ran)
            }
            assertEquals("written", writes.runOrBusy("athlete", "busy") { "written" })
            assertTrue(writes.close())
            assertEquals("busy", writes.runOrBusy("athlete", "busy") { "written" })
            writes.reopen()
            assertEquals("written", writes.runOrBusy("athlete", "busy") { "written" })
        }

    @Test
    fun conflictingResourcesAreBusyAndIndependentAthletesCanProceed() =
        runTest {
            installFakeLocksIfNeeded()
            val prefix = Uuid.random().toString()
            val athlete = "$prefix:athlete"
            val owner = "$prefix:owner"
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first =
                async {
                    BrowserWriteGuard().runOrBusy(setOf(owner, athlete), "busy") {
                        entered.complete(Unit)
                        release.await()
                        "finished"
                    }
                }
            entered.await()
            var ran = false
            assertEquals(
                "busy",
                BrowserWriteGuard().runOrBusy(setOf(owner), "busy") {
                    ran = true
                    "wrong"
                },
            )
            assertFalse(ran)
            assertEquals("independent", BrowserWriteGuard().runOrBusy(setOf("$prefix:other"), "busy") { "independent" })
            release.complete(Unit)
            assertEquals("finished", first.await())
            assertEquals("free", BrowserWriteGuard().runOrBusy(setOf(owner, athlete), "busy") { "free" })
        }

    @Test
    fun cancellationReleasesEveryHeldLock() =
        runTest {
            installFakeLocksIfNeeded()
            val prefix = Uuid.random().toString()
            val resources = setOf("$prefix:athlete", "$prefix:owner")
            val entered = CompletableDeferred<Unit>()
            val first =
                launch {
                    BrowserWriteGuard().runOrBusy(resources, Unit) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()
            first.cancelAndJoin()
            var recovered = false
            repeat(100) {
                if (!recovered) {
                    recovered = BrowserWriteGuard().runOrBusy(resources, false) { true }
                    if (!recovered) nextTurn().await()
                }
            }
            assertTrue(recovered)
        }

    @Test
    fun missingWebLocksFailClosed() =
        runTest {
            installFakeLocksIfNeeded()
            val previous = hideLocks()
            try {
                var ran = false
                assertFails { BrowserWriteGuard().runOrBusy(setOf("athlete"), Unit) { ran = true } }
                assertFalse(ran)
            } finally {
                restoreLocks(previous)
            }
        }

    @Test
    fun anotherBrowsingContextCannotAcquireAHeldLock() =
        runTest {
            if (!hasDocument()) return@runTest
            val resource = "athlete:${Uuid.random()}"
            val guard = BrowserWriteGuard()
            guard.runOrBusy(setOf(resource), Unit) {
                assertFalse(booleanValue(tryInIframe("RunningCoach:$resource").await()))
            }
            assertTrue(booleanValue(tryInIframe("RunningCoach:$resource").await()))
        }

    @Test
    fun anotherTabCannotAcquireAHeldLock() =
        runTest {
            if (!hasDocument()) return@runTest
            val resource = "athlete:${Uuid.random()}"
            val otherTab = openTestTab()
            try {
                val guard = BrowserWriteGuard()
                guard.runOrBusy(setOf(resource), Unit) {
                    assertFalse(booleanValue(tryInTab(otherTab, "RunningCoach:$resource").await()))
                }
                assertTrue(booleanValue(tryInTab(otherTab, "RunningCoach:$resource").await()))
            } finally {
                closeTestTab(otherTab)
            }
        }

    @Test
    fun blockFailureReleasesTheLock() =
        runTest {
            installFakeLocksIfNeeded()
            val resource = "athlete:${Uuid.random()}"
            val guard = BrowserWriteGuard()
            assertFails { guard.runOrBusy(setOf(resource), Unit) { error("synthetic failure") } }
            assertTrue(guard.runOrBusy(setOf(resource), false) { true })
        }
}

private fun hasDocument(): Boolean = js("typeof document !== 'undefined'")

private fun booleanValue(value: JsBoolean): Boolean = js("value")

private fun openTestTab(): JsAny =
    js(
        """
        (() => {
            const tab = window.open("about:blank", "_blank");
            if (!tab) throw new Error("Could not open a second tab for the Web Locks test");
            return tab;
        })()
        """,
    )

private fun tryInTab(
    tab: JsAny,
    name: String,
): Promise<JsBoolean> = js("tab.navigator.locks.request(name, {ifAvailable: true}, lock => !!lock)")

private fun closeTestTab(tab: JsAny): Unit = js("tab.close()")

private fun tryInIframe(name: String): Promise<JsBoolean> =
    js(
        """
        (() => {
            const frame = document.createElement("iframe");
            document.body.appendChild(frame);
            return frame.contentWindow.navigator.locks.request(name, {ifAvailable: true}, lock => !!lock)
                .finally(() => frame.remove());
        })()
        """,
    )

internal fun installFakeLocksIfNeeded(): Unit =
    js(
        """
        {
            if (!globalThis.navigator) globalThis.navigator = {};
            if (!navigator.locks) {
                const held = new Set();
                navigator.locks = {
                    request(name, options, callback) {
                        if (held.has(name)) return Promise.resolve(callback(null));
                        held.add(name);
                        return Promise.resolve().then(() => callback({name})).finally(() => held.delete(name));
                    }
                };
            }
        }
        """,
    )

private fun nextTurn(): Promise<JsAny?> = js("new Promise(resolve => setTimeout(() => resolve(null), 0))")

private fun hideLocks(): JsAny? =
    js(
        """
        (() => {
            const own = Object.getOwnPropertyDescriptor(navigator, "locks");
            Object.defineProperty(navigator, "locks", {value: undefined, configurable: true});
            return own || null;
        })()
        """,
    )

private fun restoreLocks(previous: JsAny?): Unit =
    js(
        """
        {
            if (previous === null) delete navigator.locks;
            else Object.defineProperty(navigator, "locks", previous);
        }
        """,
    )
