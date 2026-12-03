package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * A stored away period as Settings lists it: its [dates], availability [label] and [note]. [index] is its place in the
 * stored list, so an edit or delete touches that period alone, even beside an identical one.
 */
data class AwayPeriodRow(
    val index: Int,
    val record: AwayPeriodRecord,
    val dates: String,
    val label: String,
    val note: String?,
)

/** The away period being added, or edited when [index] is set; [maxMinutes] and [note] are the typed text. */
data class AwayPeriodDraft(
    val index: Int? = null,
    val first: LocalDate? = null,
    val last: LocalDate? = null,
    val availability: Availability = Availability.UNAVAILABLE,
    val maxMinutes: String = "",
    val note: String = "",
)

/** The selected athlete's away periods, sorted by first then last day, and the open form, if any. */
data class AwayPeriodsState(
    val rows: List<AwayPeriodRow> = emptyList(),
    val draft: AwayPeriodDraft? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val error: String? = null,
)

/** Settings → Away periods: lists, adds, edits and deletes the selected athlete's away periods in the preferences. */
class AwayPeriodsHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(AwayPeriodsState())
    val state: StateFlow<AwayPeriodsState> = mutableState.asStateFlow()

    private val loads = LoadRunner(scope) { _, error -> mutableState.update { it.copy(error = error) } }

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
            val periods =
                session.services.prefsIo("read") {
                    it
                        .load()
                        .athletes[athleteId]
                        ?.awayPeriods
                        .orEmpty()
                }
            mutableState.update { it.copy(rows = rows(periods)) }
        }

    /** Opens an empty form, Unavailable preselected (AC 5). */
    fun startAdd() = mutableState.update { it.copy(draft = AwayPeriodDraft(), fieldErrors = emptyMap()) }

    /** Opens the form on [row]'s period. */
    fun startEdit(row: AwayPeriodRow) {
        val r = row.record
        val draft =
            AwayPeriodDraft(
                index = row.index,
                first = LocalDate.parse(r.first),
                last = LocalDate.parse(r.last),
                availability = Availabilities.parse(r.availability),
                maxMinutes = r.maxMinutes?.toString().orEmpty(),
                note = r.note.orEmpty(),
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
        val limited = draft.availability == Availability.LIMITED
        val minutes = draft.maxMinutes.trim().takeIf { limited && it.isNotEmpty() }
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
        return store { periods -> if (index == null) periods + record else periods.mapIndexed { i, p -> if (i == index) record else p } }
    }

    /** Deletes the period the form edits, and only that one (AC 3). */
    fun delete(): Job {
        val index = state.value.draft?.index ?: return completedJob()
        return store { periods -> periods.filterIndexed { i, _ -> i != index } }
    }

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
                            store
                                .update { p -> p.withAthlete(athleteId) { it.copy(awayPeriods = transform(it.awayPeriods)) } }
                                .athletes
                                .getValue(athleteId)
                                .awayPeriods
                        }
                    } catch (e: PreferencesException) {
                        if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(error = e.message) }
                        return@launch
                    }
                if (athleteId == session.selectedAthleteId.value) {
                    mutableState.update { it.copy(rows = rows(saved), draft = null, fieldErrors = emptyMap(), error = null) }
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

        /** How the list and the form name [availability]. */
        fun availabilityName(availability: Availability): String =
            when (availability) {
                Availability.UNAVAILABLE -> "Unavailable"
                Availability.LIMITED -> "Limited"
                Availability.NORMAL -> "Available"
            }

        /** [periods] as rows, by first then last day, each keeping its stored index (AC 6). */
        private fun rows(periods: List<AwayPeriodRecord>): List<AwayPeriodRow> =
            periods
                .mapIndexed { i, record ->
                    val first = LocalDate.parse(record.first)
                    val last = LocalDate.parse(record.last)
                    val dates =
                        if (first == last) {
                            first.format(Dates.dayMonthYear)
                        } else {
                            "${first.format(Dates.dayMonthYear)} – ${last.format(Dates.dayMonthYear)}"
                        }
                    val availability = Availabilities.parse(record.availability)
                    val cap = record.maxMinutes?.takeIf { availability == Availability.LIMITED }
                    val label = availabilityName(availability) + (cap?.let { " · ≤ $it min" } ?: "")
                    Triple(first, last, AwayPeriodRow(i, record, dates, label, record.note))
                }.sortedWith(compareBy({ it.first }, { it.second }))
                .map { it.third }
    }
}
