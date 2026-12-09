package com.runningcoach.ui

import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import kotlinx.datetime.LocalDate

/** What a span editor's notice says when an identical entry is on the calendar already (availability SPEC AC 26). */
internal const val ALREADY_THERE = "Already on your calendar."

/** What the calendar's drawer says once an entry was saved and read back as sent (AC 27). */
internal const val SPAN_SAVED = "Saved to intervals.icu."

/** What the editor says when the event changed in intervals.icu since it opened, which it shows again (AC 40). */
internal const val SPAN_CHANGED = "This changed in intervals.icu; check it and save again."

/** What shows once the event edited or deleted is no longer in intervals.icu (AC 41). */
internal const val SPAN_GONE = "This entry is no longer in intervals.icu."

/** What the editor says when Check again found no entry as it was sent, so Save may send it again (SEC-1). */
internal const val SPAN_NOT_THERE = "It isn't in intervals.icu as sent; check the calendar, then save again."

/** The field error for more covered days than [MAX_SPAN_DAYS] (AC 15). */
internal const val TOO_MANY_DAYS = "Keep it to 366 days or fewer."

/** The most days one entry may cover, so a year typed wrong never writes a span of years (SPEC D5). */
internal const val MAX_SPAN_DAYS = 366

/** The question a removal asks of the entry labelled [label] covering [dates] (AC 44, 66, 72). */
internal fun removalQuestion(
    label: String,
    dates: String,
): String = "Delete $label, $dates? This can't be undone."

/**
 * The span editor, open for [athleteId] as selected at selection epoch [selection], on a new entry or on the span event
 * [shown] as it opened (availability SPEC AC 10–18, 33): the typed values, the [overlaps] line, field errors, whether it
 * is [saving], and the last save's [notice] (the event changed, or the entry is there already) or [error]. [minutesTouched]
 * is set once the max minutes are typed in, so an untouched Limited cap is kept as it was (AC 38). [unconfirmed] holds a
 * new entry as sent once its save was not confirmed and no event is known to edit: Save is blocked until Check again
 * reads whether it is there (SEC-1). [intentId] is a new entry's create identity in the browser, kept across every save
 * and Check again of this editor so a create left in doubt can be found again after a reload; [externalId] is that
 * create's match key once sent, which Check again looks for even after the create settled elsewhere.
 */
data class SpanEditor(
    val athleteId: String,
    val selection: Long,
    val shown: CalendarSpan?,
    val kind: SpanKind,
    val first: LocalDate,
    val last: LocalDate,
    val availability: Availability,
    val minutes: String = "",
    val minutesTouched: Boolean = false,
    val note: String = "",
    val overlaps: String? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val saving: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val unconfirmed: SpanFields? = null,
    val intentId: String? = null,
    val externalId: String? = null,
    val activeInjuryReport: Boolean = false,
    val allowLongInjuryReportSpan: Boolean = false,
) {
    /** Whether the max minutes field applies: only a Limited entry has a cap (AC 12). */
    val maxMinutesEnabled: Boolean get() = availability == Availability.LIMITED
}

/** The confirmation of [span]'s removal, for [athleteId] at selection epoch [selection] (AC 44–48). */
data class SpanRemoval(
    val athleteId: String,
    val selection: Long,
    val span: CalendarSpan,
    val removing: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
)

/** The open editor or removal confirmation, at most one of them. */
data class SpanEditing(
    val editor: SpanEditor? = null,
    val removal: SpanRemoval? = null,
) {
    val open: Boolean get() = editor != null || removal != null
}

/** Whether this result may follow a write, after which what reads span events is out of date (availability SPEC AC 53, 75). */
internal val SpanWriteResult.mayHaveWritten: Boolean
    get() =
        this is SpanWriteResult.Saved ||
            this is SpanWriteResult.Unconfirmed ||
            this == SpanWriteResult.Removed ||
            this is SpanWriteResult.Failure

/** [span]'s covered days as the calendar's span detail shows them. */
internal fun spanDates(span: CalendarSpan): String = SpanEntry(span, span.first).dates

/**
 * The event category the editor writes for [kind]. Mapped explicitly rather than by `valueOf`, whose reflective lookup
 * of `values()` the release build's ProGuard step can strip. The editor never offers an away period.
 */
internal fun categoryOf(kind: SpanKind): AvailabilityCategory =
    when (kind) {
        SpanKind.SICK -> AvailabilityCategory.SICK
        SpanKind.INJURED -> AvailabilityCategory.INJURED
        SpanKind.HOLIDAY -> AvailabilityCategory.HOLIDAY
        SpanKind.AWAY -> error("An away period is not an intervals.icu event")
    }

/** The types an entry may take, as the editor offers them (availability SPEC AC 11). */
internal val SPAN_KINDS = listOf(SpanKind.SICK, SpanKind.INJURED, SpanKind.HOLIDAY)

/** The availabilities an entry may take, most restrictive first, as a new entry starts at Unavailable (AC 10, 11). */
internal val AVAILABILITIES = listOf(Availability.UNAVAILABLE, Availability.LIMITED, Availability.NORMAL)
