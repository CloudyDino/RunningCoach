package com.runningcoach.web

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.BrowserSpanChangeRecovery
import com.runningcoach.app.BrowserSpanCreateRecovery
import com.runningcoach.app.BrowserThresholdRecovery
import com.runningcoach.app.PendingSpanChange
import com.runningcoach.app.PendingSpanCreate
import com.runningcoach.app.PendingThresholdChange
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanChangeRecovery
import com.runningcoach.app.SpanCreateRecovery
import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanRecoveryException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.ThresholdReconcileResult
import com.runningcoach.app.ThresholdRecovery
import com.runningcoach.app.ThresholdRecoveryException
import com.runningcoach.app.ThresholdSession
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.browserRecoveryChecked
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.BrowserStorageException
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.ui.Dates
import com.runningcoach.ui.PendingWrite
import com.runningcoach.ui.PendingWrites
import com.runningcoach.ui.PendingWritesState
import com.runningcoach.ui.SpanEntry
import com.runningcoach.ui.TimeOffSession
import com.runningcoach.ui.WebThreshold
import com.runningcoach.ui.format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Time off in the browser: sick, injured and holiday entries through [AvailabilityService] with the browser's durable
 * create and change recovery on [journal], and away periods and injury reports in this browser's own record, never
 * desktop's preferences file.
 */
internal class BrowserTimeOffSession(
    private val session: BrowserCalendarSession,
    private val reads: AthleteReads,
    private val store: BrowserPreferencesStore,
    journal: BrowserWriteJournal,
    record: BrowserRecordPresence,
    private val errorText: (IntervalsApiException) -> String,
) : TimeOffSession {
    private val access = BrowserPreferencesAccess(store, session.ownerId)
    val creates: SpanCreateRecovery = RecordedSpanCreates(BrowserSpanCreateRecovery(journal), record)
    val changes: SpanChangeRecovery = RecordedSpanChanges(BrowserSpanChangeRecovery(journal), record)

    override val selectedAthleteId get() = session.selectedAthleteId
    override val selectionEpoch get() = session.selectionEpoch
    override val oauth get() = session.client.oauth
    override val availability = AvailabilityService(session, creates, changes)
    val athleteIds: List<String> get() = reads.athleteIds

    override suspend fun today(): LocalDate = reads.today(reads.trainingPlan())

    override fun fallbackToday(): LocalDate = Clock.System.todayIn(TimeZone.currentSystemDefault())

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ) = reads.eventsOverlapping(from, to, athleteId)

    override suspend fun injuryEvents(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ) = reads.injuryEvents(from, to, athleteId)

    override suspend fun athleteSettings(athleteId: String): AthleteSettings =
        stored("read") {
            store.load(session.ownerId, setOf(PreferenceResources.athlete(athleteId)))?.preferences?.settings(athleteId)
                ?: AthleteSettings()
        }

    /**
     * Stores [transform] of [athleteId]'s settings in their own partition of this browser's record, refused while a
     * pending write reserves it. With no record yet, one holding only these settings is created; nothing else is lost.
     */
    override suspend fun updateAthleteSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AthleteSettings =
        stored("save") {
            val resources = setOf(PreferenceResources.athlete(athleteId))
            if (store.load(session.ownerId, resources) == null) {
                val created = AppPreferences(ownerAthleteId = session.ownerId).withAthlete(athleteId, transform)
                if (!store.createAfterHistoryVerified(created)) throw PreferencesException(CHANGED, IllegalStateException())
                created.withAwayPeriodIds().settings(athleteId)
            } else {
                access.updateScoped(resources) { it.withAthlete(athleteId, transform) }.settings(athleteId)
            }
        }

    override fun loadErrorText(e: IntervalsApiException) = errorText(e)

    override fun newCreateIntent() = Uuid.random().toString()

    private suspend fun <T> stored(
        verb: String,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: PreferencesException) {
            throw e
        } catch (e: PreferencesAccessException) {
            throw PreferencesException(e.message ?: "Could not $verb this browser's data.", e)
        } catch (e: BrowserPendingWriteException) {
            throw PreferencesException("An earlier change for this athlete must be checked first; nothing was changed.", e)
        } catch (e: BrowserStorageException) {
            throw PreferencesException("Could not $verb this browser's data. Check its storage settings.", e)
        } catch (e: IllegalArgumentException) {
            throw PreferencesException("This browser's data is invalid; nothing was changed.", e)
        }

    private companion object {
        const val CHANGED = "This browser's data changed meanwhile; try again."
    }
}

