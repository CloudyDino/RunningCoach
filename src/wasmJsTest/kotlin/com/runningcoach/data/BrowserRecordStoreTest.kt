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
    private val preferences =
        AppPreferences(
            ownerAthleteId = "i1",
            plans =
                mapOf(
                    "700" to
                        PlanRecord(
                            folderId = 700,
                            ownerId = "i1",
                            athleteId = "i2",
                            method = "DANIELS",
                            movedEvents = mapOf(9L to MovedEventRecord(10L, "i2")),
                            movedWorkouts = mapOf(10L to "2026-02-01"),
                            acceptedDeviations = listOf(AcceptedDeviationRecord(10, "2026-02-01", "rule", null, "reason")),
                            deletedWorkouts = mapOf(11L to DeletedWorkoutRecord("2026-02-02", "i2", 12L, DeletionState.PENDING)),
                        ),
                ),
        )

    @Test
    fun preferencesRequireExplicitCreationAndRejectStaleUpdates() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val first = BrowserPreferencesStore(name)
                val second = BrowserPreferencesStore(name)
                assertNull(first.load("i1"))
                assertTrue(first.createAfterHistoryVerified(preferences))
                assertFalse(second.createAfterHistoryVerified(preferences))
                val snapshot = requireNotNull(first.load("i1"))
                assertEquals(preferences, snapshot.preferences)
                assertFails { second.load("another-owner") }
                assertFails { second.replace(snapshot, preferences.copy(ownerAthleteId = "another-owner")) }
                assertTrue(second.replace(snapshot, preferences.copy(coachedAthleteIds = listOf("i2"))))
                assertFalse(first.replace(snapshot, preferences))
                assertEquals(listOf("i2"), first.load("i1")?.preferences?.coachedAthleteIds)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun awayPeriodsReceiveStableIdsBeforeStorage() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val away = AwayPeriodRecord("2027-04-01", "2027-04-01")
                val initial = preferences.copy(athletes = mapOf("i2" to AthleteSettings(awayPeriods = listOf(away))))
                assertTrue(store.createAfterHistoryVerified(initial))
                val snapshot = requireNotNull(store.load("i1"))
                assertEquals(
                    away.stableId(0),
                    snapshot.preferences
                        .settings("i2")
                        .awayPeriods
                        .single()
                        .id,
                )
                assertEquals(snapshot, store.load("i1"))
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun malformedOrLossySafetyRecordsAreNeverLoaded() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val encoded = BrowserPreferencesCodec.encode(preferences)
                val moved = "\"movedEvents\":{\"9\":{\"workoutId\":10,\"athleteId\":\"i2\"}}"
                assertTrue(moved in encoded)
                val malformed = encoded.replace(moved, "\"movedEvents\":{\"9\":10}")
                val duplicate = encoded.replaceFirst("{", "{\"plans\":{},")
                val missing = encoded.replace(moved, "\"movedEvents\":{}").replace("\"movedEvents\":{},", "")
                val records = BrowserRecordStore(name)
                assertTrue(records.create(malformed))
                val store = BrowserPreferencesStore(name)
                assertFails { store.load("i1") }
                var revision = requireNotNull(records.load()).revision
                assertTrue(records.replace(revision, duplicate))
                assertFails { store.load("i1") }
                revision = requireNotNull(records.load()).revision
                assertTrue(records.replace(revision, missing))
                assertFails { store.load("i1") }
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun invalidPlanIdentityAndSafetyDatesAreRejectedBeforeWriting() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val plan = preferences.plans.getValue("700")
                assertFails { store.createAfterHistoryVerified(preferences.copy(plans = mapOf("701" to plan))) }
                assertFails { store.createAfterHistoryVerified(preferences.copy(plans = mapOf("700" to plan.copy(ownerId = "wrong")))) }
                assertFails {
                    store.createAfterHistoryVerified(
                        preferences.copy(
                            plans =
                                mapOf(
                                    "700" to plan.copy(movedWorkouts = mapOf(10L to "bad")),
                                ),
                        ),
                    )
                }
                assertFails {
                    store.createAfterHistoryVerified(
                        preferences.copy(
                            plans =
                                mapOf(
                                    "700" to
                                        plan.copy(
                                            deletedWorkouts = mapOf(11L to DeletedWorkoutRecord("2026-02-02", "i2", 12L, "bad")),
                                        ),
                                ),
                        ),
                    )
                }
                val deviation = AcceptedDeviationRecord(10, "2026-02-01", "rule", null, "reason", mapOf(10L to "bad"))
                val invalid = preferences.copy(plans = mapOf("700" to plan.copy(acceptedDeviations = listOf(deviation))))
                assertFails { store.createAfterHistoryVerified(invalid) }
                assertNull(store.load("i1"))
            } finally {
                deleteDatabase(name).await()
            }
        }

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
