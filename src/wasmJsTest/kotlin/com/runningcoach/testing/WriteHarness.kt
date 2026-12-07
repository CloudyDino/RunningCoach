package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.BrowserWriteGuard
import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.app.installFakeLocksIfNeeded
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IDBObjectStore
import com.runningcoach.data.indexedDB
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.SyntheticIntervals
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.js.Promise
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * One browsing context (tab) of the RunningCoach origin. Tabs of one [WriteHarness] share its IndexedDB database and
 * the origin's Web Locks, but each has its own in-tab [coordinator], [guard] and [store] instances, as separate tabs do.
 */
internal class HarnessTab(
    val name: String,
    val harness: WriteHarness,
) {
    val coordinator = WriteCoordinator()
    val guard = BrowserWriteGuard()
    private val guardedCoordinator = BrowserWriteCoordinator(harness.ownerId, coordinator, guard)
    val store = BrowserPreferencesStore(harness.databaseName)

    /** Holds this tab's per-athlete coordinator and then the same-origin locks for [athleteId] and the owner library. */
    suspend fun <T> guarded(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T = guardedCoordinator.runOrBusy(athleteId, busy, block)

    override fun toString() = "HarnessTab($name)"
}

/**
 * The browser side of a write-path test: a fresh, uniquely named IndexedDB database, the synthetic [upstream] served
 * through `fetch`, and fault switches for storage and locking. Create it with [withWriteHarness]. In Node it runs on
 * fake-indexeddb and an in-memory Web Locks stand-in; with `-PenableBrowserTests=true` it uses Chrome's real ones.
 */
internal class WriteHarness(
    val upstream: FakeIntervalsUpstream,
    val databaseName: String,
    val credential: FakeCredential,
    val engineFactory: () -> HttpClientEngine,
) {
    val ownerId: String get() = credential.ownerId

    /** True in Chrome, where [holdInOtherBrowsingContext] can use a genuinely separate document. */
    val isRealBrowser: Boolean get() = hasDocument()

    fun tab(name: String) = HarnessTab(name, this)

    /** Stores [preferences] as already-verified safety history, as an earlier session would have. */
    suspend fun seedPreferences(preferences: AppPreferences) {
        check(BrowserPreferencesStore(databaseName).createAfterHistoryVerified(preferences)) { "Preferences were already seeded" }
    }

    suspend fun storedPreferences(): AppPreferences? = BrowserPreferencesStore(databaseName).load(ownerId)?.preferences

    /** Overwrites the stored record with one the store must refuse to load. */
    suspend fun corruptStoredRecord() {
        writeMalformedRecord(databaseName).await<JsAny?>()
    }

    /** Every IndexedDB `put` throws `QuotaExceededError` while [block] runs, so no transaction can commit a change. */
    suspend fun <T> withQuotaExceeded(block: suspend () -> T): T {
        val restore = exceedQuota()
        try {
            return block()
        } finally {
            restore()
        }
    }

    /** Every IndexedDB `put` throws `QuotaExceededError` until the returned function is called, for faults mid-write. */
    fun exceedQuota(): () -> Unit {
        val original = failPuts()
        return { restorePuts(original) }
    }

    /** Opening any IndexedDB database throws `SecurityError` while [block] runs, as with blocked or disabled storage. */
    suspend fun <T> withStorageUnavailable(block: suspend () -> T): T {
        denyOpen()
        try {
            return block()
        } finally {
            allowOpen()
        }
    }

    /** `navigator.locks` is absent while [block] runs, as in a browser without Web Locks. */
    suspend fun <T> withoutWebLocks(block: suspend () -> T): T {
        val previous = hideLocks()
        try {
            return block()
        } finally {
            restoreLocks(previous)
        }
    }

    /**
     * Acquires [resource]'s write lock from a separate same-origin document (an iframe), which keeps it until released;
     * null outside a real browser. Use [BrowserWriteResources] to name the resource.
     */
    suspend fun holdInOtherBrowsingContext(resource: String): OtherContextLock? {
        if (!isRealBrowser) return null
        return OtherContextLock(holdLockInFrame("$LOCK_PREFIX$resource").await())
    }

    class OtherContextLock internal constructor(
        private val handle: JsAny,
    ) {
        /** Releases the lock and waits until the other document has let it go. */
        suspend fun release() {
            releaseFrameLock(handle).await<JsAny?>()
        }
    }
}

/**
 * Runs [block] against a fresh [WriteHarness] with `fetch` served by [upstream], then restores `fetch` and deletes the
 * harness's database. Installs fake IndexedDB and Web Locks only where the runtime lacks them (Node).
 */
internal suspend fun <T> withWriteHarness(
    upstream: FakeIntervalsUpstream = SyntheticIntervals.upstream(),
    credential: FakeCredential = SyntheticIntervals.apiKeyCredential,
    block: suspend WriteHarness.() -> T,
): T {
    installIndexedDbIfNeeded(indexedDB, IDBObjectStore)
    installFakeLocksIfNeeded()
    val databaseName = "runningcoach-harness-${Uuid.random()}"
    // Synthetic ids are fixed, so a lock leaked by an earlier test would turn later writes BUSY.
    // Locks are released asynchronously, so allow a few macrotasks before calling one leaked.
    val resources =
        (
            upstream.state.athletes.keys
                .map(BrowserWriteResources::athlete) +
                upstream.state.credentials.map { BrowserWriteResources.ownerLibrary(it.ownerId) }
        ).distinct()
    var leaked = resources
    eventually {
        leaked = resources.filterNot { lockIsFree("$LOCK_PREFIX$it").await<JsBoolean>().toBoolean() }
        leaked.isEmpty()
    }
    check(leaked.isEmpty()) { "Write locks leaked by an earlier test are still held: $leaked" }
    return upstream.serveFetchWithClientEngine { engineFactory ->
        val harness = WriteHarness(upstream, databaseName, credential, engineFactory)
        try {
            harness.block()
        } finally {
            deleteDatabase(databaseName).await<JsAny?>()
        }
    }
}

/**
 * `runTest` for code that waits on real browser work. The body runs on [Dispatchers.Default], so `delay` and
 * `withTimeout` in the code under test use real time instead of virtual time, which would otherwise jump ahead while the
 * test waits on IndexedDB, Web Locks or fetch and fire timeouts spuriously.
 */
fun runHarnessTest(
    timeout: Duration = 2.minutes,
    block: suspend CoroutineScope.() -> Unit,
) = runTest(timeout = timeout) { withContext(Dispatchers.Default) { block() } }

/** Waits up to [turns] macrotasks for [condition], for browser work (lock release, IndexedDB) that settles asynchronously. */
internal suspend fun eventually(
    turns: Int = 100,
    condition: suspend () -> Boolean,
): Boolean {
    repeat(turns) {
        if (condition()) return true
        nextMacrotask().await<JsAny?>()
    }
    return condition()
}

/** Must match the lock-name prefix of [BrowserWriteGuard]. */
private const val LOCK_PREFIX = "RunningCoach:"

private fun lockIsFree(name: String): Promise<JsBoolean> = js("navigator.locks.request(name, {ifAvailable: true}, lock => !!lock)")

private fun hasDocument(): Boolean = js("typeof document !== 'undefined'")

private fun nextMacrotask(): Promise<JsAny?> = js("new Promise(resolve => setTimeout(() => resolve(null), 0))")

private fun installIndexedDbIfNeeded(
    fake: JsAny,
    fakeStore: JsAny,
): Unit =
    js(
        """
        {
            if (!globalThis.indexedDB) {
                globalThis.indexedDB = fake;
                globalThis.IDBObjectStore = fakeStore;
            }
        }
        """,
    )

private fun deleteDatabase(name: String): Promise<JsAny?> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.deleteDatabase(name);
            request.onsuccess = () => resolve(null);
            request.onerror = () => reject(request.error);
            request.onblocked = () => reject(new Error("Harness database deletion blocked"));
        })
        """,
    )

private fun writeMalformedRecord(name: String): Promise<JsAny?> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.open(name, 1);
            request.onupgradeneeded = () => request.result.createObjectStore("records");
            request.onerror = () => reject(request.error);
            request.onsuccess = () => {
                const db = request.result;
                const tx = db.transaction("records", "readwrite");
                tx.objectStore("records").put({version: 1, revision: "corrupt", payload: 42}, "preferences");
                tx.oncomplete = () => { db.close(); resolve(null); };
                tx.onabort = () => { db.close(); reject(tx.error); };
            };
        })
        """,
    )

