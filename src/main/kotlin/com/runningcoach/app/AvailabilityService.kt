package com.runningcoach.app

import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.AvailabilityEventDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate

/**
 * A sick, injured or holiday entry as the editor saves it (availability SPEC D12): its [category], covered days [first]
 * through [last], [availability], a LIMITED day's cap in seconds [capSec], its event [name] and its [note], null when
 * blank.
 */
data class SpanFields(
    val category: AvailabilityCategory,
    val first: LocalDate,
    val last: LocalDate,
    val availability: Availability,
    val capSec: Int?,
    val name: String,
    val note: String?,
) {
    /** The cap that is written: only a LIMITED entry has one. */
    val cap: Int? get() = capSec.takeIf { availability == Availability.LIMITED }
}

sealed interface SpanWriteResult {
    /** Written, and read back as sent: [span] is the event as intervals.icu holds it (AC 27). */
    data class Saved(
        val span: CalendarSpan,
    ) : SpanWriteResult

    /**
     * Written, but not read back as sent (AC 28, 29, SPEC-2): [message] says how; [span] is the event as last known, read
     * back or as the write answered, null when it is not known.
     */
    data class Unconfirmed(
        val message: String,
        val span: CalendarSpan?,
    ) : SpanWriteResult

    /** Removed, and read back gone (AC 48). */
    data object Removed : SpanWriteResult

    /** The same entry is on the calendar already; nothing was sent (AC 26). */
    data object AlreadyThere : SpanWriteResult

    /** The event reads differently from what was shown; nothing was sent, and [fresh] is how it reads now (AC 40, 46). */
    data class Changed(
        val fresh: CalendarSpan,
    ) : SpanWriteResult

    /** The event is no longer in intervals.icu; nothing was sent (AC 41, 46). */
    data object Gone : SpanWriteResult

    /** Nothing was sent, for [reason] (AC 42, 50, SPEC-3). */
    data class NotWritable(
        val reason: String,
    ) : SpanWriteResult

    /** A read failed before anything was sent, or the write failed and nothing is known to have landed (SPEC-1, AC 30, 47). */
    data class Failure(
        val message: String,
    ) : SpanWriteResult

    /** Another write for the athlete was in flight; nothing was sent (AC 51). */
    data object Busy : SpanWriteResult
}

/**
 * Creates, changes and removes the athlete's sick, injured and holiday events (availability SPEC F1), whoever made them:
 * each under the athlete's write lock, only after a fresh read of the athlete's events over the days succeeded and
 * showed the target as it was shown, and each followed by a GET read-back by id. The only caller of
 * `IntervalsClient.createAvailabilityEvent` and `updateAvailabilityEvent`, with one call of `IntervalsClient.deleteEvent`.
 */
