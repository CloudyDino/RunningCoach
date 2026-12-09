package com.runningcoach.app

import com.runningcoach.data.AvailabilityEventDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.Uuid

/**
 * Creates, changes and removes the athlete's sick, injured and holiday events (availability SPEC F1), whoever made them:
 * each under the athlete's write lock, only after a fresh read of the athlete's events succeeded and showed the target
 * as it was shown, and each followed by a GET read-back by id. The client has no single-event read, so an event is
 * looked up by id in a read of the events starting from [ID_MARGIN_DAYS] before its days to as many after them, which
 * finds it moved or stored on other days within that margin (SEC-2). The only caller of
 * `IntervalsClient.createAvailabilityEvent` and `updateAvailabilityEvent`, with one call of `IntervalsClient.deleteEvent`.
 */
class AvailabilityService(
    private val session: SelectedAthleteSession,
    private val createRecovery: SpanCreateRecovery? = defaultSpanCreateRecovery(),
    private val changeRecovery: SpanChangeRecovery? = defaultSpanChangeRecovery(),
) {
    /**
     * Adds [fields] to [athleteId]'s calendar, as selected at selection epoch [selection] (AC 19–30): a GET of the events
     * on its days, one POST unless the same entry is there already, then a GET read-back.
     */
    suspend fun create(
        fields: SpanFields,
        athleteId: String,
        selection: Long,
        intentId: String? = null,
    ): SpanWriteResult {
        var ours: String? = null
        return locked(athleteId, selection) {
            if (createRecovery != null && intentId.isNullOrBlank()) return@locked SpanWriteResult.NotWritable(MISSING_INTENT)
            val existing = createRecovery?.find(athleteId, fields.first, fields.last, intentId)
            if (existing != null) {
                if (existing.intentId == intentId) ours = existing.externalId
                return@locked SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
            }
            val events = session.client.getEvents(athleteId, fields.first, fields.last)
            if (identical(events, fields) != null) return@locked SpanWriteResult.AlreadyThere
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            val pending =
                if (createRecovery != null) {
                    createRecovery.begin(athleteId, requireNotNull(intentId), fields)
                        ?: return@locked SpanWriteResult.NotWritable(PENDING_CREATE)
                } else {
                    null
                }
            ours = pending?.externalId
            if (!selected(athleteId, selection)) {
                if (pending != null && !finish(pending)) return@locked SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
                return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            }
            val written =
                try {
                    // Every event read before the POST is not the one it creates (SEC-1).
                    session.client.createAvailabilityEvent(
                        athleteId,
                        body(fields, update = false).copy(
                            externalId =
                                pending?.externalId
                                    ?: if (fields.activeInjuryReport) {
                                        InjuryCalendarReport.activeId(intentId ?: Uuid.random().toString())
                                    } else {
                                        null
                                    },
                        ),
                        events.map { it.id }.toSet(),
                    )
                } catch (e: IntervalsApiException) {
                    if (pending != null) return@locked SpanWriteResult.Unconfirmed("$PENDING_CREATE ${e.message.orEmpty()}", null)
                    if (e.writeOutcomeUncertain) return@locked SpanWriteResult.Unconfirmed(e.message.orEmpty(), null)
                    return@locked SpanWriteResult.Failure("$COULD_NOT_SAVE${e.message}")
                }
            val result = readBack(athleteId, written, fields, fields.first, fields.last)
            if (pending != null && result is SpanWriteResult.Saved && !finish(pending)) {
                return@locked SpanWriteResult.Unconfirmed(PENDING_CREATE, result.span)
            }
            result
        }.withExternalId(ours)
    }

    /**
     * Looks again for the entry [fields] whose create was saved but not confirmed, with no event known to edit (SEC-1):
     * saved when an event reads exactly as [fields] now, else [SpanWriteResult.NotThere], with nothing sent either way.
     * In the browser, the create's own match key [externalId], once known, finds it even after it settled elsewhere,
     * changed in intervals.icu since, so it is shown for review rather than called missing.
     */
    suspend fun recheck(
        fields: SpanFields,
        athleteId: String,
        selection: Long,
        intentId: String? = null,
        externalId: String? = null,
    ): SpanWriteResult {
        var ours = externalId
        return locked(athleteId, selection) {
            if (createRecovery != null && intentId.isNullOrBlank()) return@locked SpanWriteResult.NotWritable(MISSING_INTENT)
            val pending = createRecovery?.find(athleteId, fields.first, fields.last, intentId)
            if (pending != null) {
                if (pending.fields != fields || pending.intentId != intentId) return@locked SpanWriteResult.NotWritable(PENDING_CREATE)
                ours = pending.externalId
                return@locked reconcile(pending, selection, allowMissing = false)
            }
            val (from, to) = around(fields.first, fields.last)
            val events = session.client.getEvents(athleteId, from, to)
            if (createRecovery != null && externalId != null) {
                val matches = events.filter { it.externalId == externalId }
                matches.singleOrNull()?.let { return@locked arrived(it, fields) }
                if (matches.isNotEmpty()) return@locked SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
            }
            identical(events, fields)?.let { SpanWriteResult.Saved(it) } ?: SpanWriteResult.NotThere
        }.withExternalId(ours)
    }

    /** [found], the one event with a create's own match key: as sent, else changed in intervals.icu since it arrived. */
    private fun arrived(
        found: EventDto,
        fields: SpanFields,
    ): SpanWriteResult {
        identical(listOf(found), fields)?.let { return SpanWriteResult.Saved(it) }
        val fresh = EventSpans.spans(listOf(DtoMapping.event(found))).singleOrNull()
        return fresh?.let { SpanWriteResult.Changed(it) } ?: SpanWriteResult.NotWritable(FOUND_NOT_A_SPAN)
    }

    /** This result with a browser create's own match key [externalId] when it is unconfirmed. */
    private fun SpanWriteResult.withExternalId(externalId: String?): SpanWriteResult =
        if (this is SpanWriteResult.Unconfirmed && externalId != null) copy(externalId = externalId) else this

    /**
     * Only call after the user checks intervals.icu and explicitly accepts that the original request might still land.
     * A missing result permits a later retry; this method itself never sends another create.
     */
    suspend fun confirmCheckedMissingCreate(
        fields: SpanFields,
        athleteId: String,
        selection: Long,
        intentId: String,
    ): SpanWriteResult =
        locked(athleteId, selection) {
            if (intentId.isBlank()) return@locked SpanWriteResult.NotWritable(MISSING_INTENT)
            val pending =
                createRecovery?.find(athleteId, fields.first, fields.last, intentId)
                    ?: return@locked SpanWriteResult.NotWritable(NO_PENDING_CREATE)
            if (pending.fields != fields || pending.intentId != intentId) return@locked SpanWriteResult.NotWritable(PENDING_CREATE)
            reconcile(pending, selection, allowMissing = true)
        }

    private suspend fun reconcile(
        pending: PendingSpanCreate,
        selection: Long,
        allowMissing: Boolean,
    ): SpanWriteResult {
        val (from, to) = around(pending.fields.first, pending.fields.last)
        val matches = session.client.getEvents(pending.athleteId, from, to).filter { it.externalId == pending.externalId }
        if (!selected(pending.athleteId, selection)) return SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
        val span = matches.singleOrNull()?.let { identical(listOf(it), pending.fields) }
        if (span != null) {
            return if (finish(pending)) SpanWriteResult.Saved(span) else SpanWriteResult.Unconfirmed(PENDING_CREATE, span)
        }
        // The one event with this create's own match key is the create, arrived and changed in intervals.icu since; the
        // intent is finished and the event shown as it reads now, for review before anything is sent.
        val found = matches.singleOrNull()
        if (found != null) {
            if (!finish(pending)) return SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
            return arrived(found, pending.fields)
        }
        if (matches.isNotEmpty() || !allowMissing) return SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
        return if (finish(pending)) SpanWriteResult.NotThere else SpanWriteResult.Unconfirmed(PENDING_CREATE, null)
    }

    private suspend fun finish(pending: PendingSpanCreate): Boolean =
        try {
            createRecovery?.finish(pending) == true
        } catch (_: SpanRecoveryException) {
            false
        }

    private suspend fun finish(pending: PendingSpanChange): Boolean =
        try {
            changeRecovery?.finish(pending) == true
        } catch (_: SpanRecoveryException) {
            false
        }

    /**
     * Only call after the user checks intervals.icu and accepts that the original change could still arrive later.
     * The current event is returned for a fresh review; no remote write is sent.
     */
    suspend fun confirmCheckedChange(
        athleteId: String,
        eventId: Long,
        selection: Long,
    ): SpanWriteResult =
        locked(athleteId, selection) {
            val pending =
                changeRecovery?.find(athleteId, eventId)
                    ?: return@locked SpanWriteResult.NotWritable(NO_PENDING_CHANGE)
            val first = minOf(pending.shown.first, pending.fields?.first ?: pending.shown.first)
            val last = maxOf(pending.shown.last, pending.fields?.last ?: pending.shown.last)
            val (from, to) = around(first, last)
            val event = session.client.getEvents(athleteId, from, to).firstOrNull { it.id == eventId }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            val span = event?.let { EventSpans.spans(listOf(DtoMapping.event(it))).singleOrNull() }
            if (!finish(pending)) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, span)
            when {
                event == null && pending.fields == null -> SpanWriteResult.Removed
                event == null -> SpanWriteResult.Gone
                span == null -> SpanWriteResult.NotWritable(NOT_A_SPAN)
                pending.fields != null && differences(span, pending.fields).isEmpty() -> SpanWriteResult.Saved(span)
                else -> SpanWriteResult.Changed(span)
            }
        }

    /**
     * Changes [shown], as the editor opened it, to [fields] for [athleteId] at selection epoch [selection] (AC 35–43,
     * SPEC-3): a GET of the events around its old and new days, one PUT once it reads exactly as shown, then a GET
     * read-back over the same days. An event with sport limits set in intervals.icu is not changed here, whether shown
     * with them or given them since.
     */
    suspend fun update(
        shown: CalendarSpan,
        fields: SpanFields,
        athleteId: String,
        selection: Long,
    ): SpanWriteResult {
        if (!shown.canTrainSports.isNullOrEmpty()) return SpanWriteResult.NotWritable(SPORT_LIMITS)
        val first = minOf(shown.first, fields.first)
        val last = maxOf(shown.last, fields.last)
        val (from, to) = around(first, last)
        return locked(athleteId, selection) {
            if (changeRecovery?.find(athleteId, shown.eventId) != null) {
                return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
            }
            val events = session.client.getEvents(athleteId, from, to)
            unchanged(events, shown, editing = true)?.let { return@locked it }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            val pending =
                if (changeRecovery != null) {
                    changeRecovery.begin(athleteId, shown, fields) ?: return@locked SpanWriteResult.NotWritable(PENDING_CHANGE)
                } else {
                    null
                }
            if (!selected(athleteId, selection)) {
                if (pending != null && !finish(pending)) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            }
            val written =
                try {
                    session.client.updateAvailabilityEvent(athleteId, shown.eventId, body(fields, update = true))
                } catch (e: IntervalsApiException) {
                    if (pending != null || e.writeOutcomeUncertain) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                    return@locked SpanWriteResult.Failure("$COULD_NOT_SAVE${e.message}")
                }
            if (pending != null && written.id != shown.eventId) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
            val result = readBack(athleteId, written, fields, first, last)
            if (pending != null && result is SpanWriteResult.Saved && !finish(pending)) {
                return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, result.span)
            }
            result
        }
    }

    /**
     * Removes [shown] from [athleteId]'s calendar at selection epoch [selection] (AC 44–48): a GET of the events around
     * its days, the event alone by id once it reads exactly as shown, then a GET read-back, which also settles a removal
     * whose answer failed. A removal answered but not read back is unconfirmed, as asking for it again would mislead
     * (COR-8).
     */
    suspend fun remove(
        shown: CalendarSpan,
        athleteId: String,
        selection: Long,
    ): SpanWriteResult =
        locked(athleteId, selection) {
            if (changeRecovery?.find(athleteId, shown.eventId) != null) {
                return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
            }
            val (from, to) = around(shown.first, shown.last)
            val events = session.client.getEvents(athleteId, from, to)
            unchanged(events, shown, editing = false)?.let { return@locked it }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            val pending =
                if (changeRecovery != null) {
                    changeRecovery.begin(athleteId, shown, null) ?: return@locked SpanWriteResult.NotWritable(PENDING_CHANGE)
                } else {
                    null
                }
            if (!selected(athleteId, selection)) {
                if (pending != null && !finish(pending)) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                return@locked SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
            }
            val failed =
                try {
                    session.client.deleteEvent(athleteId, shown.eventId)
                    null
                } catch (e: IntervalsApiException) {
                    if (pending != null || e.writeOutcomeUncertain) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                    e
                }
            val there =
                try {
                    session.client.getEvents(athleteId, from, to).any { it.id == shown.eventId }
                } catch (e: IntervalsApiException) {
                    if (pending != null) return@locked SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                    return@locked failed?.let { SpanWriteResult.Failure("$COULD_NOT_REMOVE${it.message}") }
                        ?: SpanWriteResult.Unconfirmed("$NOT_CHECKED${e.message}", null)
                }
            when {
                !there && pending != null && !finish(pending) -> SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                !there -> SpanWriteResult.Removed
                failed != null -> SpanWriteResult.Failure("$COULD_NOT_REMOVE${failed.message}")
                pending != null -> SpanWriteResult.Unconfirmed(PENDING_CHANGE, shown)
                else -> SpanWriteResult.Failure(STILL_THERE)
            }
        }

    /**
     * [block] under [athleteId]'s write lock, while [athleteId] is still selected at selection epoch [selection]; a read
     * that fails before anything is sent stops it with nothing sent (SPEC-1), as each write and read-back in [block]
     * catches its own failures.
     */
    private suspend fun locked(
        athleteId: String,
        selection: Long,
        block: suspend () -> SpanWriteResult,
    ): SpanWriteResult {
        if (!selected(athleteId, selection)) return SpanWriteResult.NotWritable(OTHER_SELECTED_ATHLETE)
        return session.writes.runOrBusy(athleteId, SpanWriteResult.Busy) {
            try {
                block()
            } catch (e: IntervalsApiException) {
                SpanWriteResult.Failure("$COULD_NOT_READ${e.message}")
            } catch (e: SpanRecoveryException) {
                SpanWriteResult.NotWritable(e.message.orEmpty())
            }
        }
    }

    /** Whether [athleteId] is still selected at selection epoch [selection]. */
    private fun selected(
        athleteId: String,
        selection: Long,
    ): Boolean = session.selectedAthleteId.value == athleteId && session.selectionEpoch == selection

    /** The first and last day of a read that finds by id an event covering [first] through [last] (SEC-2). */
    private fun around(
        first: LocalDate,
        last: LocalDate,
    ): Pair<LocalDate, LocalDate> = first.minus(ID_MARGIN_DAYS, DateTimeUnit.DAY) to last.plus(ID_MARGIN_DAYS, DateTimeUnit.DAY)

    /** The span event of [events] that is the entry [fields] already, by every field the editor saves (AC 26). */
    private fun identical(
        events: List<EventDto>,
        fields: SpanFields,
    ): CalendarSpan? =
        EventSpans.spans(events.map(DtoMapping::event)).firstOrNull {
            differences(it, fields).isEmpty() &&
                it.name == fields.name
        }

    /**
     * Null when [events] hold [shown] exactly as it was shown, else why nothing may be sent: it is gone, no longer a span
     * event, has sport limits when [editing] it (SPEC-3), or reads differently (AC 40–42).
     */
    private fun unchanged(
        events: List<EventDto>,
        shown: CalendarSpan,
        editing: Boolean,
    ): SpanWriteResult? {
        val event = events.firstOrNull { it.id == shown.eventId } ?: return SpanWriteResult.Gone
        val fresh = EventSpans.spans(listOf(DtoMapping.event(event))).singleOrNull() ?: return SpanWriteResult.NotWritable(NOT_A_SPAN)
        // Sport limits set since the editor opened refuse the PUT on their own, whatever else changed (SEC-3).
        if (editing && !fresh.canTrainSports.isNullOrEmpty()) return SpanWriteResult.NotWritable(SPORT_LIMITS)
        return SpanWriteResult.Changed(fresh).takeIf { fresh != shown }
    }

    /**
     * The GET read-back of [written] around [first] through [last] and the days its answer holds (AC 27–29, 43, SEC-2):
     * saved when it reads as [fields], else what differs, or that it was not found or could not be read. Unconfirmed, it
     * carries the event as read back, else as the write answered, so the editor goes on editing the event written
     * (COR-3).
     */
    private suspend fun readBack(
        athleteId: String,
        written: EventDto,
        fields: SpanFields,
        first: LocalDate,
        last: LocalDate,
    ): SpanWriteResult {
        val answered = EventSpans.spans(listOf(DtoMapping.event(written))).singleOrNull()
        val (from, to) =
            around(
                minOf(first, answered?.first ?: first),
                maxOf(
                    last,
                    answered?.last ?: last,
                ),
            )
        val events =
            try {
                session.client.getEvents(athleteId, from, to)
            } catch (e: IntervalsApiException) {
                return SpanWriteResult.Unconfirmed("$NOT_CHECKED_SAVE${e.message}", answered)
            }
        val event = events.firstOrNull { it.id == written.id } ?: return SpanWriteResult.Unconfirmed(NOT_FOUND_BACK, answered)
        val span = EventSpans.spans(listOf(DtoMapping.event(event))).singleOrNull()
        val differs = span?.let { differences(it, fields) } ?: listOf(TYPE)
        return if (span != null && differs.isEmpty()) {
            SpanWriteResult.Saved(span)
        } else {
            SpanWriteResult.Unconfirmed("$DIFFERS${differs.joinToString()}.", span ?: answered)
        }
    }

    /** Which written fields [span] holds otherwise than [fields] (AC 29). */
    private fun differences(
        span: CalendarSpan,
        fields: SpanFields,
    ): List<String> =
        listOfNotNull(
            TYPE.takeIf { span.kind.name != fields.category.name },
            DATES.takeIf { span.first != fields.first || span.last != fields.last },
            NAME.takeIf { span.name != fields.name },
            AVAILABILITY.takeIf { span.availability != fields.availability },
            CAP.takeIf { fields.availability == Availability.LIMITED && span.capSec != fields.cap },
            NOTE.takeIf { span.note?.trim().orEmpty() != fields.note.orEmpty() },
            REPORT_MARKER.takeIf {
                if (fields.activeInjuryReport) {
                    !span.activeInjuryReport
                } else {
                    fields.externalId != null &&
                        InjuryCalendarReport.isReport(fields.externalId) &&
                        span.externalId != fields.externalId
                }
            },
        )

    /**
     * [fields] as the body sent: the covered days with an exclusive midnight end (D3), the availability always, the cap
     * only for LIMITED with one; an [update] clears a cap with JSON null and a note with "" (AC 20–22, 36, 37).
     */
    private fun body(
        fields: SpanFields,
        update: Boolean,
    ) = AvailabilityEventDto(
        category = fields.category,
        startDateLocal = "${fields.first}$MIDNIGHT",
        endDateLocal = "${fields.last.plus(1, DateTimeUnit.DAY)}$MIDNIGHT",
        name = fields.name,
        trainingAvailability = fields.availability.name,
        maxTrainingTime = fields.cap?.let(::JsonPrimitive) ?: JsonNull.takeIf { update },
        description = if (update) fields.note.orEmpty() else fields.note,
        externalId = fields.externalId,
    )

    companion object {
        const val COULD_NOT_READ = "Couldn't read intervals.icu: "
        const val COULD_NOT_SAVE = "Couldn't save: "
        const val COULD_NOT_REMOVE = "Couldn't delete: "
        const val NOT_FOUND_BACK = "Saved, but it wasn't found when read back."
        const val NOT_CHECKED_SAVE = "Saved, but it couldn't be read back: "
        const val NOT_CHECKED = "Deleted, but it couldn't be read back: "
        const val STILL_THERE = "Couldn't delete: it was still there when read back."
        const val DIFFERS = "Saved, but intervals.icu shows it differently: "
        const val NOT_A_SPAN = "Only sick, injured and holiday entries can be changed here."
        const val FOUND_NOT_A_SPAN =
            "It reached intervals.icu, but was changed there into something other than a sick, injured or holiday entry. Check it in intervals.icu."
        const val SPORT_LIMITS = "Has sport limits; edit it in intervals.icu."
        const val PENDING_CREATE =
            "An earlier create may still arrive. Check intervals.icu and reconcile it before retrying."
        const val NO_PENDING_CREATE = "There is no pending create to reconcile."
        const val MISSING_INTENT = "This browser write needs a stable recovery identity; no change was sent."
        const val PENDING_CHANGE = "An earlier change may still arrive. Check intervals.icu and reconcile it before retrying."
        const val NO_PENDING_CHANGE = "There is no pending change to reconcile."

        /**
         * How many days before and after an event's own days a read for it by id reaches (SEC-2): an event moved or stored
         * up to a year off its days is still found, as the app finds a span begun up to a year before what it reads.
         */
        const val ID_MARGIN_DAYS = EventSpans.READ_LOOKBACK_DAYS

        /** The read-back's names for what differs (AC 29). */
        const val TYPE = "type"
        const val DATES = "dates"
        const val NAME = "name"
        const val AVAILABILITY = "availability"
        const val CAP = "cap"
        const val NOTE = "note"
        const val REPORT_MARKER = "injury report marker"

        /** The time of day every span event starts and ends at: the covered days are whole days (D3). */
        private const val MIDNIGHT = "T00:00:00"
    }
}
