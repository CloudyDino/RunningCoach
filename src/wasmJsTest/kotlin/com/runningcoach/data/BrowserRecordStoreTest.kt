package com.runningcoach.data

import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class BrowserRecordStoreTest {
    @Test
    fun explicitCreateAndReload() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val first = BrowserRecordStore(name)
                assertNull(first.load())
                assertTrue(first.create("synthetic safety record"))
                assertFalse(BrowserRecordStore(name).create("different record"))
                assertEquals("synthetic safety record", BrowserRecordStore(name).load()?.payload)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun competingTransactionsNeverOverwriteANewerRevision() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val first = BrowserRecordStore(name)
                val second = BrowserRecordStore(name)
                assertTrue(first.create("initial"))
                val before = requireNotNull(first.load())
                val a = async { first.replace(before.revision, "first") }
                val b = async { second.replace(before.revision, "second") }
                assertEquals(1, listOf(a.await(), b.await()).count { it })
                val after = requireNotNull(first.load())
                assertTrue(after.payload == "first" || after.payload == "second")
                assertFalse(second.replace(before.revision, "stale"))
                assertEquals(after, second.load())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun competingInitializationsHaveOnlyOneWinner() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val a = async { BrowserRecordStore(name).create("first") }
                val b = async { BrowserRecordStore(name).create("second") }
                assertEquals(1, listOf(a.await(), b.await()).count { it })
                assertTrue(BrowserRecordStore(name).load()?.payload in listOf("first", "second"))
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun storageFailureDoesNotReportSuccessOrReplaceExistingData() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserRecordStore(name)
                assertTrue(store.create("original"))
                val before = requireNotNull(store.load())
                val originalPut = injectQuotaFailure()
                try {
                    assertFails { store.replace(before.revision, "replacement") }
                } finally {
                    restorePut(originalPut)
                }
                assertEquals(before, store.load())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun malformedRecordFailsClosedWithoutBeingReplaced() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                writeMalformed(name).await()
                val store = BrowserRecordStore(name)
                assertFails { store.load() }
                assertFails { store.create("must not replace") }
                assertFails { store.replace("anything", "must not replace") }
            } finally {
                deleteDatabase(name).await()
            }
        }
}

private fun installIndexedDb(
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
            request.onblocked = () => reject(new Error("Database deletion blocked"));
        })
        """,
    )

private fun writeMalformed(name: String): Promise<JsAny?> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.open(name, 1);
            request.onupgradeneeded = () => request.result.createObjectStore("records");
            request.onerror = () => reject(request.error);
            request.onsuccess = () => {
                const db = request.result;
                const tx = db.transaction("records", "readwrite");
                tx.objectStore("records").put({version: 1, revision: "x", payload: 42}, "preferences");
                tx.oncomplete = () => { db.close(); resolve(null); };
                tx.onabort = () => { db.close(); reject(tx.error); };
            };
        })
        """,
    )

private fun injectQuotaFailure(): JsAny =
    js(
        """
        (() => {
            const original = globalThis.IDBObjectStore.prototype.put;
            globalThis.IDBObjectStore.prototype.put = () => { throw new DOMException("Quota exceeded", "QuotaExceededError"); };
            return original;
        })()
        """,
    )

private fun restorePut(original: JsAny): Unit = js("{ globalThis.IDBObjectStore.prototype.put = original; }")