/**
 * Every athlete's sick, injured and holiday writes left in doubt, as [refresh] reads them from the journal. A create a
 * read finds as sent, by its own match key, settles on [refresh] and [check]; nothing else settles without the user's
 * [release], and nothing here sends a write. Checks and releases act for the selected athlete only, as the service's.
 */
internal class BrowserSpanRecovery(
    private val session: BrowserTimeOffSession,
    private val onChanged: () -> Unit,
) : PendingWrites {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(PendingWritesState())
    override val state = mutable.asStateFlow()
    private var creates = emptyMap<String, PendingSpanCreate>()
    private var changes = emptyMap<String, PendingSpanChange>()

    // What a check or release said, for the athlete selected then, when it set off a refresh: that one refresh shows it.
    private var carried: Pair<String, String>? = null

    override suspend fun refresh() =
        operation {
            val selected = session.selectedAthleteId.value
            val kept = carried?.takeIf { it.first == selected }?.second
            carried = null
            val settled =
                session.creates.pending(selected).mapNotNull { pending ->
                    message(recheck(pending), released = false, create = true)?.takeIf { it != PENDING }
                }
            list(settled.firstOrNull() ?: kept)
        }

    override suspend fun check(write: PendingWrite) =
        operation {
            val said =
                creates[write.id]?.let { message(recheck(it), released = false, create = true) }
                    ?: STILL_PENDING.takeIf { write.id in changes }
            list(said)
        }

    override suspend fun release(write: PendingWrite) =
        operation {
            val service = session.availability
            val epoch = session.selectionEpoch
            val result =
                creates[write.id]?.let { service.confirmCheckedMissingCreate(it.fields, it.athleteId, epoch, it.intentId) }
                    ?: changes[write.id]?.let { service.confirmCheckedChange(it.athleteId, it.shown.eventId, epoch) }
            val said = result?.let { message(it, released = true, create = write.id in creates) } ?: "This change is no longer pending."
            list(said)
            if (result != null) changed(said)
        }

    /**
     * Reads [pending] again, by its own match key too, so a create that settled elsewhere since it was listed is still
     * found; one found arrived, as sent or changed since, has settled and the others read again.
     */
    private suspend fun recheck(pending: PendingSpanCreate): SpanWriteResult =
        session.availability
            .recheck(pending.fields, pending.athleteId, session.selectionEpoch, pending.intentId, pending.externalId)
            .also {
                if (it is SpanWriteResult.Saved || it is SpanWriteResult.Changed || it.foundNotASpan) {
                    changed(message(it, false, create = true))
                }
            }

    private fun changed(said: String?) {
        carried = said?.let { session.selectedAthleteId.value to it }
        onChanged()
    }

    private suspend fun list(message: String?) {
        val pendingCreates = session.athleteIds.flatMap { session.creates.pending(it) }
        val pendingChanges = session.athleteIds.flatMap { session.changes.pending(it) }
        creates = pendingCreates.associateBy { it.externalId }
        changes = pendingChanges.associateBy { it.id }
        val listed =
            pendingCreates.map {
                PendingWrite(
                    it.externalId,
                    it.athleteId,
                    "Adding ${it.fields.name}, ${dates(it.fields)}",
                    create = true,
                )
            } +
                pendingChanges.map { PendingWrite(it.id, it.athleteId, changeLabel(it)) }
        mutable.value = PendingWritesState(listed, message = message)
    }

    private suspend fun operation(block: suspend () -> Unit) =
        mutex.withLock {
            mutable.update { it.copy(busy = true, message = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SpanRecoveryException) {
                mutable.update { it.copy(message = e.message) }
            } catch (e: Exception) {
                println("Time off recovery failed: ${e::class.simpleName}")
                mutable.update { it.copy(message = "Could not check earlier time off changes. Try again before editing.") }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }

    private fun message(
        result: SpanWriteResult,
        released: Boolean,
        create: Boolean,
    ): String? {
        val after = if (released) " The earlier request could still arrive; check intervals.icu again later." else ""
        return when (result) {
            is SpanWriteResult.Saved -> if (released) "Released. intervals.icu shows the change.$after" else FOUND
            SpanWriteResult.NotThere ->
                if (released) "Released. It isn't in intervals.icu, so you can add it again.$after" else NO_LONGER_PENDING
            SpanWriteResult.Removed -> "Released. The entry is gone from intervals.icu.$after"
            SpanWriteResult.Gone -> "Released. The entry is no longer in intervals.icu.$after"
            is SpanWriteResult.Changed ->
                if (create) FOUND_CHANGED else "Released. intervals.icu shows it differently; check it before changing it again.$after"
            is SpanWriteResult.Unconfirmed -> PENDING.takeIf { result.message == AvailabilityService.PENDING_CREATE } ?: result.message
            is SpanWriteResult.NotWritable -> result.reason
            is SpanWriteResult.Failure -> result.message
            SpanWriteResult.Busy -> "Another change is in progress. Try checking again."
            SpanWriteResult.AlreadyThere -> FOUND
        }
    }

    private fun changeLabel(pending: PendingSpanChange): String {
        val shown = SpanEntry(pending.shown, pending.shown.first)
        val fields = pending.fields ?: return "Deleting ${shown.label}, ${shown.dates}"
        val moved = if (fields.first != pending.shown.first || fields.last != pending.shown.last) " to ${dates(fields)}" else ""
        return "Changing ${shown.label}, ${shown.dates}$moved"
    }

    private fun dates(fields: SpanFields): String {
        val first = fields.first.format(Dates.weekdayDayMonthYear)
        return if (fields.first == fields.last) first else "$first – ${fields.last.format(Dates.weekdayDayMonthYear)}"
    }

    private companion object {
        const val FOUND = "Found in intervals.icu as sent; it's settled."
        const val NO_LONGER_PENDING = "This change is no longer pending. Check intervals.icu before adding it again."
        const val FOUND_CHANGED =
            "Found in intervals.icu, but it was changed outside RunningCoach since it was sent; it's settled. Check it before changing it again."
        const val PENDING = "An earlier change may still arrive. Check intervals.icu, then check again or release it."
        const val STILL_PENDING =
            "A read can't show whether this change has finished. Check intervals.icu, then release it."
    }
}

/**
 * The browser's threshold pace writes through [ThresholdWriter] with durable recovery on [journal], and every athlete's
 * changes left in doubt. [check] lists them again; only [release], after the user checked intervals.icu, frees one, and
 * only for the athlete selected, as the span lists act.
 */
internal class BrowserThreshold(
    session: ThresholdSession,
    private val athleteIds: () -> List<String>,
    private val selectedAthleteId: () -> String,
    journal: BrowserWriteJournal,
    record: BrowserRecordPresence,
) : WebThreshold {
    private val recovery: ThresholdRecovery = RecordedThresholds(BrowserThresholdRecovery(journal), record)
    private val writer = ThresholdWriter(session, recovery)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(PendingWritesState())
    override val state = mutable.asStateFlow()
    private var pending = emptyMap<String, PendingThresholdChange>()

    override suspend fun write(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ): AcceptResult = writer.write(athleteId, action).also { refresh() }

    override suspend fun refresh() = operation { list(null) }

    override suspend fun check(write: PendingWrite) =
        operation {
            val change = pending[write.id]
            list(
                when {
                    change == null -> "This change is no longer pending."
                    change.athleteId != selectedAthleteId() -> OTHER_ATHLETE
                    else -> STILL_PENDING
                },
            )
        }

    override suspend fun release(write: PendingWrite) =
        operation {
            val change = pending[write.id]
            if (change != null && change.athleteId != selectedAthleteId()) {
                list(OTHER_ATHLETE)
                return@operation
            }
            val said =
                when (val result = change?.let { writer.confirmCheckedChange(it.athleteId, it.settingsId) }) {
                    null, ThresholdReconcileResult.NotPending -> "This change is no longer pending."
                    is ThresholdReconcileResult.Checked ->
                        "Released. Check the threshold pace in intervals.icu before changing it again; the earlier request could still arrive."
                    is ThresholdReconcileResult.Failure -> result.message
                    ThresholdReconcileResult.Busy -> "Another change is in progress. Try again."
                }
            list(said)
        }

    private suspend fun list(message: String?) {
        val changes = athleteIds().flatMap { recovery.pending(it) }
        pending = changes.associateBy { it.id }
        mutable.value =
            PendingWritesState(
                changes.map { PendingWrite(it.id, it.athleteId, "Run threshold pace", paceSecPerMi = METERS_PER_MILE / it.sentMps) },
                message = message,
            )
    }

    private suspend fun operation(block: suspend () -> Unit) =
        mutex.withLock {
            mutable.update { it.copy(busy = true, message = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ThresholdRecoveryException) {
                mutable.update { it.copy(message = e.message) }
            } catch (e: Exception) {
                println("Threshold recovery failed: ${e::class.simpleName}")
                mutable.update { it.copy(message = "Could not check earlier threshold changes. Try again before changing it.") }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }

    private companion object {
        const val STILL_PENDING =
            "A read can't show whether this change has finished. Check intervals.icu, then release it."
        const val OTHER_ATHLETE = "Switch to this athlete to check it."
    }
}

/**
 * Whether this browser has its record yet. The journal refuses to read without one, so a browser that has never saved
 * anything has no pending writes, and its first journalled write creates an empty record first, which loses nothing.
 */
internal class BrowserRecordPresence(
    private val databaseName: String,
    private val ownerId: String,
) {
    suspend fun missing(): Boolean = BrowserRecordStore(databaseName).load() == null

    suspend fun ensure() {
        if (missing()) BrowserPreferencesStore(databaseName).createAfterHistoryVerified(AppPreferences(ownerAthleteId = ownerId))
    }
}

/** [inner], with no pending creates while this browser has no record, and its record made before the first. */
private class RecordedSpanCreates(
    private val inner: SpanCreateRecovery,
    private val record: BrowserRecordPresence,
) : SpanCreateRecovery {
    override suspend fun pending(athleteId: String) = if (missingChecked(record)) emptyList() else inner.pending(athleteId)

    override suspend fun find(
        athleteId: String,
        first: LocalDate,
        last: LocalDate,
        intentId: String?,
    ) = if (missingChecked(record)) null else inner.find(athleteId, first, last, intentId)

    override suspend fun begin(
        athleteId: String,
        intentId: String,
        fields: SpanFields,
    ): PendingSpanCreate? {
        browserRecoveryChecked { record.ensure() }
        return inner.begin(athleteId, intentId, fields)
    }

    override suspend fun finish(pending: PendingSpanCreate) = inner.finish(pending)
}

/** [inner], with no pending changes while this browser has no record, and its record made before the first. */
private class RecordedSpanChanges(
    private val inner: SpanChangeRecovery,
    private val record: BrowserRecordPresence,
) : SpanChangeRecovery {
    override suspend fun pending(athleteId: String) = if (missingChecked(record)) emptyList() else inner.pending(athleteId)

    override suspend fun find(
        athleteId: String,
        eventId: Long,
    ) = if (missingChecked(record)) null else inner.find(athleteId, eventId)

    override suspend fun begin(
        athleteId: String,
        shown: CalendarSpan,
        fields: SpanFields?,
    ): PendingSpanChange? {
        browserRecoveryChecked { record.ensure() }
        return inner.begin(athleteId, shown, fields)
    }

    override suspend fun finish(pending: PendingSpanChange) = inner.finish(pending)
}

/** [inner], with no pending threshold changes while this browser has no record, and its record made before the first. */
private class RecordedThresholds(
    private val inner: ThresholdRecovery,
    private val record: BrowserRecordPresence,
) : ThresholdRecovery by inner {
    override suspend fun pending(athleteId: String) = if (missing()) emptyList() else inner.pending(athleteId)

    override suspend fun find(
        athleteId: String,
        settingsId: Long,
    ) = if (missing()) null else inner.find(athleteId, settingsId)

    override suspend fun begin(
        athleteId: String,
        settingsId: Long,
        sentMps: Double,
    ): PendingThresholdChange? {
        try {
            record.ensure()
        } catch (e: BrowserStorageException) {
            throw ThresholdRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        }
        return inner.begin(athleteId, settingsId, sentMps)
    }

    private suspend fun missing(): Boolean =
        try {
            record.missing()
        } catch (e: BrowserStorageException) {
            throw ThresholdRecoveryException("Browser safety history is unavailable; the operation cannot continue.", e)
        }
}

private suspend fun missingChecked(record: BrowserRecordPresence): Boolean = browserRecoveryChecked { record.missing() }

/** A create's Check again that found it arrived, then changed in intervals.icu into something else: it has settled. */
internal val SpanWriteResult.foundNotASpan: Boolean
    get() = this is SpanWriteResult.NotWritable && reason == AvailabilityService.FOUND_NOT_A_SPAN
