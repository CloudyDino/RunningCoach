package com.runningcoach.app

import com.runningcoach.data.EventDto
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.LooseEditCheck
import com.runningcoach.domain.LooseEditInput
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.sha256Hex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** A checked move or deletion of a calendar workout, ready to show; or why it may not be offered; or what could not be read. */
sealed interface LoosePreviewResult {
    data class Ready(
        val preview: LoosePreview,
    ) : LoosePreviewResult

    data class Disabled(
        val reason: String,
    ) : LoosePreviewResult

    data class Failure(
        val message: String,
    ) : LoosePreviewResult
}

/**
 * The move to [destination], or with none the deletion, of [athleteId]'s calendar workout [eventId], titled [title] and
 * dated [date], that is not part of a plan (DOMAIN "Moving and deleting calendar workouts"), as selected at selection
 * epoch [selection]: its [check] (hard blocks and a swap partner), the planned distance of the weeks it touches
 * ([weekVolumes]), and the calendar-workout findings it would bring ([warnings]), which only warn. [snapshotFingerprint]
 * stands for every event field it writes or restores, everything its hard blocks read and the volumes shown, so it is
 * written only while all of them read the same again.
 */
data class LoosePreview(
    val athleteId: String,
    val selection: Long,
    val eventId: Long,
    val title: String,
    val date: LocalDate,
    val destination: LocalDate?,
    val check: LooseEditCheck,
    val weekVolumes: List<MoveWeekVolume>,
    val warnings: List<MoveViolation>,
    val snapshotFingerprint: String,
) {
    /** Whether this is a deletion. */
    val delete: Boolean get() = destination == null

    /** The sessions it moves: one, or a swap's two. */
    val changes: List<MoveChange> get() = check.changes
}

sealed interface LooseSaveResult {
    /** Written, and read back as written; for a deletion, the event read back gone. */
    data class Success(
        val report: VerificationReport,
    ) : LooseSaveResult

    /** [failedCall] failed; [message] says what was written, restored, or could not be told. */
    data class Failure(
        val failedCall: String,
        val message: String,
    ) : LooseSaveResult

    /** What was read changed since the preview: nothing was sent, and [refreshedPreview] is the edit checked again. */
    data class Stale(
        val refreshedPreview: LoosePreview,
    ) : LooseSaveResult

    /** The edit may not be sent, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : LooseSaveResult

    /** Another write for the athlete was in flight; nothing was sent. */
    data object Busy : LooseSaveResult
}

/**
 * Moves and deletes the athlete's calendar workouts that are not part of a plan (DOMAIN "Moving and deleting calendar
 * workouts"): a move is one `PUT /athlete/{athlete}/events/{eventId}` of the event's date alone, a swap with another
 * such workout two, and a deletion one removal of the event by id. Each is checked again under the athlete's write lock
 * from fresh reads and sent only while they match the preview; it is read back; a failed or lost write is read once and
 * restored only while the event still holds the move. Nothing touches a plan, a folder, a workout or a plan record.
 */
