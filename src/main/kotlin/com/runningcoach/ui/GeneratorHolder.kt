package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.methodFor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters

/** The ceiling as the user typed it, in a display unit of [perUnit] metres or seconds. */
data class TypedCeiling(
    val text: String,
    val perUnit: Double,
)

/**
 * The generator form for the selected athlete. Dates are `YYYY-MM-DD` text; [ceilingInput] is in the method's volume
 * unit (metres for Daniels, seconds for Singles), and [typedCeiling] is the same value as typed in a display unit;
 * [recentRuns] are the lookback's runs, newest first.
 */
data class GeneratorState(
    val loading: Boolean = false,
    val error: String? = null,
    val method: MethodId = MethodId.DANIELS,
    val name: String = "",
    val raceDate: String = "",
    val raceDistanceM: Double = MARATHON_M,
    val startDate: String = "",
    val runsPerWeek: Int = 5,
    val unavailableDays: Set<DayOfWeek> = emptySet(),
    val longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
    val ceilingInput: String = "",
    val typedCeiling: TypedCeiling? = null,
    val hardEffortIds: Set<String> = emptySet(),
    val candidates: List<AnchorCandidate> = emptyList(),
    val recentRuns: List<RunActivity> = emptyList(),
    val selectedAnchor: AnchorCandidate? = null,
    val validation: PlanValidation? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val preview: GeneratedPlan? = null,
    val replacePrompt: ReplaceInfo? = null,
    val result: CreateResult? = null,
    val writing: Boolean = false,
)

/**
 * Builds a plan for the selected athlete from the form, anchors and volume ceiling. Loading and previewing only read
 * from intervals.icu (AC 81); plan validation and generation run on [compute], never on the UI thread.
 */