class AvailabilityService(
    private val session: AthleteSession,
) {
    /**
     * Adds [fields] to [athleteId]'s calendar, as selected at selection epoch [selection] (AC 19–30): a GET of the events
     * on its days, one POST unless the same entry is there already, then a GET read-back.
     */
    suspend fun create(
        fields: SpanFields,
        athleteId: String,
        selection: Long,
    ): SpanWriteResult =
        locked(athleteId, selection) {
            val events = session.client.getEvents(athleteId, fields.first, fields.last)
            if (EventSpans.spans(events.map(DtoMapping::event)).any { differences(it, fields).isEmpty() && it.name == fields.name }) {
                return@locked SpanWriteResult.AlreadyThere
            }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE)
            val written =
                try {
                    session.client.createAvailabilityEvent(athleteId, body(fields, update = false))
                } catch (e: IntervalsApiException) {
                    return@locked SpanWriteResult.Failure("$COULD_NOT_SAVE${e.message}")
                }
            readBack(athleteId, written, fields, fields.first, fields.last)
        }

    /**
     * Changes [shown], as the editor opened it, to [fields] for [athleteId] at selection epoch [selection] (AC 35–43,
     * SPEC-3): a GET of the events over its old and new days, one PUT once it reads exactly as shown, then a GET
     * read-back over the same days. An event with sport limits set in intervals.icu is not changed here.
     */
    suspend fun update(
        shown: CalendarSpan,
        fields: SpanFields,
        athleteId: String,
        selection: Long,
    ): SpanWriteResult {
        if (!shown.canTrainSports.isNullOrEmpty()) return SpanWriteResult.NotWritable(SPORT_LIMITS)
        val from = minOf(shown.first, fields.first)
        val to = maxOf(shown.last, fields.last)
        return locked(athleteId, selection) {
            val events = session.client.getEvents(athleteId, from, to)
            unchanged(events, shown)?.let { return@locked it }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE)
            val written =
                try {
                    session.client.updateAvailabilityEvent(athleteId, shown.eventId, body(fields, update = true))
                } catch (e: IntervalsApiException) {
                    return@locked SpanWriteResult.Failure("$COULD_NOT_SAVE${e.message}")
                }
            readBack(athleteId, written, fields, from, to)
        }
    }

    /**
     * Removes [shown] from [athleteId]'s calendar at selection epoch [selection] (AC 44–48): a GET of the events on its
     * days, the event alone by id once it reads exactly as shown, then a GET read-back, which also settles a removal whose
     * answer failed.
     */
    suspend fun remove(
        shown: CalendarSpan,
        athleteId: String,
        selection: Long,
    ): SpanWriteResult =
        locked(athleteId, selection) {
            val events = session.client.getEvents(athleteId, shown.first, shown.last)
            unchanged(events, shown)?.let { return@locked it }
            if (!selected(athleteId, selection)) return@locked SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE)
            val failed =
                try {
                    session.client.deleteEvent(athleteId, shown.eventId)
                    null
                } catch (e: IntervalsApiException) {
                    e
                }
            val there =
                try {
                    session.client.getEvents(athleteId, shown.first, shown.last).any { it.id == shown.eventId }
                } catch (e: IntervalsApiException) {
                    return@locked SpanWriteResult.Failure(failed?.let { "$COULD_NOT_REMOVE${it.message}" } ?: "$NOT_CHECKED${e.message}")
                }
            when {
                !there -> SpanWriteResult.Removed
                failed != null -> SpanWriteResult.Failure("$COULD_NOT_REMOVE${failed.message}")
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
        if (!selected(athleteId, selection)) return SpanWriteResult.NotWritable(WorkoutDeleteService.OTHER_ATHLETE)
        return session.writes.runOrBusy(athleteId, SpanWriteResult.Busy) {
            try {
                block()
            } catch (e: IntervalsApiException) {
                SpanWriteResult.Failure("$COULD_NOT_READ${e.message}")
            }
        }
    }

    /** Whether [athleteId] is still selected at selection epoch [selection]. */
    private fun selected(
        athleteId: String,
        selection: Long,
    ): Boolean = session.selectedAthleteId.value == athleteId && session.selectionEpoch == selection

    /**
     * Null when [events] hold [shown] exactly as it was shown, else why nothing may be sent: it is gone, no longer a span
     * event, or reads differently (AC 40–42).
     */
    private fun unchanged(
        events: List<EventDto>,
        shown: CalendarSpan,
    ): SpanWriteResult? {
        val event = events.firstOrNull { it.id == shown.eventId } ?: return SpanWriteResult.Gone
        val fresh = EventSpans.spans(listOf(DtoMapping.event(event))).singleOrNull() ?: return SpanWriteResult.NotWritable(NOT_A_SPAN)
        return SpanWriteResult.Changed(fresh).takeIf { fresh != shown }
    }

    /**
     * The GET read-back of [written] over [from] through [to] (AC 27–29, 43): saved when it reads as [fields], else what
     * differs, or that it was not found or could not be read.
     */
    private suspend fun readBack(
        athleteId: String,
        written: EventDto,
        fields: SpanFields,
        from: LocalDate,
        to: LocalDate,
    ): SpanWriteResult {
        val answered = EventSpans.spans(listOf(DtoMapping.event(written))).singleOrNull()
        val events =
            try {
                session.client.getEvents(athleteId, from, to)
            } catch (e: IntervalsApiException) {
                return SpanWriteResult.Unconfirmed("$NOT_CHECKED_SAVE${e.message}", answered)
            }
        val event = events.firstOrNull { it.id == written.id } ?: return SpanWriteResult.Unconfirmed(NOT_FOUND_BACK, null)
        val span = EventSpans.spans(listOf(DtoMapping.event(event))).singleOrNull()
        val differs = span?.let { differences(it, fields) } ?: listOf(TYPE)
        return if (span != null && differs.isEmpty()) {
            SpanWriteResult.Saved(span)
        } else {
            SpanWriteResult.Unconfirmed("$DIFFERS${differs.joinToString()}.", span)
        }
    }

    /** Which of type, dates, availability, cap (LIMITED only) and note [span] holds otherwise than [fields] (AC 29). */
    private fun differences(
        span: CalendarSpan,
        fields: SpanFields,
    ): List<String> =
        listOfNotNull(
            TYPE.takeIf { span.kind.name != fields.category.name },
            DATES.takeIf { span.first != fields.first || span.last != fields.last },
            AVAILABILITY.takeIf { span.availability != fields.availability },
            CAP.takeIf { fields.availability == Availability.LIMITED && span.capSec != fields.cap },
            NOTE.takeIf { span.note?.trim().orEmpty() != fields.note.orEmpty() },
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
        endDateLocal = "${fields.last.plusDays(1)}$MIDNIGHT",
        name = fields.name,
        trainingAvailability = fields.availability.name,
        maxTrainingTime = fields.cap?.let(::JsonPrimitive) ?: JsonNull.takeIf { update },
        description = if (update) fields.note.orEmpty() else fields.note,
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
        const val SPORT_LIMITS = "Edit this one in intervals.icu: it has sport limits set there, which the app can't keep."

        /** The read-back's names for what differs (AC 29). */
        const val TYPE = "type"
        const val DATES = "dates"
        const val AVAILABILITY = "availability"
        const val CAP = "cap"
        const val NOTE = "note"

        /** The time of day every span event starts and ends at: the covered days are whole days (D3). */
        private const val MIDNIGHT = "T00:00:00"
    }
}