class CalendarWorkoutEditService(
    private val session: AthleteSession,
    private val analysis: AnalysisService = AnalysisService(session),
) {
    /** Whether [athleteId]'s calendar workout [eventId] on [date] may be moved or deleted, and if not why. */
    suspend fun entryStatus(
        eventId: Long,
        date: LocalDate,
        athleteId: String = session.selectedAthleteId.value,
    ): MoveEntryStatus {
        if (!session.services.calendarWorkoutEdits) return MoveEntryStatus.Disabled(COMING_SOON)
        return try {
            val read = read(eventId, date, null, athleteId) ?: return MoveEntryStatus.Failure(GONE)
            val block =
                if (read.today == null) NO_TIME_ZONE else read.check.hardBlocks.firstOrNull()
            block?.let { MoveEntryStatus.Disabled(it) } ?: MoveEntryStatus.Enabled
        } catch (e: IntervalsApiException) {
            MoveEntryStatus.Failure(e.message.orEmpty())
        } catch (e: PreferencesException) {
            MoveEntryStatus.Failure(e.message.orEmpty())
        }
    }

    /**
     * The move of [eventId] from [date] to [destination], or with no destination its deletion, checked against fresh
     * reads with GET requests only; it may hold hard blocks. Its warnings come from an analysis of the calendar as read and
     * as the edit would leave it.
     */
    suspend fun preview(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
        athleteId: String = session.selectedAthleteId.value,
    ): LoosePreviewResult {
        if (!session.services.calendarWorkoutEdits) return LoosePreviewResult.Disabled(COMING_SOON)
        if (athleteId != session.selectedAthleteId.value) return LoosePreviewResult.Disabled(OTHER_ATHLETE)
        val selection = session.selectionEpoch
        return try {
            val read = read(eventId, date, destination, athleteId) ?: return LoosePreviewResult.Failure(GONE)
            LoosePreviewResult.Ready(preview(read, athleteId, selection))
        } catch (e: IntervalsApiException) {
            LoosePreviewResult.Failure(e.message.orEmpty())
        } catch (e: PreferencesException) {
            LoosePreviewResult.Failure(e.message.orEmpty())
        }
    }

    /**
     * Writes [preview]'s move, swap or deletion for [athleteId] under their write lock, once the event (and a swap's
     * partner), the destination day and everything the hard blocks read are as the preview read them; never with a hard
     * block. Warnings never stop it.
     */
    suspend fun save(
        preview: LoosePreview,
        athleteId: String = session.selectedAthleteId.value,
    ): LooseSaveResult {
        if (!session.services.calendarWorkoutEdits) return LooseSaveResult.NotWritable(COMING_SOON)
        if (preview.athleteId != athleteId || preview.selection != session.selectionEpoch) {
            return LooseSaveResult.NotWritable(OTHER_ATHLETE)
        }
        preview.check.hardBlocks
            .firstOrNull()
            ?.let { return LooseSaveResult.NotWritable(it) }
        return session.writes.runOrBusy(athleteId, LooseSaveResult.Busy) {
            try {
                saveExclusive(preview, athleteId)
            } catch (e: IntervalsApiException) {
                LooseSaveResult.Failure("${e.method} ${e.path}", "${e.message} $NOTHING_SENT")
            } catch (e: PreferencesException) {
                LooseSaveResult.Failure(PREFERENCES_CALL, "${e.message} $NOTHING_SENT")
            }
        }
    }

    /** [save] under the lock: the edit read and checked again; any difference from [preview] sends nothing. */
    private suspend fun saveExclusive(
        preview: LoosePreview,
        athleteId: String,
    ): LooseSaveResult {
        val fresh = read(preview.eventId, preview.date, preview.destination, athleteId) ?: return LooseSaveResult.NotWritable(GONE)
        fresh.check.hardBlocks
            .firstOrNull()
            ?.let { return LooseSaveResult.NotWritable(it) }
        if (fresh.fingerprint != preview.snapshotFingerprint) return LooseSaveResult.Stale(preview(fresh, athleteId, preview.selection))
        val today = checkNotNull(fresh.today) { "An edit with no hard block has the athlete's today" }
        return if (preview.destination == null) {
            remove(fresh.event, today, athleteId, preview.selection)
        } else {
            move(fresh, athleteId, preview.selection)
        }
    }

    /**
     * Deletes [event] by id, unless another athlete was selected since the preview; then, answered or not, reads whether
     * it is gone on any date of the deletion's read (ten years either side of [today] and its date), so one moved since
     * is not taken as gone. It is never sent again: a read that cannot tell says so.
     */
    private suspend fun remove(
        event: EventDto,
        today: LocalDate,
        athleteId: String,
        selection: Long,
    ): LooseSaveResult {
        if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != selection) {
            return LooseSaveResult.NotWritable(OTHER_ATHLETE)
        }
        val call = "Removing event ${event.id} from /athlete/$athleteId/events"
        // Once sent, the deletion cannot be taken back, so its read finishes even once cancelled.
        return withContext(NonCancellable) {
            val failed =
                try {
                    session.client.deleteEvent(athleteId, event.id)
                    null
                } catch (e: IntervalsApiException) {
                    e
                }
            val date = DtoMapping.event(event).date
            val left =
                try {
                    session.client
                        .getEvents(
                            athleteId,
                            minOf(date, today).minusYears(FUTURE_EVENT_YEARS),
                            maxOf(date, today).plusYears(FUTURE_EVENT_YEARS),
                        ).any { it.id == event.id }
                } catch (e: IntervalsApiException) {
                    return@withContext LooseSaveResult.Failure(call, "$NOT_KNOWN (${(failed ?: e).message})")
                }
            when {
                !left ->
                    LooseSaveResult.Success(
                        VerificationReport(listOf(CheckResult(REMOVED_CHECK, CheckStatus.PASS, "event ${event.id} gone"))),
                    )
                failed != null -> LooseSaveResult.Failure(call, "$call failed (${failed.message}). The workout is still on your calendar.")
                else -> LooseSaveResult.Failure(call, STILL_THERE)
            }
        }
    }

    /**
     * Writes [read]'s move: the event's date, then a swap partner's, each a PUT of its start (and end) date alone at the
     * same time of day. A PUT that fails, or whose answer is lost, is read once, and it and those before it are restored
     * only while each still holds its move; one the read cannot find is left as uncertain, never sent again. Once every
     * PUT landed they are read back, and one that differs restores them as a failure does.
     */
    private suspend fun move(
        read: Read,
        athleteId: String,
        selection: Long,
    ): LooseSaveResult {
        val partner = read.partner
        val writes =
            read.check.changes.map { change ->
                val dto = if (change.workoutId == read.event.id) read.event else checkNotNull(partner)
                DateWrite(athleteId, dto, change.from, change.to)
            }
        val written = mutableListOf<DateWrite>()
        var sending: DateWrite? = null
        try {
            for (write in writes) {
                // Another athlete selected since the preview: what this move wrote is restored and the rest never sent.
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != selection) {
                    return restored(write.call, "${write.call} was not sent: $SWITCHED", written)
                }
                sending = write
                try {
                    session.client.updateEvent(athleteId, write.eventId, write.body)
                } catch (e: IntervalsApiException) {
                    sending = null
                    val maybe = if (e.mayHaveLanded) listOf(write) else emptyList()
                    return restored(write.call, "${write.call} failed (${e.message}).", written + maybe)
                }
                sending = null
                written += write
            }
        } catch (e: Throwable) {
            // Cancelled, or stopped by anything but a failed call: what it may have written is restored before the lock goes.
            val failure =
                withContext(NonCancellable) {
                    restored(
                        sending?.call ?: writes.first().call,
                        "The move stopped (${e::class.simpleName}).",
                        written + listOfNotNull(sending),
                    )
                }
            session.services.logger("Calendar workout move stopped: ${failure.message}")
            throw e
        }
        return readBack(writes, athleteId)
    }

    /**
     * The GET-only read-back of [writes]: each event on its new date with its time of day, name, description, type and
     * category as read before, and still no plan link. A read that fails leaves the move written and unverified; one
     * that differs restores it.
     */
    private suspend fun readBack(
        writes: List<DateWrite>,
        athleteId: String,
    ): LooseSaveResult {
        val readCall = "GET /athlete/$athleteId/events"
        val back =
            try {
                withContext(NonCancellable) { session.client.getEvents(athleteId, writes.minOf { it.first }, writes.maxOf { it.last }) }
            } catch (e: IntervalsApiException) {
                return LooseSaveResult.Failure(readCall, "The move was written, but $readCall failed (${e.message}), so it is unverified.")
            }
        val differing = writes.filterNot { w -> back.firstOrNull { it.id == w.eventId }?.let(w::readsBackAsWritten) == true }
        if (differing.isEmpty()) {
            return LooseSaveResult.Success(VerificationReport(writes.map { CheckResult(MOVED_CHECK, CheckStatus.PASS, it.after) }))
        }
        val head = "${differing.joinToString { "Event ${it.eventId}" }} did not read back as written."
        return withContext(NonCancellable) { restored(readCall, head, writes) }
    }

    /**
     * [failedCall] failed, or was not sent, as [head] says: each of [written] read once and restored, last first, to the
     * end even once cancelled, only while it still holds its move; one changed since, unread or whose restore failed is
     * named, so the user knows what to check.
     */
    private suspend fun restored(
        failedCall: String,
        head: String,
        written: List<DateWrite>,
    ): LooseSaveResult.Failure {
        val outcomes = withContext(NonCancellable) { written.reversed().map { it to restore(it) } }
        val sentences =
            outcomes.map { (w, outcome) ->
                when (outcome) {
                    Restore.RESTORED -> "Restored ${w.label} to ${formatDisplayDate(w.from)}."
                    Restore.UNCHANGED -> "${w.label.cap()} was not moved."
                    Restore.CHANGED_SINCE -> "${w.label.cap()} changed since it was written, so it was left; check it in intervals.icu."
                    Restore.FAILED -> "Restoring ${w.label} failed, so it stays on ${formatDisplayDate(
                        w.to,
                    )}; move it back in intervals.icu."
                    Restore.UNREAD -> "Couldn't tell whether ${w.label} moved; check it in intervals.icu."
                }
            }
        val tail = if (written.isEmpty()) " $NOTHING_SENT" else " " + sentences.joinToString(" ")
        return LooseSaveResult.Failure(failedCall, head + tail)
    }

    /** [write]'s event read once, and restored to its date only while it holds the move. */
    private suspend fun restore(write: DateWrite): Restore {
        val now =
            try {
                session.client.getEvents(write.athleteId, write.first, write.last).firstOrNull { it.id == write.eventId }
            } catch (e: IntervalsApiException) {
                return Restore.UNREAD
            }
        return when {
            now != null && now.startDateLocal == write.body.startDateLocal && now.planFolderId == null && now.planWorkoutId == null ->
                if (runCatchingApi { session.client.updateEvent(write.athleteId, write.eventId, write.original) } != null) {
                    Restore.RESTORED
                } else {
                    Restore.FAILED
                }
            now != null && now.startDateLocal == write.original.startDateLocal -> Restore.UNCHANGED
            else -> Restore.CHANGED_SINCE
        }
    }

    private enum class Restore { RESTORED, UNCHANGED, CHANGED_SINCE, FAILED, UNREAD }

    private fun String.cap() = replaceFirstChar { it.uppercase() }

    /**
     * One event's move from [from] to [to] for [athleteId], as [event] was read: [body] sends its start, and its end when
     * it has one, the same days later at the same time of day, and nothing else; [original] puts them back.
     */
    private class DateWrite(
        val athleteId: String,
        val event: EventDto,
        val from: LocalDate,
        val to: LocalDate,
    ) {
        val eventId: Long get() = event.id
        private val shift = ChronoUnit.DAYS.between(from, to)
        val body =
            EventUpdateDto(shifted(event.startDateLocal, shift), event.endDateLocal?.let { shifted(it, shift) }, null, null, null, null)
        val original = EventUpdateDto(event.startDateLocal, event.endDateLocal, null, null, null, null)
        val call = "PUT /athlete/$athleteId/events/${event.id}"
        val label = "event ${event.id} (${event.name.orEmpty()})"
        val after = "${event.name.orEmpty()} on ${formatDisplayDate(to)}"
        val first: LocalDate get() = minOf(from, to)
        val last: LocalDate get() = maxOf(from, to)

        /** Whether [back] is this event moved and otherwise as it was read. */
        fun readsBackAsWritten(back: EventDto): Boolean =
            back.startDateLocal == body.startDateLocal &&
                back.endDateLocal == body.endDateLocal &&
                back.name == event.name &&
                back.description == event.description &&
                back.type == event.type &&
                back.category == event.category &&
                back.planFolderId == null &&
                back.planWorkoutId == null
    }

    /**
     * What an edit is checked from: the [event] as read on its date, a swap's [partner], the athlete's [today] (null
     * without a valid time zone), the [check] and [weekVolumes] made from them, the [events] read, and the [fingerprint]
     * of it all.
     */
    private class Read(
        val event: EventDto,
        val partner: EventDto?,
        val destination: LocalDate?,
        val today: LocalDate?,
        val check: LooseEditCheck,
        val weekVolumes: List<MoveWeekVolume>,
        val events: List<CalendarEvent>,
        val fingerprint: String,
    )

    /**
     * [athleteId]'s event [eventId] on [date] and what its move to [destination], or deletion, is checked against, read
     * now: today in their own time zone and whether they have run today, their events over the weeks of [date] and
     * [destination], and the events the applied plan's record maps to its moved workouts. Null when the event is not on
     * [date].
     */
    private suspend fun read(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
        athleteId: String,
    ): Read? {
        val planDto = session.trainingPlan(athleteId)
        val today = session.athleteToday(planDto)
        val dates = listOfNotNull(date, destination)
        val first = mondayOnOrBefore(dates.min())
        val last = mondayOnOrBefore(dates.max()).plusDays(DAYS_IN_WEEK - 1)
        val raw = session.client.getEvents(athleteId, first, last)
        val events = raw.map(DtoMapping::event)
        val dto = raw.firstOrNull { it.id == eventId && DtoMapping.event(it).date == date } ?: return null
        val event = DtoMapping.event(dto)
        val prefs = session.services.prefsIo("read") { it.load() }
        val applied = planDto.trainingPlanId
        val record = applied?.let { prefs.plans[it.toString()] }
        val planned = MovedEvents.of(record, applied, session.ownerId, athleteId, events).keys
        val ranToday = today != null && today in dates && session.ranToday(today, athleteId)
        val check = LooseEdits.check(LooseEditInput(event, destination, events, planned, today, ranToday))
        val partner = check.partner?.let { p -> raw.first { it.id == p.id } }
        val volumes = LooseEdits.weekVolumes(events, check.changes, event.takeIf { destination == null })
        // Everything a write sends or restores, every input of its hard blocks and the volumes shown.
        val days = raw.filter { e -> dates.any { DtoMapping.event(e).let { c -> it in c.date..c.lastDate } } }.sortedBy { it.id }
        val fingerprint =
            sha256Hex(
                listOf(
                    athleteId,
                    dto,
                    partner,
                    days,
                    planned.filter { id ->
                        days.any { it.id == id }
                    },
                    today,
                    ranToday,
                    check,
                    volumes,
                ).joinToString("\n"),
            )
        return Read(dto, partner, destination, today, check, volumes, events, fingerprint)
    }

    /** [read] as a preview for [athleteId] at [selection], with the findings an analysis says the edit brings. */
    private suspend fun preview(
        read: Read,
        athleteId: String,
        selection: Long,
    ): LoosePreview {
        val event = DtoMapping.event(read.event)
        val warnings =
            if (read.check.hardBlocks.isEmpty()) {
                val edit = edited(event.id, read.check.changes, delete = read.destination == null)
                val (before, after) = analysis.calendarSuggestions(listOf(edit))
                LooseEdits.newFindings(before, after)
            } else {
                emptyList()
            }
        return LoosePreview(
            athleteId,
            selection,
            event.id,
            event.name,
            event.date,
            read.destination,
            read.check,
            read.weekVolumes,
            warnings,
            read.fingerprint,
        )
    }

    /** The athlete's events as the edit would leave them: [changes]' events on their new dates, or [eventId] gone. */
    private fun edited(
        eventId: Long,
        changes: List<MoveChange>,
        delete: Boolean,
    ): (List<CalendarEvent>) -> List<CalendarEvent> =
        { events ->
            if (delete) {
                events.filter { it.id != eventId }
            } else {
                val to = changes.associate { it.workoutId to it.to }
                events.map { e ->
                    to[e.id]?.let { d -> e.copy(date = d, lastDate = e.lastDate.plusDays(ChronoUnit.DAYS.between(e.date, d))) }
                        ?: e
                }
            }
        }

    companion object {
        private const val DAYS_IN_WEEK = 7L
        private const val DATE_LENGTH = 10

        /** [local], a `YYYY-MM-DDThh:mm:ss` date-time, [days] later at the same time of day. */
        private fun shifted(
            local: String,
            days: Long,
        ): String = LocalDate.parse(local.take(DATE_LENGTH)).plusDays(days).toString() + local.drop(DATE_LENGTH)

        /** Why the browser offers no move or deletion of a calendar workout yet (web SPEC "Calendar workouts"). */
        const val COMING_SOON = "Coming soon in the browser: move and delete this workout in the desktop app or intervals.icu."
        const val NO_TIME_ZONE = "Set your time zone in intervals.icu to move or delete workouts."
        const val GONE = "This workout is no longer on your calendar on that day; refresh the calendar."
        const val OTHER_ATHLETE = "This was opened for another athlete; open it again."
        const val NOTHING_SENT = "Nothing was changed."
        const val NOT_KNOWN = "Couldn't tell whether the workout was deleted; refresh the calendar to see."
        const val STILL_THERE = "The workout is still on your calendar; check it in intervals.icu."
        const val SWITCHED = "another athlete was selected during the save."

        /** The read-back checks of a move and a deletion. */
        const val MOVED_CHECK = "calendar-move"
        const val REMOVED_CHECK = "calendar-delete"
    }
}