class GeneratorHolder(
    private val session: AthleteSession,
    private val writer: PlanWriter,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow(GeneratorState())
    val state: StateFlow<GeneratorState> = mutableState.asStateFlow()
    private val loads =
        LoadRunner(scope) { loading, error ->
            // A load never hides the shown write's error; both are listed.
            val text = listOfNotNull(error, shownWrite?.error).joinToString("\n").ifEmpty { null }
            mutableState.update { it.copy(loading = loading, error = text) }
        }

    /** The selected athlete's stored settings and today, as of the last [load]; [today] is null until one completes. */
    private var settings = AthleteSettings()
    private var today: LocalDate? = null

    /** Bumped whenever the preview inputs or the athlete change, so a preview computed for older inputs is dropped. */
    private var inputVersion = 0L

    /**
     * The open replace prompt: confirming writes exactly this plan, for this athlete, replacing only this plan id, and
     * only while the inputs are still at [inputVersion].
     */
    private class PendingReplace(
        val plan: GeneratedPlan,
        val athleteId: String,
        val planId: Long,
        val inputVersion: Long,
    )

    private var pendingReplace: PendingReplace? = null

    /** A finished write's result or error text, always shown under [athleteId] and never under another athlete. */
    private class WriteOutcome(
        val athleteId: String,
        val result: CreateResult?,
        val error: String?,
    )

    /** The outcome on screen now, until an edit, preview or new write dismisses it. */
    private var shownWrite: WriteOutcome? = null

    /** Outcomes of athletes not selected now, shown when each is selected again. */
    private val unseenWrites = mutableMapOf<String, WriteOutcome>()

    /** The latest ceiling text typed for an athlete and unit; [editId] orders it against pending saves. */
    private class CeilingDraft(
        val input: String,
        val editId: Long,
    )

    /** Ceiling text typed for each athlete and unit, which wins over the stored value, even while blank or invalid. */
    private val ceilingDrafts = mutableMapOf<Pair<String, VolumeUnit>, CeilingDraft>()

    /** Serializes ceiling saves; only the latest edit per athlete and volume unit is written, and only when valid. */
    private val ceilingSaves = Mutex()
    private var ceilingEdits = 0L

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }
                .collect { writing -> mutableState.update { it.copy(writing = writing) } }
        }
        session.onAthleteChange(scope) {
            // The previous athlete's anchors and ceiling never apply to the new selection; its write outcome waits for it.
            val selected = session.selectedAthleteId.value
            shownWrite?.takeIf { it.athleteId != selected }?.let { unseenWrites[it.athleteId] = it }
            val outcome = shownWrite?.takeIf { it.athleteId == selected } ?: unseenWrites.remove(selected)
            shownWrite = outcome
            mutableState.update { GeneratorState(writing = it.writing, result = outcome?.result, error = outcome?.error) }
            settings = AthleteSettings()
            today = null
            inputVersion++
            pendingReplace = null
            load()
        }
    }

    /**
     * Reads the selected athlete's [LOOKBACK_WEEKS] weeks of activities (race and hard-effort runs with their intervals)
     * and stored settings, then sets the anchor candidates, default anchor, default start date and the ceiling: the
     * stored value for the method's unit, else the best completed week (AC 82).
     */
    fun load(): Job =
        loads.launch {
            val athleteId = session.selectedAthleteId.value
            val day = session.today()
            val stored = readSettings(athleteId)
            // From the Monday of the oldest week the default ceiling counts, so that week is complete.
            val from = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(LOOKBACK_WEEKS.toLong())
            val listed = session.activities(from, day)
            val detailIds = listed.filter { it.race || it.id in stored.hardEffortActivityIds }.map { it.id }.toSet()
            val activities = if (detailIds.isEmpty()) listed else session.activities(from, day, detailIds)
            settings = stored
            today = day
            val runs = activities.filter { it.type in RUN_TYPES }.sortedByDescending { it.startDateLocal }
            val candidates = candidatesFor(runs, stored, day)
            inputVersion++
            // The anchors and ceiling may have changed, so an open replace prompt for the old preview is void.
            pendingReplace = null
            mutableState.update {
                it.copy(
                    preview = null,
                    validation = null,
                    replacePrompt = null,
                    recentRuns = runs,
                    hardEffortIds = stored.hardEffortActivityIds,
                    candidates = candidates,
                    selectedAnchor = AnchorSelector.defaultAnchor(candidates),
                    startDate = it.startDate.ifBlank { PlanRequestValidator.defaultStartDate(day).toString() },
                    ceilingInput = ceilingFor(athleteId, it.method, runs, stored, day),
                    typedCeiling = null,
                )
            }
        }

    fun setMethod(method: MethodId) =
        edit {
            val day = today
            val ceiling = if (day == null) "" else ceilingFor(session.selectedAthleteId.value, method, it.recentRuns, settings, day)
            it.copy(method = method, ceilingInput = ceiling, typedCeiling = null)
        }

    fun setName(name: String) = edit { it.copy(name = name) }

    fun setRaceDate(date: String) = edit { it.copy(raceDate = date) }

    fun setRaceDistance(distanceM: Double) = edit { it.copy(raceDistanceM = distanceM) }

    fun setStartDate(date: String) = edit { it.copy(startDate = date) }

    fun setRunsPerWeek(runs: Int) = edit { it.copy(runsPerWeek = runs) }

    fun toggleUnavailableDay(day: DayOfWeek) =
        edit { it.copy(unavailableDays = if (day in it.unavailableDays) it.unavailableDays - day else it.unavailableDays + day) }

    fun setLongRunDay(day: DayOfWeek) = edit { it.copy(longRunDay = day) }

    fun selectAnchor(anchor: AnchorCandidate) = edit { it.copy(selectedAnchor = anchor) }

    /**
     * Sets the ceiling text and, when it is a positive number, stores it for the selected athlete in the method's unit
     * (AC 82); other athletes keep their own. Saves wait [CEILING_SAVE_DELAY_MS] and run one at a time, and a save
     * superseded by a later valid edit is skipped, so typing writes the file once and the last edit always wins.
     */
    fun setCeiling(input: String): Job {
        edit { it.copy(ceilingInput = input, typedCeiling = null) }
        val athleteId = session.selectedAthleteId.value
        val unit = methodFor(state.value.method).volumeUnit
        val editId = ++ceilingEdits
        ceilingDrafts[athleteId to unit] = CeilingDraft(input, editId)
        val value = input.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return Job().apply { complete() }
        return scope.launch {
            delay(CEILING_SAVE_DELAY_MS)
            ceilingSaves.withLock {
                if (ceilingDrafts[athleteId to unit]?.editId != editId) return@launch
                updateSettings(athleteId) {
                    when (unit) {
                        VolumeUnit.DISTANCE_M -> it.copy(volumeCeilingMeters = value)
                        VolumeUnit.TIME_SEC -> it.copy(volumeCeilingSeconds = value)
                    }
                }
            }
        }
    }

    /**
     * Sets the ceiling from [text] typed in a display unit of [perUnit] metres (distance plans) or seconds (time plans):
     * a number is converted and saved as [setCeiling] does; the text is kept as typed for [GeneratorState.ceilingText].
     */
    fun setCeilingIn(
        text: String,
        perUnit: Double,
    ): Job {
        val job = setCeiling(text.trim().toDoubleOrNull()?.let { formatDecimal(it * perUnit) } ?: text)
        mutableState.update { it.copy(typedCeiling = TypedCeiling(text, perUnit)) }
        return job
    }

    /** Marks or unmarks run [activityId] as a hard effort for the selected athlete, then reloads the anchors. */
    fun toggleHardEffort(activityId: String): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val updated =
                updateSettings(athleteId) {
                    val ids = it.hardEffortActivityIds
                    it.copy(hardEffortActivityIds = if (activityId in ids) ids - activityId else ids + activityId)
                }
            if (updated && athleteId == session.selectedAthleteId.value) load().join()
        }
    }

    /** Stores a race result entered by hand for the selected athlete and adds it to the anchor candidates. */
    fun addManualRace(
        date: LocalDate,
        distanceM: Double,
        timeSec: Double,
    ): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val record = ManualRaceRecord(date.toString(), distanceM, timeSec)
            if (!updateSettings(athleteId) { it.copy(manualRaceResults = it.manualRaceResults + record) }) return@launch
            // Another athlete's anchors are on screen now; they reload their own candidates.
            if (athleteId != session.selectedAthleteId.value) return@launch
            val day = today ?: return@launch
            val candidates = candidatesFor(state.value.recentRuns, settings, day)
            mutableState.update {
                it.copy(
                    candidates = candidates,
                    selectedAnchor = it.selectedAnchor ?: AnchorSelector.defaultAnchor(candidates),
                )
            }
        }
    }

    /**
     * Validates the form on [compute] and, when valid, generates the preview there too. Unparseable text fields and
     * the validator's errors land in [GeneratorState.fieldErrors] by `FIELD_` name. Sends no request (AC 81).
     */
    fun preview(): Job =
        scope.launch {
            shownWrite = null
            val form = state.value
            val athleteId = session.selectedAthleteId.value
            val version = inputVersion
            val day = today
            if (day == null) {
                mutableState.update { it.copy(error = NOT_LOADED_MESSAGE) }
                return@launch
            }
            val errors = mutableMapOf<String, String>()
            if (form.name.isBlank()) errors[FIELD_NAME] = "Enter a plan name."
            val raceDate = parseIsoDateOrNull(form.raceDate)
            if (raceDate == null) errors[PlanRequestValidator.FIELD_RACE_DATE] = "Enter the race date as YYYY-MM-DD."
            val startDate = form.startDate.takeIf { it.isNotBlank() }?.let(::parseIsoDateOrNull)
            if (form.startDate.isNotBlank() && startDate == null) {
                errors[PlanRequestValidator.FIELD_START_DATE] = "Enter the start date as YYYY-MM-DD."
            }
            val ceiling =
                form.ceilingInput
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.toDoubleOrNull()
            if (form.ceilingInput.isNotBlank() && ceiling == null) {
                errors[PlanRequestValidator.FIELD_VOLUME_CEILING] = "Enter the weekly volume ceiling as a number."
            }
            if (raceDate == null || errors.isNotEmpty()) {
                mutableState.update { it.copy(error = null, fieldErrors = errors, validation = null, preview = null) }
                return@launch
            }
            val method = methodFor(form.method)
            val unit = method.volumeUnit
            val reports = settings.injuryReports.map(DtoMapping::injuryReport)
            val request =
                PlanRequest(
                    name = form.name.trim(),
                    method = method,
                    anchor = form.selectedAnchor,
                    raceDate = raceDate,
                    raceDistanceM = form.raceDistanceM,
                    startDate = startDate,
                    runsPerWeek = form.runsPerWeek,
                    unavailableDays = form.unavailableDays,
                    longRunDay = form.longRunDay,
                    volumeCeiling = ceiling,
                    today = day,
                    currentVolume = Analytics.currentVolume(form.recentRuns, day, unit, emptyList(), reports),
                    establishedVolume = Analytics.establishedVolume(form.recentRuns, day, unit),
                    recentLongestRun = Analytics.recentLongestRun(form.recentRuns, day, unit),
                )
            val (validation, plan) =
                withContext(compute) {
                    val validation = PlanRequestValidator.validate(request)
                    validation to (validation as? PlanValidation.Ok)?.let { PlanGenerator.generate(it.spec) }
                }
            // The form or the athlete changed while generating: this preview no longer matches them.
            if (version != inputVersion || athleteId != session.selectedAthleteId.value) return@launch
            val fieldErrors = (validation as? PlanValidation.Invalid)?.errors.orEmpty().associate { it.field to it.message }
            mutableState.update { it.copy(error = null, fieldErrors = fieldErrors, validation = validation, preview = plan) }
        }

    /** Writes the preview to the owner's library only. */
    fun createOnly(): Job = write(CreateMode.CREATE_ONLY, confirmedPlanId = null)

    /** Writes the preview and applies it; an applied plan first raises [GeneratorState.replacePrompt] (AC 89). */
    fun createAndApply(): Job = write(CreateMode.CREATE_AND_APPLY, confirmedPlanId = null)

    /**
     * Accepts replacing the applied plan and runs "Create and apply" again for the plan the prompt was raised for; does
     * nothing when that prompt belongs to an athlete no longer selected.
     */
    fun confirmReplace(): Job {
        mutableState.update { it.copy(replacePrompt = null) }
        val pending = pendingReplace ?: return Job().apply { complete() }
        pendingReplace = null
        if (pending.athleteId != session.selectedAthleteId.value || pending.inputVersion != inputVersion) {
            return Job().apply { complete() }
        }
        return write(CreateMode.CREATE_AND_APPLY, pending.planId, pending.plan)
    }

    /** Dismisses the replace prompt without sending any request (AC 90). */
    fun declineReplace() {
        pendingReplace = null
        mutableState.update { it.copy(replacePrompt = null) }
    }

    /**
     * Writes [plan] for the athlete selected now, whatever is selected by the time the write runs; [confirmedPlanId] is
     * the applied plan the user agreed to replace. The outcome is shown only under that athlete (kept for later while
     * another is selected); a replace prompt is dropped when the form or the athlete changed meanwhile.
     */
    private fun write(
        mode: CreateMode,
        confirmedPlanId: Long?,
        plan: GeneratedPlan = checkNotNull(state.value.preview) { "Preview a plan before creating it" },
    ): Job {
        val athleteId = session.selectedAthleteId.value
        val version = inputVersion
        shownWrite = null
        mutableState.update { it.copy(error = null, result = null) }
        return scope.launch {
            val failure =
                try {
                    val result = writer.create(plan, mode, confirmedPlanId != null, confirmedPlanId, athleteId)
                    if (result is CreateResult.NeedsReplaceConfirmation) {
                        // A prompt wrote nothing; it is only valid for the exact inputs and athlete still on screen.
                        if (version == inputVersion && athleteId == session.selectedAthleteId.value) {
                            pendingReplace = PendingReplace(plan, athleteId, result.info.currentPlanId, version)
                            mutableState.update { it.copy(replacePrompt = result.info) }
                        }
                    } else if (result !is CreateResult.Busy || athleteId == session.selectedAthleteId.value) {
                        deliver(WriteOutcome(athleteId, result, null))
                    }
                    return@launch
                } catch (e: IntervalsApiException) {
                    e
                } catch (e: IOException) {
                    e
                } catch (e: SerializationException) {
                    e
                }
            deliver(WriteOutcome(athleteId, null, "Creating the plan stopped: ${failure.message}. $CHECK_INTERVALS_MESSAGE"))
        }
    }

    /** Shows [outcome] when its athlete is selected, else keeps it until that athlete is selected again. */
    private fun deliver(outcome: WriteOutcome) {
        if (outcome.athleteId != session.selectedAthleteId.value) {
            unseenWrites[outcome.athleteId] = outcome
            return
        }
        shownWrite = outcome
        mutableState.update { it.copy(result = outcome.result, error = outcome.error) }
    }

    /** Applies an input change; any preview no longer matches the inputs, so it is dropped. */
    private fun edit(transform: (GeneratorState) -> GeneratorState) {
        inputVersion++
        shownWrite = null
        mutableState.update { transform(it).copy(preview = null, validation = null, result = null) }
    }

    private fun candidatesFor(
        runs: List<RunActivity>,
        stored: AthleteSettings,
        day: LocalDate,
    ): List<AnchorCandidate> =
        AnchorSelector.candidates(runs, stored.hardEffortActivityIds, stored.manualRaceResults.map(DtoMapping::manualRace), day)

    private fun ceilingFor(
        athleteId: String,
        method: MethodId,
        runs: List<RunActivity>,
        stored: AthleteSettings,
        day: LocalDate,
    ): String {
        val unit = methodFor(method).volumeUnit
        ceilingDrafts[athleteId to unit]?.let { return it.input }
        val storedValue =
            when (unit) {
                VolumeUnit.DISTANCE_M -> stored.volumeCeilingMeters
                VolumeUnit.TIME_SEC -> stored.volumeCeilingSeconds
            }
        return formatDecimal(storedValue ?: Analytics.defaultVolumeCeiling(runs, day, unit))
    }

    /** The stored settings for [athleteId]; an unreadable preferences file fails the load. */
    private suspend fun readSettings(athleteId: String): AthleteSettings =
        session.services.prefsIo("read") { it.load().athletes[athleteId] ?: AthleteSettings() }

    /** Stores [transform] of [athleteId]'s settings; false after reporting why the preferences file could not be written. */
    private suspend fun updateSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): Boolean {
        val saved =
            try {
                session.services.prefsIo("use") { store ->
                    store
                        .update { p ->
                            p.copy(athletes = p.athletes + (athleteId to transform(p.athletes[athleteId] ?: AthleteSettings())))
                        }.athletes
                        .getValue(athleteId)
                }
            } catch (e: PreferencesException) {
                mutableState.update { it.copy(error = e.message) }
                return false
            }
        if (athleteId == session.selectedAthleteId.value) {
            settings = saved
            mutableState.update { it.copy(hardEffortIds = saved.hardEffortActivityIds) }
        }
        return true
    }

    companion object {
        /** [GeneratorState.fieldErrors] key for the plan (folder) name, which the request validator does not check. */
        const val FIELD_NAME = "name"

        /** How long a ceiling edit waits before it is saved, so a burst of keystrokes is saved once. */
        const val CEILING_SAVE_DELAY_MS = 300L

        private const val NOT_LOADED_MESSAGE = "The athlete's data has not loaded yet; refresh before previewing."
        private const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for anything it already created."
    }
}

/**
 * The ceiling to show in a display unit of [perUnit] metres or seconds: the text as typed in that unit, else the
 * stored value converted, with one decimal at most.
 */
fun GeneratorState.ceilingText(perUnit: Double): String =
    typedCeiling?.takeIf { it.perUnit == perUnit }?.text
        ?: ceilingInput.trim().toDoubleOrNull()?.let { formatOneDecimal(it / perUnit).removeSuffix(".0") }
        ?: ceilingInput

/** [text] as a `YYYY-MM-DD` date, or null when it is not one. */
internal fun parseIsoDateOrNull(text: String): LocalDate? =
    try {
        LocalDate.parse(text.trim())
    } catch (e: DateTimeParseException) {
        null
    }
