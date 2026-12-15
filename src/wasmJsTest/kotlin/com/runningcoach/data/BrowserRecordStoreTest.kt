package com.runningcoach.data

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.BrowserWriteGuard
import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.app.PendingPlanWorkout
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanWriteRecoveryException
import com.runningcoach.app.WriteReservations
import com.runningcoach.app.beginRetried
import com.runningcoach.app.expandRetried
import com.runningcoach.app.finishRetried
import com.runningcoach.app.installFakeLocksIfNeeded
import com.runningcoach.domain.MethodId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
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
    fun historyStartKeepsOldCanonicalRecordsReadableAndStaysLocal() {
        val old = BrowserPreferencesCodec.encode(preferences)
        assertFalse(old.contains("browserHistoryStartedOn"))
        assertEquals(preferences, BrowserPreferencesCodec.decode(old, "i1"))
        val record = preferences.plans.getValue("700").copy(browserHistoryStartedOn = "2026-02-01")
        val withStart = preferences.copy(plans = mapOf("700" to record))
        assertEquals(withStart, BrowserPreferencesCodec.decode(BrowserPreferencesCodec.encode(withStart), "i1"))
        val invalid = withStart.copy(plans = mapOf("700" to record.copy(browserHistoryStartedOn = "2026-02-30")))
        assertFailsWith<IllegalArgumentException> { BrowserPreferencesCodec.encode(invalid) }
    }

    @Test
    fun scopedReadsAndUpdatesRespectPendingResources() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                val access = BrowserPreferencesAccess(store, "i1")
                val pending =
                    BrowserScopedWriteIntent(
                        "pending",
                        "synthetic",
                        listOf(
                            PreferenceResources.athlete("i2"),
                            WriteReservations.libraryWorkout("i1", 700, 10),
                        ),
                        "synthetic",
                    )
                assertTrue(store.createAfterHistoryVerified(preferences))
                assertTrue(records.beginScoped(requireNotNull(records.load()).revision, pending))
                val unrelated = setOf(PreferenceResources.athlete("i3"), WriteReservations.plan("i1", 701))
                assertEquals(preferences, access.loadScoped(unrelated))
                assertFailsWith<PreferencesAccessException> { access.loadScoped(setOf(PreferenceResources.athlete("i2"))) }
                assertFailsWith<PreferencesAccessException> { access.loadScoped(setOf(WriteReservations.plan("i1", 700))) }
                assertFailsWith<PreferencesAccessException> { access.load() }
                val stale = requireNotNull(records.load())
                assertFalse(
                    records.replaceIndependent(
                        stale.revision,
                        stale.payload,
                        setOf(WriteReservations.libraryFolder("i1", 700)),
                    ),
                )
                val updated =
                    access.updateScoped(unrelated) {
                        it.withAthlete("i3") { settings -> settings.copy(volumeCeilingMeters = 5000.0) }
                    }
                assertEquals(5000.0, updated.settings("i3").volumeCeilingMeters)
                assertEquals(listOf(pending.encode()), requireNotNull(records.load()).scoped)
                assertFalse(records.replaceIndependent(stale.revision, stale.payload, unrelated))
                assertFailsWith<PreferencesAccessException> {
                    access.updateScoped(unrelated) { it.withAthlete("i2") { settings -> settings.copy(volumeCeilingMeters = 4000.0) } }
                }
                assertFailsWith<PreferencesAccessException> {
                    access.updateScoped(setOf(WriteReservations.libraryFolder("i1", 700))) { it }
                }
                assertTrue(records.finishScoped(requireNotNull(records.load()).revision, pending))
                assertEquals(updated, access.load())
                val revision = requireNotNull(records.load()).revision
                assertTrue(records.beginPending(revision, "legacy"))
                assertFailsWith<PreferencesAccessException> { access.loadScoped(unrelated) }
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun scopedReservationConflictsAreCheckedAtomicallyInIndexedDb() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val journal = BrowserWriteJournal(name, "i1")
                assertTrue(store.createAfterHistoryVerified(preferences))

                fun intent(
                    id: String,
                    resource: String,
                ) = BrowserScopedWriteIntent(id, "synthetic", listOf(resource), "synthetic")

                val event = intent("event", WriteReservations.linkedCalendarEvent("i2", 9, "i1", 700, 10))
                val sameEvent = intent("same-event", WriteReservations.calendarEvent("i2", 9))
                val sameWorkout = intent("workout", WriteReservations.libraryWorkout("i1", 700, 10))
                val otherWorkout = intent("other", WriteReservations.libraryWorkout("i1", 700, 11))
                val plan = intent("plan", WriteReservations.plan("i1", 700))
                assertTrue(journal.begin(event))
                assertFalse(journal.begin(sameEvent))
                assertFalse(journal.begin(sameWorkout))
                assertTrue(journal.begin(otherWorkout))
                assertFalse(journal.begin(plan))
                assertTrue(journal.finish(event))
                assertFalse(journal.begin(plan))
                assertTrue(journal.finish(otherWorkout))
                assertTrue(journal.begin(plan))
                assertTrue(journal.finish(plan))
                val oldSpan = intent("old-span", """availability-target:["i2","2027-01-01","2027-01-03"]""")
                val overlap = intent("overlap", WriteReservations.availabilitySpan("i2", LocalDate(2027, 1, 3), LocalDate(2027, 1, 5)))
                val separate = intent("separate", WriteReservations.availabilitySpan("i2", LocalDate(2027, 1, 4), LocalDate(2027, 1, 5)))
                assertTrue(journal.begin(oldSpan))
                assertFalse(journal.begin(overlap))
                assertTrue(journal.begin(separate))
                assertTrue(journal.finish(oldSpan))
                assertTrue(journal.finish(separate))
                assertFailsWith<BrowserStorageException> { journal.begin(intent("invalid", "library-folder:not-json")) }
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun scopedReservationExpansionIsAtomicAndNeverDropsResources() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                val journal = BrowserWriteJournal(name, "i1")
                assertTrue(store.createAfterHistoryVerified(preferences))
                val workout = WriteReservations.libraryWorkout("i1", 700, 10)
                val event = WriteReservations.calendarEvent("i2", 9)
                val first = BrowserScopedWriteIntent("one", "accept", listOf(workout), "before")
                val expanded = first.copy(resources = listOf(workout, event), details = "after")
                val other = BrowserScopedWriteIntent("two", "event", listOf(event), "pending")
                assertTrue(journal.begin(first))
                val staleRevision = requireNotNull(records.load()).revision
                assertTrue(journal.begin(other))
                assertFalse(records.expandScoped(staleRevision, first, expanded))
                assertFalse(journal.expand(first, expanded))
                assertEquals(setOf(first, other), journal.pending().toSet())
                assertTrue(journal.finish(other))
                assertFailsWith<IllegalArgumentException> { journal.expand(first, first.copy(resources = listOf(event))) }
                assertFailsWith<IllegalArgumentException> { journal.expand(first, expanded.copy(id = "changed")) }
                assertTrue(journal.expand(first, expanded))
                assertEquals(listOf(expanded), BrowserWriteJournal(name, "i1").pending())
                assertFalse(journal.finish(first))
                assertTrue(journal.finish(expanded))
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun recoveredReservationCanExpandAfterRestartAndRemainsRecoverable() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                assertTrue(BrowserPreferencesStore(name).createAfterHistoryVerified(preferences))
                val workout = WriteReservations.libraryWorkout("i1", 700, 10)
                val event = WriteReservations.calendarEvent("i2", 9)
                val initial = BrowserScopedWriteIntent("one", "accept", listOf(workout), "before")
                assertTrue(BrowserWriteJournal(name, "i1").begin(initial))

                val recovered = BrowserWriteJournal(name, "i1").pending().single()
                val expanded = recovered.copy(resources = recovered.resources + event, details = "after")
                assertTrue(BrowserWriteJournal(name, "i1").expand(recovered, expanded))

                val afterRestart = BrowserWriteJournal(name, "i1")
                val pending = afterRestart.pending().single()
                assertEquals(expanded, pending)
                assertFalse(afterRestart.begin(BrowserScopedWriteIntent("other", "event", listOf(event), "pending")))
                assertFalse(afterRestart.begin(BrowserScopedWriteIntent("other", "workout", listOf(workout), "pending")))
                assertTrue(afterRestart.finish(pending))
                assertTrue(afterRestart.pending().isEmpty())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun preferencesAccessRefusesMissingHistoryAndPreservesExistingRecords() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val access: PreferencesAccess = BrowserPreferencesAccess(store, "i1")
                assertFails { access.load() }
                assertFails { access.update { it } }
                assertNull(store.load("i1"))
                assertTrue(store.createAfterHistoryVerified(preferences))
                val updated = access.update { it.copy(display = DisplayPrefs(theme = "DARK")) }
                assertEquals(preferences.plans, updated.plans)
                assertEquals(updated, access.load())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun preferencesAccessReportsInvalidHistoryAndUncertainStorageFailures() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val access = BrowserPreferencesAccess(store, "i1")
                assertTrue(store.createAfterHistoryVerified(preferences))
                val originalPut = injectQuotaFailure()
                try {
                    val failure =
                        assertFailsWith<PreferencesAccessException> {
                            access.update { it.copy(display = DisplayPrefs(theme = "DARK")) }
                        }
                    assertTrue("check the result before retrying" in failure.message.orEmpty())
                } finally {
                    restorePut(originalPut)
                }
                assertEquals(preferences, access.load())
                val records = BrowserRecordStore(name)
                val revision = requireNotNull(records.load()).revision
                assertTrue(records.replace(revision, """{"unknown":true}"""))
                val invalid = assertFailsWith<PreferencesAccessException> { access.load() }
                assertTrue("invalid" in invalid.message.orEmpty())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun preferencesAccessPropagatesCancellationWhileStorageIsPending() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val originalOpen = hangDatabaseOpen()
            try {
                val access = BrowserPreferencesAccess(BrowserPreferencesStore("runningcoach-test-${Uuid.random()}"), "i1")
                val load = async(start = CoroutineStart.UNDISPATCHED) { access.load() }
                load.cancel()
                assertFailsWith<CancellationException> { load.await() }
            } finally {
                restoreDatabaseOpen(originalOpen)
            }
        }

    @Test
    fun pendingWriteSurvivesReloadAndBlocksUpdatesUntilExplicitlyReconciled() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                assertTrue(store.createAfterHistoryVerified(preferences))
                val original = requireNotNull(records.load())
                val intent = """{"operation":"synthetic","id":"write-1"}"""
                assertFalse(records.beginPending("stale", intent))
                assertTrue(records.beginPending(original.revision, intent))

                val afterReload = requireNotNull(BrowserRecordStore(name).load())
                assertEquals(intent, afterReload.pending)
                assertEquals(original.payload, afterReload.payload)
                assertFalse(records.replace(afterReload.revision, original.payload))
                assertFalse(records.beginPending(afterReload.revision, """{"id":"write-2"}"""))
                assertFalse(records.finishPending(original.revision, intent))
                assertFalse(records.finishPending(afterReload.revision, "wrong intent"))
                val changed = preferences.copy(display = DisplayPrefs(theme = "DARK"))
                val changedPayload = BrowserPreferencesCodec.encode(changed)
                assertFalse(records.replacePending(afterReload.revision, changedPayload, "wrong intent"))
                assertTrue(records.replacePending(afterReload.revision, changedPayload, intent))
                val afterUpdate = requireNotNull(BrowserRecordStore(name).load())
                assertEquals(intent, afterUpdate.pending)
                assertFalse(records.finishPending(afterReload.revision, intent))
                val access = BrowserPreferencesAccess(BrowserPreferencesStore(name), "i1")
                val failure = assertFailsWith<PreferencesAccessException> { access.load() }
                assertTrue("reconciled" in failure.message.orEmpty())
                assertFailsWith<PreferencesAccessException> { access.update { it } }

                assertTrue(records.finishPending(afterUpdate.revision, intent))
                assertNull(requireNotNull(records.load()).pending)
                assertEquals(changed, access.load())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun onlyTheActivePendingIntentCanUpdateSafetyHistory() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                val access = BrowserPreferencesAccess(store, "i1")
                assertTrue(store.createAfterHistoryVerified(preferences))
                val original = requireNotNull(records.load())
                assertTrue(records.beginPending(original.revision, "active intent"))
                withContext(BrowserPendingWriteContext("different intent")) {
                    assertFailsWith<PreferencesAccessException> { access.load() }
                    assertFailsWith<PreferencesAccessException> { access.update { it } }
                }
                val changed = preferences.copy(display = DisplayPrefs(theme = "DARK"))
                withContext(BrowserPendingWriteContext("active intent")) {
                    assertEquals(preferences, access.load())
                    assertEquals(changed, access.update { changed })
                }
                assertFailsWith<PreferencesAccessException> { access.load() }
                val pending = requireNotNull(records.load())
                assertEquals("active intent", pending.pending)
                assertTrue(records.finishPending(pending.revision, "active intent"))
                assertEquals(changed, access.load())
                withContext(BrowserPendingWriteContext("active intent")) {
                    assertFailsWith<PreferencesAccessException> { access.load() }
                }
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun scopedPendingWritesBlockConflictsButAllowUnrelatedPreferenceUpdates() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                val access = BrowserPreferencesAccess(store, "i1")
                val first =
                    BrowserScopedWriteIntent(
                        id = "first",
                        operation = "create-event",
                        resources = listOf("event:i2:11", BrowserPreferenceResources.plan("700")),
                        details = "synthetic event",
                    )
                val conflicting =
                    BrowserScopedWriteIntent(
                        id = "second",
                        operation = "move-event",
                        resources = listOf("event:i2:11", BrowserPreferenceResources.athlete("i2")),
                        details = "synthetic move",
                    )
                val unrelated =
                    BrowserScopedWriteIntent(
                        id = "third",
                        operation = "update-athlete",
                        resources = listOf("athlete:i3", BrowserPreferenceResources.athlete("i3")),
                        details = "synthetic update",
                    )
                assertTrue(store.createAfterHistoryVerified(preferences))
                val initial = requireNotNull(records.load())
                assertTrue(records.beginScoped(initial.revision, first))
                val firstPending = requireNotNull(BrowserRecordStore(name).load())
                assertEquals(listOf(first.encode()), firstPending.scoped)
                assertFalse(records.beginScoped(firstPending.revision, conflicting))
                assertFalse(records.beginScoped(initial.revision, unrelated))
                assertTrue(records.beginScoped(firstPending.revision, unrelated))

                withContext(BrowserPendingWriteContext(unrelated)) {
                    val updated = access.update { it.withAthlete("i3") { s -> s.copy(volumeCeilingMeters = 5000.0) } }
                    assertEquals(5000.0, updated.settings("i3").volumeCeilingMeters)
                    assertFailsWith<PreferencesAccessException> {
                        access.update { it.copy(plans = emptyMap()) }
                    }
                    assertFailsWith<PreferencesAccessException> {
                        access.update { it.copy(coachedAthleteIds = listOf("i3")) }
                    }
                }
                val afterUpdate = requireNotNull(BrowserRecordStore(name).load())
                assertEquals(listOf(first.encode(), unrelated.encode()), afterUpdate.scoped)
                assertFalse(records.finishScoped(afterUpdate.revision, first.copy(details = "changed")))
                assertTrue(records.finishScoped(afterUpdate.revision, unrelated))
                val afterFinish = requireNotNull(records.load())
                assertEquals(listOf(first.encode()), afterFinish.scoped)
                assertFalse(records.beginScoped(afterFinish.revision, conflicting))
                assertFailsWith<PreferencesAccessException> { access.load() }
                assertTrue(records.finishScoped(afterFinish.revision, first))
                assertEquals(5000.0, access.load().settings("i3").volumeCeilingMeters)
                assertEquals(preferences.plans, access.load().plans)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun scopedReservationsUseCasAndGlobalLegacyMarkersRemainExclusive() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val records = BrowserRecordStore(name)
                val first = BrowserScopedWriteIntent("a", "create", listOf("event:i2:11"), "first")
                val second = BrowserScopedWriteIntent("b", "create", listOf("event:i2:12"), "second")
                val global = BrowserScopedWriteIntent("global", "import", listOf("*"), "import")
                assertTrue(store.createAfterHistoryVerified(preferences))
                val initial = requireNotNull(records.load())
                val one = async { BrowserRecordStore(name).beginScoped(initial.revision, first) }
                val two = async { BrowserRecordStore(name).beginScoped(initial.revision, second) }
                assertEquals(1, listOf(one.await(), two.await()).count { it })
                val pending = requireNotNull(records.load())
                assertFalse(records.beginScoped(pending.revision, global))
                assertFalse(records.beginPending(pending.revision, "old marker"))
                assertFalse(records.replace(pending.revision, initial.payload))
                val active = if (first.encode() in pending.scoped) first else second
                assertTrue(records.finishScoped(pending.revision, active))
                val clear = requireNotNull(records.load())
                assertTrue(records.beginPending(clear.revision, "old marker"))
                val legacy = requireNotNull(records.load())
                assertFalse(records.beginScoped(legacy.revision, first))
                assertTrue(records.finishPending(legacy.revision, "old marker"))
                assertEquals(preferences, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun journalRecoversExactIntentsAndRejectsUntrustedHistory() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val journal = BrowserWriteJournal(name, "i1")
                val intent = BrowserScopedWriteIntent("write-1", "create-event", listOf("event:i2:11"), "synthetic")
                assertFailsWith<BrowserPendingWriteException> { journal.begin(intent) }
                assertTrue(store.createAfterHistoryVerified(preferences))
                assertTrue(journal.begin(intent))
                val reloaded = BrowserWriteJournal(name, "i1")
                assertEquals(listOf(intent), reloaded.pending())
                assertFalse(reloaded.begin(intent.copy(id = "write-2")))
                assertFails { BrowserWriteJournal(name, "wrong-owner").pending() }
                assertFalse(reloaded.finish(intent.copy(details = "not the same intent")))
                assertTrue(reloaded.finish(intent))
                assertTrue(reloaded.pending().isEmpty())
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun competingTabsCannotBeginTwoWritesFromTheSameRevision() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val records = BrowserRecordStore(name)
                assertTrue(BrowserPreferencesStore(name).createAfterHistoryVerified(preferences))
                val revision = requireNotNull(records.load()).revision
                val first = async { BrowserRecordStore(name).beginPending(revision, "first") }
                val second = async { BrowserRecordStore(name).beginPending(revision, "second") }
                assertEquals(1, listOf(first.await(), second.await()).count { it })
                assertTrue(requireNotNull(records.load()).pending in setOf("first", "second"))
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun malformedPendingMarkerCannotBeReadOrReplaced() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                writeMalformedPending(name, BrowserPreferencesCodec.encode(preferences)).await<JsAny?>()
                val access = BrowserPreferencesAccess(BrowserPreferencesStore(name), "i1")
                assertFailsWith<PreferencesAccessException> { access.load() }
                assertFailsWith<PreferencesAccessException> { access.update { it } }
                assertFailsWith<BrowserStorageException> { BrowserRecordStore(name).finishPending("x", "synthetic") }
            } finally {
                deleteDatabase(name).await()
            }
        }

    /** [preferences] with a generated plan's stored basis, as written now. */
    private val withBasis =
        preferences.copy(
            plans =
                preferences.plans.mapValues { (_, plan) -> plan.copy(basis = ProgressionBasisRecord(16000.0, recentLongestRun = 6000.0)) },
        )

    /** [text] as the encoder before 2026-12-15 wrote it: its basis holding established volume and recent injury. */
    private fun retired(text: String): String {
        val written = "\"basis\":{\"currentVolume\":16000.0,"
        assertTrue(written in text, text)
        return text.replace(written, "$written\"establishedVolume\":20000.0,\"recentInjury\":false,")
    }

    @Test
    fun preferencesWrittenWithRetiredBasisFieldsLoadAndAreRewrittenWithoutThem() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val canonical = BrowserPreferencesCodec.encode(withBasis)
                val legacy = retired(canonical)
                assertFails { BrowserPreferencesCodec.decode(legacy.replace("16000.0", "16000"), "i1") }
                assertFails { BrowserPreferencesCodec.decode(legacy.replace(",\"recentInjury\":false", ",\"recentInjury\":false "), "i1") }
                val records = BrowserRecordStore(name)
                assertTrue(records.create(legacy))
                val store = BrowserPreferencesStore(name)
                val snapshot = requireNotNull(store.load("i1"))
                assertEquals(withBasis, snapshot.preferences)
                assertTrue(store.replace(snapshot, snapshot.preferences))
                assertEquals(canonical, requireNotNull(records.load()).payload)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun aBackupWrittenWithRetiredBasisFieldsImports() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val backup = BrowserPreferencesBackup(store)
                val file =
                    retired(backup.export(BrowserPreferencesStore.Snapshot("source", withBasis), Instant.parse("2026-12-01T12:34:56Z")))
                assertFails { backup.review(file.replace("16000.0", "16000"), "i1", setOf("i1", "i2")) }
                val ready = backup.review(file, "i1", setOf("i1", "i2")) as BrowserPreferencesBackup.Review.Ready
                assertEquals(BrowserPreferencesBackup.Import.Result.IMPORTED, importer(backup).importAfterConfirmation(ready))
                assertEquals(withBasis, store.load("i1")?.preferences)
                assertEquals(BrowserPreferencesCodec.encode(withBasis), requireNotNull(BrowserRecordStore(name).load()).payload)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun aPlanWriteSavedWithRetiredBasisFieldsIsReadAndSavedAgainWithoutThem() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                assertTrue(BrowserPreferencesStore(name).createAfterHistoryVerified(preferences))
                val journal = BrowserWriteJournal(name, "i1")
                val recovery = BrowserPlanWriteRecovery(journal)
                val draft =
                    PendingPlanWrite(
                        id = "draft",
                        athleteId = "i2",
                        ownerId = "i1",
                        folderName = "Synthetic plan",
                        folderStart = LocalDate(2026, 12, 21),
                        startDate = LocalDate(2026, 12, 21),
                        apply = false,
                        method = MethodId.DANIELS,
                        workouts = listOf(PendingPlanWorkout(0, "Easy", "- 3mi easy")),
                        record = withBasis.plans.getValue("700").copy(folderId = 0, movedEvents = emptyMap(), deletedWorkouts = emptyMap()),
                    )
                val saved = requireNotNull(recovery.begin(draft))
                val records = BrowserRecordStore(name)
                val stored = Json.decodeFromString(BrowserScopedWriteIntent.serializer(), requireNotNull(records.load()).scoped.single())
                val legacy = stored.copy(details = retired(stored.details))
                assertTrue(records.expandScoped(requireNotNull(records.load()).revision, stored, legacy))
                val broken = legacy.copy(details = legacy.details.replace("16000.0", "16000"))
                assertTrue(records.expandScoped(requireNotNull(records.load()).revision, legacy, broken))
                assertFailsWith<PlanWriteRecoveryException> { BrowserPlanWriteRecovery(BrowserWriteJournal(name, "i1")).pending() }
                assertTrue(records.expandScoped(requireNotNull(records.load()).revision, broken, legacy))

                assertEquals(listOf(saved), BrowserPlanWriteRecovery(BrowserWriteJournal(name, "i1")).pending())
                assertEquals(listOf(stored.encode()), requireNotNull(records.load()).scoped)
                assertTrue(recovery.finish(saved))
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun backupRestoresEmptyBrowserAfterReviewAndRejectsUnauthorizedAthletes() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val backup = BrowserPreferencesBackup(store)
                val exportedAt = Instant.parse("2026-12-01T12:34:56Z")
                val file = backup.export(BrowserPreferencesStore.Snapshot("source", preferences), exportedAt)
                assertFalse(file.contains("apiKey"))
                assertFalse(file.contains("accessToken"))
                assertFails { backup.review(file, "wrong", setOf("wrong", "i2")) }
                assertFails { backup.review(file, "i1", setOf("i1")) }
                assertFails { backup.review(file.replaceFirst("{", "{\"apiKey\":\"synthetic\","), "i1", setOf("i1", "i2")) }
                assertFails { backup.review(file.replace("\"version\":1", "\"version\":2"), "i1", setOf("i1", "i2")) }
                assertFails { backup.review(file.replace(exportedAt.toString(), "not-a-time"), "i1", setOf("i1", "i2")) }
                val moved = "\"movedEvents\":{\"9\":{\"workoutId\":10,\"athleteId\":\"i2\"}}"
                assertTrue(moved in file)
                assertFails { backup.review(file.replace(moved, "\"movedEvents\":{\"9\":10}"), "i1", setOf("i1", "i2")) }
                assertFails { backup.review(file.replaceFirst("{", "{\"version\":1,"), "i1", setOf("i1", "i2")) }
                val ready = backup.review(file, "i1", setOf("i1", "i2")) as BrowserPreferencesBackup.Review.Ready
                assertEquals(exportedAt, ready.exportedAt)
                assertEquals(listOf("700"), ready.planIds)
                assertEquals(listOf("i2"), ready.athleteIds)
                assertNull(store.load("i1"))
                assertEquals(BrowserPreferencesBackup.Import.Result.IMPORTED, importer(backup).importAfterConfirmation(ready))
                assertEquals(preferences, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun backupAddsDisjointRecordsWithoutReplacingExistingSettings() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val existing = preferences.copy(display = DisplayPrefs(theme = "DARK"))
                assertTrue(store.createAfterHistoryVerified(existing))
                val otherPlan = preferences.plans.getValue("700").copy(folderId = 701, athleteId = "i3")
                val imported =
                    preferences.copy(
                        plans = preferences.plans + ("701" to otherPlan),
                        athletes = mapOf("i3" to AthleteSettings()),
                        display = DisplayPrefs(theme = "LIGHT"),
                    )
                val backup = BrowserPreferencesBackup(store)
                val file = backup.export(BrowserPreferencesStore.Snapshot("source", imported), Instant.parse("2026-12-01T12:00:00Z"))
                val review = backup.review(file, "i1", setOf("i1", "i2", "i3")) as BrowserPreferencesBackup.Review.Ready
                assertEquals(BrowserPreferencesBackup.Import.Result.IMPORTED, importer(backup).importAfterConfirmation(review))
                val result = requireNotNull(store.load("i1")).preferences
                assertEquals(existing.plans + ("701" to otherPlan), result.plans)
                assertEquals(imported.athletes, result.athletes)
                assertEquals(existing.display, result.display)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun conflictingRecordsRejectTheWholeBackupAndReportEveryConflict() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val existing = preferences.copy(athletes = mapOf("i2" to AthleteSettings()))
                assertTrue(store.createAfterHistoryVerified(existing))
                val alteredPlan = existing.plans.getValue("700").copy(movedWorkouts = mapOf(10L to "2026-03-01"))
                val backupPrefs =
                    existing.copy(
                        plans = mapOf("700" to alteredPlan, "701" to alteredPlan.copy(folderId = 701)),
                        athletes = mapOf("i2" to AthleteSettings(rejectedFingerprints = setOf("changed")), "i3" to AthleteSettings()),
                    )
                val backup = BrowserPreferencesBackup(store)
                val file = backup.export(BrowserPreferencesStore.Snapshot("source", backupPrefs), Instant.parse("2026-12-01T12:00:00Z"))
                val review = backup.review(file, "i1", setOf("i1", "i2", "i3")) as BrowserPreferencesBackup.Review.Conflict
                assertEquals(listOf("700"), review.planIds)
                assertEquals(listOf("i2"), review.athleteIds)
                assertEquals(existing, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun backupReviewCannotOverwriteAConcurrentUpdate() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val backup = BrowserPreferencesBackup(store)
                val file = backup.export(BrowserPreferencesStore.Snapshot("source", preferences), Instant.parse("2026-12-01T12:00:00Z"))
                val reviewedEmpty = backup.review(file, "i1", setOf("i1", "i2")) as BrowserPreferencesBackup.Review.Ready
                assertTrue(store.createAfterHistoryVerified(preferences))
                assertEquals(BrowserPreferencesBackup.Import.Result.STALE, importer(backup).importAfterConfirmation(reviewedEmpty))
                val reviewedExisting = backup.review(file, "i1", setOf("i1", "i2")) as BrowserPreferencesBackup.Review.Ready
                val current = requireNotNull(store.load("i1"))
                val updated = preferences.copy(display = DisplayPrefs(theme = "DARK"))
                assertTrue(store.replace(current, updated))
                assertEquals(BrowserPreferencesBackup.Import.Result.STALE, importer(backup).importAfterConfirmation(reviewedExisting))
                assertEquals(updated, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun confirmedImportLocksResourcesAndRechecksAuthorizationAndRevision() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            installFakeLocksIfNeeded()
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val backup = BrowserPreferencesBackup(store)
                val guard = BrowserWriteGuard()
                var access = BrowserAuthorization("i1", setOf("i1", "i2"))
                var authorizationReads = 0
                val importer =
                    BrowserPreferencesBackup.Import(backup, guard) {
                        authorizationReads++
                        access
                    }
                val file = backup.export(BrowserPreferencesStore.Snapshot("source", preferences), Instant.parse("2026-12-01T12:00:00Z"))
                val review = importer.review(file, "i1") as BrowserPreferencesBackup.Review.Ready
                guard.runOrBusy(setOf(BrowserWriteResources.ownerLibrary("i1")), Unit) {
                    assertEquals(BrowserPreferencesBackup.Import.Result.BUSY, importer.importAfterConfirmation(review))
                }
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val otherWrite =
                    async {
                        guard.runOrBusy(setOf(BrowserWriteResources.athlete("i2")), Unit) {
                            entered.complete(Unit)
                            release.await()
                        }
                    }
                entered.await()
                assertEquals(BrowserPreferencesBackup.Import.Result.BUSY, importer.importAfterConfirmation(review))
                assertEquals(1, authorizationReads)
                assertNull(store.load("i1"))
                release.complete(Unit)
                otherWrite.await()

                access = BrowserAuthorization("i1", setOf("i1"))
                assertFails { importer.importAfterConfirmation(review) }
                assertNull(store.load("i1"))
                access = BrowserAuthorization("different", setOf("i1", "i2"))
                assertFails { importer.importAfterConfirmation(review) }
                assertNull(store.load("i1"))
                access = BrowserAuthorization("i1", setOf("i1", "i2"))
                assertTrue(store.createAfterHistoryVerified(preferences))
                assertEquals(BrowserPreferencesBackup.Import.Result.STALE, importer.importAfterConfirmation(review))
                val current = importer.review(file, "i1") as BrowserPreferencesBackup.Review.Ready
                assertEquals(BrowserPreferencesBackup.Import.Result.IMPORTED, importer.importAfterConfirmation(current))
                assertEquals(preferences, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

    @Test
    fun failedBackupImportDoesNotPartiallyWrite() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                assertTrue(store.createAfterHistoryVerified(preferences))
                val imported =
                    preferences.copy(
                        plans =
                            preferences.plans + ("701" to preferences.plans.getValue("700").copy(folderId = 701)),
                    )
                val backup = BrowserPreferencesBackup(store)
                val file =
                    backup.export(
                        BrowserPreferencesStore.Snapshot("source", imported),
                        Instant.parse("2026-12-01T12:00:00Z"),
                    )
                val review = backup.review(file, "i1", setOf("i1", "i2")) as BrowserPreferencesBackup.Review.Ready
                val originalPut = injectQuotaFailure()
                try {
                    assertFails { importer(backup).importAfterConfirmation(review) }
                } finally {
                    restorePut(originalPut)
                }
                assertEquals(preferences, store.load("i1")?.preferences)
            } finally {
                deleteDatabase(name).await()
            }
        }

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
    fun invalidSafetyHistoryDatesAreRejectedOnCreationAndLoad() =
        runTest {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                val store = BrowserPreferencesStore(name)
                val plan = preferences.plans.getValue("700")
                val invalidPlans =
                    listOf(
                        plan.copy(raceDate = "not-a-date"),
                        plan.copy(requestedStartDate = "2026-02-30"),
                        plan.copy(builtOn = "bad"),
                        plan.copy(stretches = listOf(StretchRecord("2026-02-02", "2026-02-01", "UNAVAILABLE"))),
                        plan.copy(runCaps = mapOf("bad" to 10.0)),
                        plan.copy(realignedLayoff = DateRangeRecord("2026-02-02", "2026-02-01")),
                        plan.copy(goalBeforeLayoff = GoalBeforeLayoffRecord("2026-02-02", 100, "2026-02-01")),
                    )
                invalidPlans.forEach { invalid ->
                    assertFails { store.createAfterHistoryVerified(preferences.copy(plans = mapOf("700" to invalid))) }
                }
                val invalidSettings =
                    listOf(
                        AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("2026-02-02", "2026-02-01"))),
                        AthleteSettings(manualRaceResults = listOf(ManualRaceRecord("bad", 5000.0, 1200.0))),
                        AthleteSettings(injuryReports = listOf(InjuryReportRecord("2026-02-01", "", "bad"))),
                    )
                invalidSettings.forEach { invalid ->
                    assertFails { store.createAfterHistoryVerified(preferences.copy(athletes = mapOf("i2" to invalid))) }
                }
                assertNull(store.load("i1"))

                val valid =
                    preferences.copy(
                        athletes =
                            mapOf(
                                "i2" to
                                    AthleteSettings(
                                        awayPeriods =
                                            listOf(
                                                AwayPeriodRecord(
                                                    "2026-02-01",
                                                    "2026-02-02",
                                                ),
                                            ),
                                    ),
                            ),
                    )
                val payload = BrowserPreferencesCodec.encode(valid).replace("\"first\":\"2026-02-01\"", "\"first\":\"2026-02-03\"")
                assertTrue(BrowserRecordStore(name).create(payload))
                assertFails { store.load("i1") }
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

    @Test
    fun aScopedUpdateIsAppliedAgainOverARunOfUnrelatedSaves() =
        interleaved { name ->
            var saves = 0
            val records = InterleavedRecords(name, times = 5) { saveName(name, "i3", "Other ${++saves}") }
            val access = BrowserPreferencesAccess(BrowserPreferencesStore(name, records), "i1")
            val saved = access.updateScoped(setOf(PreferenceResources.athlete("i2"))) { it.withName("i2", "Mine") }
            assertEquals(6, records.writes, "Five lost writes, then the one applied to the fresh record")
            val stored = requireNotNull(BrowserPreferencesStore(name).load("i1")).preferences
            assertEquals(mapOf("i2" to "Mine", "i3" to "Other 5"), stored.athleteNames)
            assertEquals(stored, saved)
        }

    @Test
    fun aScopedUpdateIsRefusedWhenItsOwnPartitionMovedOnAndKeepsTheOtherWritersValue() =
        interleaved { name ->
            val records = InterleavedRecords(name) { saveName(name, "i2", "Other") }
            val access = BrowserPreferencesAccess(BrowserPreferencesStore(name, records), "i1")
            assertFailsWith<PreferencesAccessException> {
                access.updateScoped(setOf(PreferenceResources.athlete("i2"))) { it.withName("i2", "Mine") }
            }
            assertEquals(1, records.writes)
            assertEquals(mapOf("i2" to "Other"), requireNotNull(BrowserPreferencesStore(name).load("i1")).preferences.athleteNames)
        }

    @Test
    fun aScopedUpdateIsRefusedWhenAConflictingReservationBeganBeforeItsWrite() =
        interleaved { name ->
            val other = BrowserScopedWriteIntent("other", "synthetic", listOf(PreferenceResources.athlete("i2")), "other")
            val records =
                InterleavedRecords(name) {
                    val plain = BrowserRecordStore(name)
                    assertTrue(plain.beginScoped(requireNotNull(plain.load()).revision, other))
                }
            val access = BrowserPreferencesAccess(BrowserPreferencesStore(name, records), "i1")
            assertFailsWith<PreferencesAccessException> {
                access.updateScoped(setOf(PreferenceResources.athlete("i2"))) { it.withName("i2", "Mine") }
            }
            assertEquals(1, records.writes)
            val stored = requireNotNull(BrowserRecordStore(name).load())
            assertEquals(listOf(other.encode()), stored.scoped)
            assertEquals(preferences, BrowserPreferencesCodec.decode(stored.payload, "i1"))
        }

    @Test
    fun aWholeRecordUpdateIsNeverAppliedAgain() =
        interleaved { name ->
            val unscoped = InterleavedRecords(name) { saveName(name, "i3", "Other") }
            assertFailsWith<PreferencesAccessException> {
                BrowserPreferencesAccess(BrowserPreferencesStore(name, unscoped), "i1").update { it.withName("i2", "Mine") }
            }
            assertEquals(1, unscoped.writes)
            val everything = InterleavedRecords(name) { saveName(name, "i3", "Other again") }
            assertFailsWith<PreferencesAccessException> {
                BrowserPreferencesAccess(BrowserPreferencesStore(name, everything), "i1").updateScoped(setOf("*")) {
                    it.withName("i2", "Mine")
                }
            }
            assertEquals(1, everything.writes)
            assertEquals(
                mapOf("i3" to "Other again"),
                requireNotNull(BrowserPreferencesStore(name).load("i1")).preferences.athleteNames,
            )
        }

    @Test
    fun journalStepsRideOutARunOfUnrelatedSaves() =
        interleaved { name ->
            var saves = 0
            val records = InterleavedRecords(name, times = 15) { saveName(name, "i3", "Other ${++saves}") }
            val journal = BrowserWriteJournal(name, "i1", records)
            val expanded = MINE.copy(resources = MINE.resources + WriteReservations.libraryWorkout("i1", 700, 10), details = "after")
            assertTrue(journal.beginRetried(MINE))
            assertTrue(journal.expandRetried(MINE, expanded))
            assertTrue(journal.finishRetried(expanded))
            assertEquals(15, saves)
            assertEquals(18, records.writes, "Each step lost five writes to unrelated saves, then landed")
            assertTrue(journal.pending().isEmpty())
        }

    @Test
    fun journalStepsStopRetryingOnceTheirOwnStateChanged() =
        interleaved { name ->
            val plain = BrowserRecordStore(name)
            val overlapping = BrowserScopedWriteIntent("other", "synthetic", MINE.resources, "other")
            val begin = InterleavedRecords(name) { assertTrue(plain.beginScoped(requireNotNull(plain.load()).revision, overlapping)) }
            assertFalse(BrowserWriteJournal(name, "i1", begin).beginRetried(MINE))
            assertEquals(1, begin.writes)
            assertTrue(plain.finishScoped(requireNotNull(plain.load()).revision, overlapping))

            assertTrue(plain.beginScoped(requireNotNull(plain.load()).revision, MINE))
            val finishedElsewhere = suspend { assertTrue(plain.finishScoped(requireNotNull(plain.load()).revision, MINE)) }
            val finish = InterleavedRecords(name, block = finishedElsewhere)
            assertFalse(BrowserWriteJournal(name, "i1", finish).finishRetried(MINE))
            assertEquals(1, finish.writes)

            assertTrue(plain.beginScoped(requireNotNull(plain.load()).revision, MINE))
            val expand = InterleavedRecords(name, block = finishedElsewhere)
            val expanded = MINE.copy(resources = MINE.resources + WriteReservations.libraryWorkout("i1", 700, 10))
            assertFalse(BrowserWriteJournal(name, "i1", expand).expandRetried(MINE, expanded))
            assertEquals(1, expand.writes)
            assertTrue(BrowserWriteJournal(name, "i1").pending().isEmpty())
        }

    @Test
    fun journalStepsAndScopedUpdatesLandWhileAnotherTabKeepsSaving() =
        interleaved { name ->
            val other = BrowserPreferencesAccess(BrowserPreferencesStore(name), "i1")
            val journal = BrowserWriteJournal(name, "i1")
            val access = BrowserPreferencesAccess(BrowserPreferencesStore(name), "i1")
            var saves = 0
            coroutineScope {
                val saving =
                    launch {
                        while (true) {
                            try {
                                other.updateScoped(setOf(PreferenceResources.athlete("i3"))) { it.withName("i3", "Other ${++saves}") }
                            } catch (e: PreferencesAccessException) {
                                // Lost to this tab's own write; the next one tries again.
                            }
                            yield()
                        }
                    }
                repeat(STRESS_ROUNDS) { round ->
                    val intent = MINE.copy(id = "mine-$round")
                    val expanded = intent.copy(resources = intent.resources + WriteReservations.libraryWorkout("i1", 700, 10))
                    assertTrue(journal.beginRetried(intent), "begin $round")
                    assertTrue(journal.expandRetried(intent, expanded), "expand $round")
                    withContext(BrowserPendingWriteContext(expanded)) { access.update { it.withName("i2", "Mine $round") } }
                    assertTrue(journal.finishRetried(expanded), "finish $round")
                }
                saving.cancel()
            }
            assertTrue(saves > 0)
            assertTrue(journal.pending().isEmpty())
            assertEquals(
                "Mine ${STRESS_ROUNDS - 1}",
                requireNotNull(BrowserPreferencesStore(name).load("i1")).preferences.athleteNames["i2"],
            )
        }

    /** [block] on a fresh database holding [preferences], with a bound on how long it may take. */
    private fun interleaved(block: suspend (String) -> Unit) =
        runTest(timeout = 30.seconds) {
            installIndexedDb(indexedDB, IDBObjectStore)
            val name = "runningcoach-test-${Uuid.random()}"
            try {
                assertTrue(BrowserPreferencesStore(name).createAfterHistoryVerified(preferences))
                block(name)
            } finally {
                deleteDatabase(name).await()
            }
        }

    private suspend fun saveName(
        name: String,
        athleteId: String,
        value: String,
    ) {
        BrowserPreferencesAccess(BrowserPreferencesStore(name), "i1").updateScoped(setOf(PreferenceResources.athlete(athleteId))) {
            it.withName(athleteId, value)
        }
    }

    private fun AppPreferences.withName(
        athleteId: String,
        value: String,
    ) = copy(athleteNames = athleteNames + (athleteId to value))
}

