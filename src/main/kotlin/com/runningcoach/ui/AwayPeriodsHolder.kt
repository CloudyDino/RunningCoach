package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SECONDS_PER_MINUTE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.toJavaLocalDate
import java.time.LocalDate

/**
 * A stored away period as Settings lists it: its [span], as every consumer reads the period, with its [dates] and
 * availability [label]. [index] is its place in the stored list, which an edit touches; [id] is its stable id
 * ([AwayPeriodRecord.stableId]), by which a delete removes that period alone, even beside an identical one or after
 * another delete moved it in the list (SEC-4).
 */
data class AwayPeriodRow(
    val index: Int,
    val span: CalendarSpan,
    val dates: String,
    val label: String,
    val id: String,
)

/** The away period being added, or edited when [index] is set; [maxMinutes] and [note] are the typed text. */
data class AwayPeriodDraft(
    val index: Int? = null,
    val first: LocalDate? = null,
    val last: LocalDate? = null,
    val availability: Availability = Availability.UNAVAILABLE,
    val maxMinutes: String = "",
    val note: String = "",
) {
    /** Whether the max minutes field applies: only a Limited period has a cap (AC 5). */
    val maxMinutesEnabled: Boolean get() = availability == Availability.LIMITED
}

/** The selected athlete's away periods, sorted by first then last day, and the open form, if any. */
data class AwayPeriodsState(
    val rows: List<AwayPeriodRow> = emptyList(),
    val draft: AwayPeriodDraft? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val error: String? = null,
)

/**
 * The selected athlete's away periods in the preferences, as Settings → Time off and injuries lists, edits and deletes
 * them. [onChanged] runs after each stored change for the athlete still selected, so the plan builder and the analysis,
 * which read the periods on other tabs, follow them (AC 15, 16).
 */
class AwayPeriodsHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val onChanged: () -> Unit = {},
) {
    private val mutableState = MutableStateFlow(AwayPeriodsState())
    val state: StateFlow<AwayPeriodsState> = mutableState.asStateFlow()

    private val loads = LoadRunner(scope, session) { _, error -> mutableState.update { it.copy(error = error) } }

    /** The write in progress; a save or delete while it runs returns it rather than writing twice. */
    private var write: Job? = null

    init {
        session.onAthleteChange(scope) {
            // The previous athlete's periods and open form never apply to the new selection.
            mutableState.value = AwayPeriodsState()
            load()
        }
    }

    /** Reads the selected athlete's away periods. */
    fun load(): Job =
        loads.launch {
            val athleteId = session.selectedAthleteId.value
            val periods = session.services.prefsIo("read") { it.load().settings(athleteId).awayPeriods }
            mutableState.update { it.copy(rows = rows(periods)) }
        }

    /** Opens an empty form, Unavailable preselected (AC 5). */
    fun startAdd() = mutableState.update { it.copy(draft = AwayPeriodDraft(), fieldErrors = emptyMap()) }

    /** Opens the form on [row]'s period. */
    fun startEdit(row: AwayPeriodRow) {
        val span = row.span
        val draft =
            AwayPeriodDraft(
                index = row.index,
                first = span.first.toJavaLocalDate(),
                last = span.last.toJavaLocalDate(),
                availability = span.availability,
                maxMinutes = span.capSec?.let { (it / SECONDS_PER_MINUTE).toString() }.orEmpty(),
                note = span.note.orEmpty(),
            )
        mutableState.update { it.copy(draft = draft, fieldErrors = emptyMap()) }
    }

    fun setFirst(date: LocalDate) = editDraft { it.copy(first = date) }

    fun setLast(date: LocalDate) = editDraft { it.copy(last = date) }

    fun setAvailability(availability: Availability) = editDraft { it.copy(availability = availability) }

    fun setMaxMinutes(text: String) = editDraft { it.copy(maxMinutes = text) }

    fun setNote(text: String) = editDraft { it.copy(note = text) }

    fun cancel() = mutableState.update { it.copy(draft = null, fieldErrors = emptyMap()) }

    /**
     * Stores the form's period, added at the end or in place of the edited one (AC 1, 2). Dates out of order (AC 4), or
     * a Limited period's minutes other than blank or a whole 1–600 (AC 5), show a field error and write nothing; minutes
     * are only read for Limited, and a blank note is no note.
     */
    fun save(): Job {
        val draft = state.value.draft ?: return completedJob()
        val first = draft.first
        val last = draft.last
        val minutes = draft.maxMinutes.trim().takeIf { draft.maxMinutesEnabled && it.isNotEmpty() }
        val errors =
            buildMap {
                when {
                    first == null || last == null -> put(FIELD_DATES, DATES_MISSING_MESSAGE)
                    last < first -> put(FIELD_DATES, DATES_ORDER_MESSAGE)
                }
                if (minutes != null && minutes.toIntOrNull() !in MAX_MINUTES) put(FIELD_MAX_MINUTES, MAX_MINUTES_MESSAGE)
            }
        mutableState.update { it.copy(fieldErrors = errors) }
        if (errors.isNotEmpty() || first == null || last == null) return completedJob()
        val record =
            AwayPeriodRecord(
                first = first.toString(),
                last = last.toString(),
                availability = draft.availability.name,
                maxMinutes = minutes?.toInt(),
                note = draft.note.trim().ifEmpty { null },
            )
        val index = draft.index
        // An added period gets a fresh id and an edited one keeps its own, so the calendar's open detail follows it.
        return store { periods ->
            if (index == null) {
                periods + record.copy(id = AwayPeriodRecord.newId())
            } else {
                periods.mapIndexed { i, p -> if (i == index) record.copy(id = p.stableId(i)) else p }
            }
        }
    }

    /**
     * Deletes [row]'s period by its stable id, and only that one, even beside an identical one (AC 3; availability SPEC
     * AC 66, SEC-4); one already gone leaves the others as they are.
     */
    fun delete(row: AwayPeriodRow): Job = store { periods -> periods.filterIndexed { i, p -> p.stableId(i) != row.id } }

    private fun editDraft(transform: (AwayPeriodDraft) -> AwayPeriodDraft) =
        mutableState.update { s -> s.copy(draft = s.draft?.let(transform)) }

    /**
     * Writes [transform] of the selected athlete's stored periods, then lists them and closes the form; a failure shows
     * why and keeps the form open.
     */
    private fun store(transform: (List<AwayPeriodRecord>) -> List<AwayPeriodRecord>): Job {
        write?.takeIf { it.isActive }?.let { return it }
        val athleteId = session.selectedAthleteId.value
        return scope
            .launch {
                val saved =
                    try {
                        session.services.prefsIo("use") { store ->
                            store.updateAthlete(athleteId) { it.copy(awayPeriods = transform(it.awayPeriods)) }.awayPeriods
                        }
                    } catch (e: PreferencesException) {
                        if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(error = e.message) }
                        return@launch
                    }
                if (athleteId == session.selectedAthleteId.value) {
                    mutableState.update { it.copy(rows = rows(saved), draft = null, fieldErrors = emptyMap(), error = null) }
                    onChanged()
                }
            }.also { write = it }
    }

    companion object {
        /** [AwayPeriodsState.fieldErrors] key for the first and last day. */
        const val FIELD_DATES = "dates"

        /** [AwayPeriodsState.fieldErrors] key for a Limited period's max minutes per day. */
        const val FIELD_MAX_MINUTES = "maxMinutes"

        const val DATES_MISSING_MESSAGE = "Enter the first and last day."
        const val DATES_ORDER_MESSAGE = "The last day is before the first day."
        const val MAX_MINUTES_MESSAGE = "Enter whole minutes from 1 to 600, or leave it blank."

        /** The max minutes per day a Limited period may be given (AC 5). */
        val MAX_MINUTES = 1..600

        /** [periods] as rows, by first then last day, each keeping its stored index (AC 6). */
        private fun rows(periods: List<AwayPeriodRecord>): List<AwayPeriodRow> =
            DtoMapping
                .awaySpans(periods)
                .mapIndexed { i, span -> AwayPeriodRow(i, span, dates(span), label(span), periods[i].stableId(i)) }
                .sortedWith(compareBy({ it.span.first }, { it.span.last }))

        /** [span]'s covered days as Settings lists them: one day, or its first through its last, each with its year. */
        internal fun dates(span: CalendarSpan): String =
            if (span.first == span.last) {
                span.first.toJavaLocalDate().format(Dates.weekdayDayMonthYear)
            } else {
                "${span.first.toJavaLocalDate().format(
                    Dates.weekdayDayMonthYear,
                )} – ${span.last.toJavaLocalDate().format(Dates.weekdayDayMonthYear)}"
            }

        /** The availability, with a Limited period's cap in minutes. */
        private fun label(span: CalendarSpan): String = span.availability.label(span.capSec, separator = " · ")
    }
}
