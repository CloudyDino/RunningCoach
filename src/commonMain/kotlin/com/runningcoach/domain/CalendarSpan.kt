package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable

/**
 * A SICK, INJURED or HOLIDAY event's covered days, or a preferences away period's, [first] through [last] inclusive;
 * [note] is its description. [availability], [capSec] and [canTrainSports] are its training availability (SPEC D12).
 */
@Serializable
data class CalendarSpan(
    val eventId: Long,
    val kind: SpanKind,
    val first: LocalDate,
    val last: LocalDate,
    val name: String,
    val note: String?,
    val availability: Availability = Availability.UNAVAILABLE,
    val capSec: Int? = null,
    val canTrainSports: List<String>? = null,
    val externalId: String? = null,
) {
    /** [availability] as it applies to running (AC 12). */
    val effectiveAvailability: Availability get() = AvailabilityRules.effective(availability, canTrainSports)

    /** Whether the span is an illness that stops training: SICK or INJURED and UNAVAILABLE (AC 17, 18). */
    val stopsTraining: Boolean get() = kind.illness && effectiveAvailability == Availability.UNAVAILABLE

    /** Whether the span restricts training on its days: LIMITED or UNAVAILABLE (AC 15, 16, 19). */
    val restricts: Boolean get() = effectiveAvailability != Availability.NORMAL

    /** How the calendar names the span after its category: the event's name, or an away period's note, as it has no name. */
    val labelName: String? get() = if (kind == SpanKind.AWAY) note else name

    /**
     * Whether planned workouts on the span's days show dimmed: an illness span that restricts training, LIMITED or
     * UNAVAILABLE (SPEC AC 20). A NORMAL illness span, a holiday and an away period dim nothing.
     */
    val dimsPlannedWork: Boolean get() = kind.illness && restricts

    /** How notes name the span: an away period has no event name. */
    val noteName: String get() = if (kind == SpanKind.AWAY) AWAY_NOTE_NAME else name

    /** Whether this is an unresolved report created by RunningCoach. */
    val activeInjuryReport: Boolean get() = InjuryCalendarReport.isActive(externalId)
    val injuryReportEvent: Boolean get() = InjuryCalendarReport.isReport(externalId)

    /** The shared resolution date; old resolved markers used the event's last day as an approximation. */
    val injuryResolvedOn: LocalDate?
        get() = InjuryCalendarReport.resolvedOn(externalId) ?: last.takeIf { injuryReportEvent && !activeInjuryReport }

    /** Whether [date] is one of the covered days. */
    fun covers(date: LocalDate): Boolean = date in first..last

    /** The covered days from [from] through [to], in order; none when the span lies outside them. */
    fun days(
        from: LocalDate,
        to: LocalDate,
    ): List<LocalDate> {
        val last = minOf(last, to)
        return generateSequence(maxOf(first, from)) { it.plus(1, DateTimeUnit.DAY) }.takeWhile { it <= last }.toList()
    }

    private companion object {
        const val AWAY_NOTE_NAME = "your away period"
    }
}

/** Covered ranges of multi-day calendar events. */
object EventSpans {
    /** How far before a window's start events are read, so a long span that began earlier is still seen (AC 148). */
    const val READ_LOOKBACK_DAYS = 365L

    // Which of several spans on one day comes first: INJURED, then SICK, then HOLIDAY, then AWAY, then the latest to start.
    private val KIND_ORDER = listOf(SpanKind.INJURED, SpanKind.SICK, SpanKind.HOLIDAY, SpanKind.AWAY)
    private val EVENT_KINDS = listOf(SpanKind.SICK, SpanKind.INJURED, SpanKind.HOLIDAY)
    private val PRECEDENCE = compareBy<CalendarSpan> { KIND_ORDER.indexOf(it.kind) }.thenByDescending { it.first }

    /** The [spans] covering [date], INJURED first, then SICK, then HOLIDAY, then AWAY, each kind latest start first. */
    fun covering(
        spans: List<CalendarSpan>,
        date: LocalDate,
    ): List<CalendarSpan> = spans.filter { it.covers(date) }.sortedWith(PRECEDENCE)

    /**
     * One span per SICK, INJURED or HOLIDAY event, in event order, carrying the event's training availability (AC 8,
     * 9); no event category is ever an AWAY span.
     */
    fun spans(events: List<CalendarEvent>): List<CalendarSpan> =
        events.mapNotNull { event ->
            EVENT_KINDS.firstOrNull { it.name == event.category }?.let { kind ->
                CalendarSpan(
                    event.id,
                    kind,
                    event.date,
                    event.lastDate,
                    event.name,
                    event.description,
                    AvailabilityRules.parse(event.trainingAvailability),
                    event.maxTrainingTimeSec,
                    event.canTrainSports,
                    event.externalId,
                )
            }
        }
}

/** External-ID markers distinguish app-created reports from ordinary calendar spans and resolved reports. */
object InjuryCalendarReport {
    private const val PREFIX = "runningcoach:injury:v1:"
    private const val ACTIVE = "${PREFIX}active:"
    private const val RESOLVED = "${PREFIX}resolved:"

    /** Reports older than ten years are outside the shared report-history window. */
    const val MAX_REPORT_AGE_DAYS = 3650L

    fun activeId(id: String): String = ACTIVE + id

    fun resolvedId(
        id: String?,
        resolvedOn: LocalDate,
    ): String? =
        id
            ?.takeIf { it.startsWith(ACTIVE) }
            ?.let { RESOLVED + resolvedOn + ":" + it.removePrefix(ACTIVE) }

    fun isActive(id: String?): Boolean = id?.startsWith(ACTIVE) == true

    fun isReport(id: String?): Boolean = id?.startsWith(PREFIX) == true

    fun resolvedOn(id: String?): LocalDate? {
        val value = id?.takeIf { it.startsWith(RESOLVED) }?.removePrefix(RESOLVED) ?: return null
        val date = value.substringBefore(':')
        return runCatching { LocalDate.parse(date) }.getOrNull()
    }
}
