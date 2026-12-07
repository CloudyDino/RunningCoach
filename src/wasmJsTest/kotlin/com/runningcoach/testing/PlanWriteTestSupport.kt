package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanWriteRecovery
import com.runningcoach.app.PlanWriteRecoveryException
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteContext
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.ScopedPreferencesAccess
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamRequest
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** The synthetic athlete's day as the plan sessions read it; a scenario moves it on to model a later day. */
internal class SyntheticDay {
    var today: LocalDate = TODAY

    /** Whether the athlete has a run dated [today], so today's workout stays. */
    var ranToday: Boolean = false
}

/** Fixed safety history held in memory, for reviews taken where the browser store has none. */
internal class InMemoryPreferences(
    private var preferences: AppPreferences,
) : PreferencesAccess {
    override suspend fun load() = preferences

    override suspend fun update(transform: (AppPreferences) -> AppPreferences) = transform(preferences).also { preferences = it }
}

/** [delegate] whose next [failures] updates fail, as a full or broken store would. */
internal class FailingUpdates(
    private val delegate: ScopedPreferencesAccess,
    private var failures: Int,
) : ScopedPreferencesAccess by delegate {
    private fun fail() {
        if (failures-- > 0) throw PreferencesAccessException("Synthetic storage failure")
    }

    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
        fail()
        return delegate.update(transform)
    }

    override suspend fun updateScoped(
        resources: Set<String>,
        transform: (AppPreferences) -> AppPreferences,
    ): AppPreferences {
        fail()
        return delegate.updateScoped(resources, transform)
    }
}

/** Every plan write stored in the journal, decoded as stored whatever recovery wrote it. */
internal suspend fun storedPlanWrites(harness: WriteHarness): List<PendingPlanWrite> =
    storedIn(BrowserWriteJournal(harness.databaseName, COACH))

/** Whether [request] is one of a plan write's requests for [RUNNER]: folder, workout, apply or a removal. */
internal fun isPlanRequest(request: UpstreamRequest): Boolean =
    when (request.method) {
        "POST" -> request.route == "/athlete/$COACH/folders" || request.route == "/athlete/$COACH/workouts"
        "PUT" -> request.route == "/athlete/$RUNNER/training-plan"
        "DELETE" -> request.route.startsWith("/athlete/$RUNNER/events/")
        else -> false
    }

/**
 * The stored [pending] accounts for every plan request sent so far: each is either recorded as done (the folder, each
 * workout, the apply, each removal) or is the one recorded as sent. One sent but not recorded could be lost by a crash.
 */
internal fun assertRecordsEveryRequest(
    harness: WriteHarness,
    pending: PendingPlanWrite,
) {
    val sent = harness.upstream.exchanges.count { isPlanRequest(it.request) }
    val done = listOfNotNull(pending.folderId).size + pending.workoutIds.size + (if (pending.applied) 1 else 0) + pending.removed.size
    val recorded = done + if (pending.sent) 1 else 0
    assertEquals(sent, recorded, "Not every request is recorded as sent or done: $sent sent, $done done, sent=${pending.sent}")
}

/** [delegate] with what the writer reads ([onRead]) or stores ([onWrite]) altered, keeping the journal consistent. */
internal class Translated(
    private val delegate: PlanWriteRecovery,
    private val onRead: (PendingPlanWrite) -> PendingPlanWrite = { it },
    private val onWrite: (PendingPlanWrite) -> PendingPlanWrite = { it },
    private val onBegin: (PendingPlanWrite) -> PendingPlanWrite = { it },
) : PlanWriteRecovery {
    private val stored = mutableMapOf<PendingPlanWrite, PendingPlanWrite>()

    private fun real(seen: PendingPlanWrite) = stored[seen] ?: seen

    override suspend fun pending(): List<PendingPlanWrite> =
        delegate.pending().map { actual -> onRead(actual).also { stored[it] = actual } }

    override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite? = delegate.begin(onBegin(draft))

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean {
        val actual = onWrite(next)
        return delegate.update(real(previous), actual).also { if (it) stored[next] = actual }
    }

    override suspend fun finish(pending: PendingPlanWrite): Boolean = delegate.finish(real(pending))

    override suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T = delegate.withPending(real(pending), block)
}

/** [delegate] whose [failOn]th update fails as broken storage would, so the step after it can't be recorded. */
internal class FailingJournalUpdate(
    private val delegate: PlanWriteRecovery,
    private val failOn: Int,
) : PlanWriteRecovery by delegate {
    private var updates = 0

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean {
        if (++updates == failOn) throw PlanWriteRecoveryException("Synthetic journal failure")
        return delegate.update(previous, next)
    }
}

/** The browser journal reserving only what [resources] gives, for mutants that reserve too little or too late. */
internal class ResourcesRecovery(
    private val journal: BrowserWriteJournal,
    private val resources: (PendingPlanWrite) -> List<String>,
) : PlanWriteRecovery {
    override suspend fun pending() = storedIn(journal)

    override suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite? =
        draft.copy(id = Uuid.random().toString()).takeIf { journal.begin(record(it)) }

    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ) = journal.expand(record(previous), record(next))

    override suspend fun finish(pending: PendingPlanWrite) = journal.finish(record(pending))

    override suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T = withContext(BrowserPendingWriteContext(record(pending))) { block() }

    private fun record(pending: PendingPlanWrite) =
        BrowserScopedWriteIntent(
            pending.id,
            BrowserPlanWriteRecovery.OPERATION,
            resources(pending),
            Json.encodeToString(PendingPlanWrite.serializer(), pending),
        )
}

private suspend fun storedIn(journal: BrowserWriteJournal): List<PendingPlanWrite> =
    journal
        .pending()
        .filter { it.operation == BrowserPlanWriteRecovery.OPERATION }
        .map { Json.decodeFromString(PendingPlanWrite.serializer(), it.details) }

/** [delegate] in which another tab records progress just before each finish, so the finish finds the write changed. */
internal class ChangesBeforeFinish(
    private val delegate: PlanWriteRecovery,
) : PlanWriteRecovery by delegate {
    override suspend fun finish(pending: PendingPlanWrite): Boolean {
        check(delegate.update(pending, pending.copy(keptNotice = "Changed in another tab")))
        return delegate.finish(pending)
    }
}

/** [delegate] whose next [failures] reads fail, as a broken store or a conflicting reservation would. */
internal class FailingLoads(
    private val delegate: ScopedPreferencesAccess,
    private var failures: Int,
) : ScopedPreferencesAccess by delegate {
    private fun fail() {
        if (failures-- > 0) throw PreferencesAccessException("Synthetic storage failure")
    }

    override suspend fun load(): AppPreferences {
        fail()
        return delegate.load()
    }

    override suspend fun loadScoped(resources: Set<String>): AppPreferences {
        fail()
        return delegate.loadScoped(resources)
    }
}

/** [delegate] calling [onUpdate] before each journal update, to observe when a clean write records its progress. */
internal class ObservedJournalUpdates(
    private val delegate: PlanWriteRecovery,
    private val onUpdate: () -> Unit,
) : PlanWriteRecovery by delegate {
    override suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean {
        onUpdate()
        return delegate.update(previous, next)
    }
}