private fun failPuts(): JsAny =
    js(
        """
        (() => {
            const original = globalThis.IDBObjectStore.prototype.put;
            globalThis.IDBObjectStore.prototype.put = () => { throw new DOMException("Synthetic quota exceeded", "QuotaExceededError"); };
            return original;
        })()
        """,
    )

private fun restorePuts(original: JsAny): Unit = js("{ globalThis.IDBObjectStore.prototype.put = original; }")

private fun denyOpen(): Unit =
    js(
        """
        {
            Object.defineProperty(indexedDB, "open", {
                configurable: true,
                value: () => { throw new DOMException("Synthetic storage denied", "SecurityError"); }
            });
        }
        """,
    )

private fun allowOpen(): Unit = js("{ delete indexedDB.open; }")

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

private fun holdLockInFrame(name: String): Promise<JsAny> =
    js(
        """
        new Promise((resolve, reject) => {
            const frame = document.createElement("iframe");
            document.body.appendChild(frame);
            let release;
            const released = new Promise(r => { release = r; });
            const done = frame.contentWindow.navigator.locks.request(name, {ifAvailable: true}, lock => {
                if (!lock) {
                    reject(new Error("Another context already holds " + name));
                    return null;
                }
                resolve({release: () => { release(); return done; }});
                return released;
            }).finally(() => frame.remove());
        })
        """,
    )

private fun releaseFrameLock(handle: JsAny): Promise<JsAny?> = js("handle.release()")