private fun importer(backup: BrowserPreferencesBackup): BrowserPreferencesBackup.Import {
    installFakeLocksIfNeeded()
    return BrowserPreferencesBackup.Import(backup, BrowserWriteGuard()) { BrowserAuthorization("i1", setOf("i1", "i2", "i3")) }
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

private fun writeMalformedPending(
    name: String,
    payload: String,
): Promise<JsAny?> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.open(name, 1);
            request.onupgradeneeded = () => request.result.createObjectStore("records");
            request.onerror = () => reject(request.error);
            request.onsuccess = () => {
                const db = request.result;
                const tx = db.transaction("records", "readwrite");
                tx.objectStore("records").put({version: 2, revision: "x", payload, pending: 42}, "preferences");
                tx.oncomplete = () => { db.close(); resolve(null); };
                tx.onabort = () => { db.close(); reject(tx.error); };
            };
        })
        """,
    )

private fun hangDatabaseOpen(): JsAny =
    js(
        """
        (() => {
            const original = globalThis.indexedDB.open;
            globalThis.indexedDB.open = () => ({});
            return original;
        })()
        """,
    )

private fun restoreDatabaseOpen(original: JsAny): Unit = js("{ globalThis.indexedDB.open = original; }")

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

private val MINE = BrowserScopedWriteIntent("mine", "synthetic", listOf(PreferenceResources.athlete("i2")), "before")

private const val STRESS_ROUNDS = 20

/**
 * Records whose compare-and-set writes each first run [block], another writer's change committed between the caller's read
 * and its write, for the first [times] writes. [writes] counts every write tried.
 */
private class InterleavedRecords(
    name: String,
    private var times: Int = 1,
    private val block: suspend () -> Unit,
) : BrowserRecordStore(name) {
    var writes = 0
        private set

    private suspend fun <T> interleaved(write: suspend () -> T): T {
        writes++
        if (times > 0) {
            times--
            block()
        }
        return write()
    }

    override suspend fun replace(
        revision: String,
        payload: String,
    ) = interleaved { super.replace(revision, payload) }

    override suspend fun replaceIndependent(
        revision: String,
        payload: String,
        resources: Set<String>,
    ) = interleaved { super.replaceIndependent(revision, payload, resources) }

    override suspend fun beginScoped(
        revision: String,
        intent: BrowserScopedWriteIntent,
    ) = interleaved { super.beginScoped(revision, intent) }

    override suspend fun finishScoped(
        revision: String,
        intent: BrowserScopedWriteIntent,
    ) = interleaved { super.finishScoped(revision, intent) }

    override suspend fun expandScoped(
        revision: String,
        previous: BrowserScopedWriteIntent,
        next: BrowserScopedWriteIntent,
    ) = interleaved { super.expandScoped(revision, previous, next) }

    override suspend fun replaceScoped(
        revision: String,
        payload: String,
        intent: BrowserScopedWriteIntent,
    ) = interleaved { super.replaceScoped(revision, payload, intent) }
}
