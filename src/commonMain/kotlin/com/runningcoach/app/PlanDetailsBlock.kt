package com.runningcoach.app

import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.PlanType
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.math.abs

sealed interface PlanDetailsRead {
    data class Found(
        val record: PlanRecord,
    ) : PlanDetailsRead

    data object Missing : PlanDetailsRead

    data object Invalid : PlanDetailsRead
}

/** A shared record does not establish that device-local event or deletion history exists. */
data class SelectedPlanDetails(
    val record: PlanRecord,
    val localHistoryAvailable: Boolean,
    val shared: Boolean,
)

/**
 * Versioned plan details only: device-local change history must never enter a folder description.
 * The description is untrusted; malformed or noncanonical blocks are never used or overwritten.
 */
object PlanDetailsBlock {
    private const val START = "<!-- runningcoach:v1\n"
    private const val PREFIX = "<!-- runningcoach:"
    private const val END = "\n/runningcoach -->"
    private const val MAX_BLOCK = 262_144
    private const val FIRST_LINE = "Created by RunningCoach."
    private val json = Json { encodeDefaults = true }
    private val localOnly =
        setOf(
            "movedEvents",
            "movedWorkouts",
            "acceptedDeviations",
            "deletedWorkouts",
            "sharedDetailsPending",
            "sharedDetailsBaseline",
            "sharedDetailsNotice",
        )
    private val optionalLocal = setOf("browserHistoryStartedOn", "sharedDetailsPending", "sharedDetailsBaseline", "sharedDetailsNotice")
    private val details =
        setOf(
            "ownerId",
            "athleteId",
            "method",
            "raceDate",
            "raceDistanceMeters",
            "requestedStartDate",
            "runsPerWeek",
            "peakCeiling",
            "basis",
            "goalTimeSec",
            "goalBeforeLayoff",
            "origin",
            "planType",
            "taperWeeks",
            "downWeekEvery",
            "downWeekIndexes",
            "replacedLongestRuns",
            "replacedVolumes",
            "stretches",
            "limitedWeekdays",
            "runCaps",
            "runDays",
            "longRunDay",
            "levels",
            "revisedFrom",
            "realignedLayoff",
            "postRaceVolume",
            "buildPeakWeek",
            "builtOn",
            "pacesEstimated",
            "distanceUnit",
            "walksCounted",
            "danielsMaxRunMeters",
            "guardHeldWeeks",
            "volumeCeilingMeters",
            "volumeCeilingSeconds",
            "volumeCeilingMetersConfigured",
            "volumeCeilingSecondsConfigured",
            "fitnessAnchor",
        )
    private val optionalShared =
        setOf(
            "danielsMaxRunMeters",
            "guardHeldWeeks",
            "volumeCeilingMeters",
            "volumeCeilingSeconds",
            "volumeCeilingMetersConfigured",
            "volumeCeilingSecondsConfigured",
            "fitnessAnchor",
        )

    /** Returns the existing text unchanged outside the block. Rejects ambiguous or invalid existing blocks. */
    fun descriptionFor(
        record: PlanRecord,
        existingDescription: String?,
    ): String {
        require(valid(record, record.ownerId, record.athleteId, record.folderId)) { "Invalid plan details" }
        val payload = payload(record)
        require(payload.length <= MAX_BLOCK) { "Plan details are too large" }
        val text = existingDescription.orEmpty()
        val block = START + payload + END
        if (PREFIX !in text) return (text.ifEmpty { FIRST_LINE }) + "\n" + block
        val bounds = bounds(text) ?: throw IllegalArgumentException("Invalid plan details block in existing description")
        require(read(text, record.ownerId, record.athleteId, record.folderId) is PlanDetailsRead.Found) {
            "Existing plan details do not match this plan"
        }
        return text.substring(0, bounds.first) + block + text.substring(bounds.second)
    }

    /**
     * Applies a locally saved goal edit to the current shared details, preserving unrelated shared intent and user text.
     * When no block exists, the local record supplies the remaining plan details.
     */
    fun descriptionForGoalEdit(
        local: PlanRecord,
        existingDescription: String?,
    ): String =
        descriptionForEdit(local, existingDescription) { base ->
            base.copy(goalTimeSec = local.goalTimeSec, goalBeforeLayoff = local.goalBeforeLayoff)
        }

    /**
     * Applies one shared-field edit to the latest block, preserving unrelated shared intent and user text.
     * When no block exists, the local record supplies the remaining plan details.
     */
    fun descriptionForEdit(
        local: PlanRecord,
        existingDescription: String?,
        update: (PlanRecord) -> PlanRecord,
    ): String {
        require(local.folderId > 0) { "Invalid plan folder" }
        val base =
            when (val current = read(existingDescription, local.ownerId, local.athleteId, local.folderId)) {
                is PlanDetailsRead.Found -> current.record
                PlanDetailsRead.Missing -> local
                PlanDetailsRead.Invalid -> throw IllegalArgumentException("Invalid plan details block in existing description")
            }
        return descriptionFor(update(base), existingDescription)
    }

    /**
     * Progression-basis fields a block written before 2026-12-15 holds and no record reads since regain was removed:
     * established volume and whether a recent injury turned regain off.
     */
    private val retiredBasisFields = setOf("establishedVolume", "recentInjury")

    /** [fields] without [retiredBasisFields] in its basis, so an older block still reads. */
    private fun withoutRetiredBasisFields(fields: JsonObject): JsonObject {
        val basis = fields["basis"] as? JsonObject ?: return fields
        if (basis.keys.none { it in retiredBasisFields }) return fields
        return JsonObject(fields + ("basis" to JsonObject(basis.filterKeys { it !in retiredBasisFields })))
    }

    fun read(
        description: String?,
        ownerId: String,
        athleteId: String,
        folderId: Long,
    ): PlanDetailsRead {
        val text = description ?: return PlanDetailsRead.Missing
        if (PREFIX !in text) return PlanDetailsRead.Missing
        val bounds = bounds(text) ?: return PlanDetailsRead.Invalid
        val written = text.substring(bounds.first + START.length, bounds.second - END.length)
        if (written.length > MAX_BLOCK) return PlanDetailsRead.Invalid
        return try {
            val parsed = json.parseToJsonElement(written).jsonObject
            val fields = withoutRetiredBasisFields(parsed)
            // A block written before the retired fields were dropped is compared as it reads without them.
            val encoded = if (fields == parsed) written else json.encodeToString(JsonObject.serializer(), fields)
            if (fields.keys.any { it !in details } || (details - fields.keys).any { it !in optionalShared }) {
                return PlanDetailsRead.Invalid
            }
            val empty = json.encodeToJsonElement(PlanRecord.serializer(), PlanRecord(1, "owner", "athlete", "DANIELS")).jsonObject
            if (folderId <= 0) return PlanDetailsRead.Invalid
            val full = JsonObject(fields + ("folderId" to JsonPrimitive(folderId)) + empty.filterKeys { it in localOnly })
            val record = json.decodeFromJsonElement(PlanRecord.serializer(), full)
            val canonical = payload(record)
            val legacyFields =
                json
                    .encodeToJsonElement(PlanRecord.serializer(), record)
                    .jsonObject
                    .filterKeys { it in fields.keys }
            val legacy = json.encodeToString(JsonObject.serializer(), JsonObject(legacyFields))
            if ((canonical != encoded && legacy != encoded) || !valid(record, ownerId, athleteId, folderId)) {
                PlanDetailsRead.Invalid
            } else {
                PlanDetailsRead.Found(record)
            }
        } catch (_: IllegalArgumentException) {
            PlanDetailsRead.Invalid
        } catch (_: SerializationException) {
            PlanDetailsRead.Invalid
        }
    }

    /** Desktop keeps its local record when present; shared details never establish local history. */
    fun select(
        local: PlanRecord?,
        description: String?,
        ownerId: String,
        athleteId: String,
        folderId: Long,
    ): SelectedPlanDetails? {
        val matchingLocal =
            local?.takeIf { it.folderId == folderId && it.ownerId == ownerId && it.athleteId == athleteId }
        val shared = (read(description, ownerId, athleteId, folderId) as? PlanDetailsRead.Found)?.record
        val selected = withSharedDetails(matchingLocal, description, ownerId, athleteId, folderId)
        if (selected != null) {
            return SelectedPlanDetails(selected, localHistoryAvailable = matchingLocal != null, shared = shared != null)
        }
        return null
    }

    /** The shared fields from the latest folder description, merged against the last-seen local baseline. */
    fun withSharedDetails(
        local: PlanRecord?,
        description: String?,
        ownerId: String,
        athleteId: String,
        folderId: Long,
    ): PlanRecord? {
        val matchingLocal =
            local?.takeIf { it.folderId == folderId && it.ownerId == ownerId && it.athleteId == athleteId }
        val shared = (read(description, ownerId, athleteId, folderId) as? PlanDetailsRead.Found)?.record
        if (shared == null) return local
        val baseline = matchingLocal?.sharedDetailsBaseline
        val localPending = matchingLocal?.sharedDetailsPending.orEmpty()

        fun localChanged(
            field: String,
            changedFromBaseline: Boolean,
        ): Boolean = field in localPending || baseline != null && changedFromBaseline

        val localGoalDiffers =
            matchingLocal != null &&
                (
                    matchingLocal.goalTimeSec != shared.goalTimeSec ||
                        matchingLocal.goalBeforeLayoff != shared.goalBeforeLayoff
                )
        val localGoal =
            matchingLocal != null &&
                localGoalDiffers &&
                localChanged(
                    GOAL,
                    matchingLocal.goalTimeSec != baseline?.goalTimeSec ||
                        matchingLocal.goalBeforeLayoff != baseline?.goalBeforeLayoff,
                )
        val localMetersDiffer =
            matchingLocal != null &&
                (
                    matchingLocal.volumeCeilingMeters != shared.volumeCeilingMeters ||
                        matchingLocal.volumeCeilingMetersConfigured != shared.volumeCeilingMetersConfigured
                )
        val localMeters =
            matchingLocal != null &&
                localMetersDiffer &&
                localChanged(
                    VOLUME_CEILING_METERS,
                    matchingLocal.volumeCeilingMeters != baseline?.volumeCeilingMeters ||
                        matchingLocal.volumeCeilingMetersConfigured != baseline?.volumeCeilingMetersConfigured,
                )
        val localSecondsDiffer =
            matchingLocal != null &&
                (
                    matchingLocal.volumeCeilingSeconds != shared.volumeCeilingSeconds ||
                        matchingLocal.volumeCeilingSecondsConfigured != shared.volumeCeilingSecondsConfigured
                )
        val localSeconds =
            matchingLocal != null &&
                localSecondsDiffer &&
                localChanged(
                    VOLUME_CEILING_SECONDS,
                    matchingLocal.volumeCeilingSeconds != baseline?.volumeCeilingSeconds ||
                        matchingLocal.volumeCeilingSecondsConfigured != baseline?.volumeCeilingSecondsConfigured,
                )
        val goalConflict =
            localGoal &&
                baseline != null &&
                (
                    shared.goalTimeSec != baseline.goalTimeSec ||
                        shared.goalBeforeLayoff != baseline.goalBeforeLayoff
                ) &&
                (
                    matchingLocal?.goalTimeSec != shared.goalTimeSec ||
                        matchingLocal?.goalBeforeLayoff != shared.goalBeforeLayoff
                )
        val metersConflict =
            localMeters &&
                baseline != null &&
                (
                    shared.volumeCeilingMeters != baseline.volumeCeilingMeters ||
                        shared.volumeCeilingMetersConfigured != baseline.volumeCeilingMetersConfigured
                ) &&
                (
                    matchingLocal?.volumeCeilingMeters != shared.volumeCeilingMeters ||
                        matchingLocal?.volumeCeilingMetersConfigured != shared.volumeCeilingMetersConfigured
                )
        val secondsConflict =
            localSeconds &&
                baseline != null &&
                (
                    shared.volumeCeilingSeconds != baseline.volumeCeilingSeconds ||
                        shared.volumeCeilingSecondsConfigured != baseline.volumeCeilingSecondsConfigured
                ) &&
                (
                    matchingLocal?.volumeCeilingSeconds != shared.volumeCeilingSeconds ||
                        matchingLocal?.volumeCeilingSecondsConfigured != shared.volumeCeilingSecondsConfigured
                )
        val pending =
            buildSet {
                if (localGoal) add(GOAL)
                if (localMeters) add(VOLUME_CEILING_METERS)
                if (localSeconds) add(VOLUME_CEILING_SECONDS)
            }
        val sharedBaseline = SharedPlanDetailsBaseline.from(shared)
        return shared.copy(
            goalTimeSec = if (localGoal) matchingLocal.goalTimeSec else shared.goalTimeSec,
            goalBeforeLayoff = if (localGoal) matchingLocal.goalBeforeLayoff else shared.goalBeforeLayoff,
            volumeCeilingMeters = if (localMeters) matchingLocal.volumeCeilingMeters else shared.volumeCeilingMeters,
            volumeCeilingMetersConfigured =
                if (localMeters) {
                    matchingLocal.volumeCeilingMetersConfigured
                } else {
                    shared.volumeCeilingMetersConfigured
                },
            volumeCeilingSeconds = if (localSeconds) matchingLocal.volumeCeilingSeconds else shared.volumeCeilingSeconds,
            volumeCeilingSecondsConfigured =
                if (localSeconds) {
                    matchingLocal.volumeCeilingSecondsConfigured
                } else {
                    shared.volumeCeilingSecondsConfigured
                },
            movedEvents = matchingLocal?.movedEvents.orEmpty(),
            movedWorkouts = matchingLocal?.movedWorkouts.orEmpty(),
            acceptedDeviations = matchingLocal?.acceptedDeviations.orEmpty(),
            deletedWorkouts = matchingLocal?.deletedWorkouts.orEmpty(),
            browserHistoryStartedOn = matchingLocal?.browserHistoryStartedOn,
            sharedDetailsPending = pending,
            sharedDetailsBaseline =
                sharedBaseline.copy(
                    goalTimeSec = if (localGoal) baseline?.goalTimeSec else sharedBaseline.goalTimeSec,
                    goalBeforeLayoff = if (localGoal) baseline?.goalBeforeLayoff else sharedBaseline.goalBeforeLayoff,
                    volumeCeilingMeters = if (localMeters) baseline?.volumeCeilingMeters else sharedBaseline.volumeCeilingMeters,
                    volumeCeilingMetersConfigured =
                        if (localMeters) {
                            baseline?.volumeCeilingMetersConfigured == true
                        } else {
                            sharedBaseline.volumeCeilingMetersConfigured
                        },
                    volumeCeilingSeconds = if (localSeconds) baseline?.volumeCeilingSeconds else sharedBaseline.volumeCeilingSeconds,
                    volumeCeilingSecondsConfigured =
                        if (localSeconds) {
                            baseline?.volumeCeilingSecondsConfigured == true
                        } else {
                            sharedBaseline.volumeCeilingSecondsConfigured
                        },
                ),
            sharedDetailsNotice = goalConflict || metersConflict || secondsConflict,
        )
    }

    private fun payload(record: PlanRecord): String {
        val fields = json.encodeToJsonElement(PlanRecord.serializer(), record).jsonObject
        require(fields.keys - optionalLocal - optionalShared == (details - optionalShared) + (localOnly - optionalLocal) + "folderId") {
            "Plan record fields require an explicit sharing decision"
        }
        val compact =
            fields
                .filterKeys { it in details }
                .filterNot { (key, value) ->
                    key in optionalShared &&
                        (value == JsonNull || key.endsWith("Configured") && value == JsonPrimitive(false))
                }
        return json.encodeToString(JsonObject.serializer(), JsonObject(compact))
    }

    /** Whether [description] is a canonical v1 block for [record], accepting the previous default-filled encoding. */
    fun describes(
        record: PlanRecord,
        description: String,
    ): Boolean {
        val actual =
            (read(description, record.ownerId, record.athleteId, record.folderId) as? PlanDetailsRead.Found)?.record
                ?: return false
        return payload(actual) == payload(record)
    }

    const val GOAL = "goal"
    const val VOLUME_CEILING_METERS = "volumeCeilingMeters"
    const val VOLUME_CEILING_SECONDS = "volumeCeilingSeconds"
    const val SHARED_DETAILS_NOTICE =
        "Shared plan details changed on another device. Review this plan before saving."

    private fun bounds(text: String): Pair<Int, Int>? {
        val start = text.indexOf(PREFIX)
        if (start < 0 || !text.startsWith(START, start) || text.indexOf(PREFIX, start + PREFIX.length) != -1) return null
        val end = text.indexOf(END, start + START.length)
        if (end < 0 || text.indexOf(END, end + END.length) != -1) return null
        return start to end + END.length
    }

    private fun valid(
        record: PlanRecord,
        ownerId: String,
        athleteId: String,
        folderId: Long,
    ): Boolean {
        fun validDate(date: String?): Boolean = date == null || runCatching { LocalDate.parse(date).toString() == date }.getOrDefault(false)

        fun nonnegative(n: Double?): Boolean = n == null || n.isFinite() && n >= 0.0

        fun validRange(
            first: String,
            last: String,
        ): Boolean = validDate(first) && validDate(last) && LocalDate.parse(first) <= LocalDate.parse(last)
        val days = DayOfWeek.entries.map { it.name }.toSet()
        val maxWeeks = PlanRequestValidator.LONGEST_PLAN_WEEKS
        return folderId >= 0 &&
            record.folderId == folderId &&
            ownerId.isNotBlank() &&
            record.ownerId == ownerId &&
            athleteId.isNotBlank() &&
            record.athleteId == athleteId &&
            record.method in MethodId.entries.map { it.name } &&
            record.origin in setOf(PlanOrigin.GENERATED, PlanOrigin.EXTERNAL) &&
            record.planType in PlanType.entries.map { it.name } &&
            record.distanceUnit.let { it == null || it in DistanceUnit.entries.map { unit -> unit.name } } &&
            listOf(record.raceDate, record.requestedStartDate, record.builtOn).all(::validDate) &&
            nonnegative(record.raceDistanceMeters) &&
            nonnegative(record.peakCeiling) &&
            nonnegative(record.volumeCeilingMeters) &&
            nonnegative(record.volumeCeilingSeconds) &&
            nonnegative(record.postRaceVolume) &&
            nonnegative(record.buildPeakWeek) &&
            (
                record.fitnessAnchor == null ||
                    (
                        record.fitnessAnchor.source in AnchorSource.entries.map { it.name } &&
                            validDate(record.fitnessAnchor.date) &&
                            record.fitnessAnchor.distanceMeters.isFinite() &&
                            record.fitnessAnchor.distanceMeters > 0.0 &&
                            record.fitnessAnchor.timeSeconds.isFinite() &&
                            record.fitnessAnchor.timeSeconds > 0.0 &&
                            record.fitnessAnchor.vdot.isFinite() &&
                            record.fitnessAnchor.vdot > 0.0 &&
                            (record.fitnessAnchor.activityId == null || record.fitnessAnchor.activityId.isNotBlank()) &&
                            abs(
                                AnchorSelector.anchorVdot(
                                    AnchorCandidate(
                                        AnchorSource.valueOf(record.fitnessAnchor.source),
                                        LocalDate.parse(record.fitnessAnchor.date),
                                        record.fitnessAnchor.distanceMeters,
                                        record.fitnessAnchor.timeSeconds,
                                        record.fitnessAnchor.activityId,
                                    ),
                                ) - record.fitnessAnchor.vdot,
                            ) <= 0.000000001
                    )
            ) &&
            (record.goalTimeSec == null || record.goalTimeSec > 0) &&
            (record.runsPerWeek == null || record.runsPerWeek in PlanRequestValidator.RUNS_PER_WEEK) &&
            (record.danielsMaxRunMeters == null || (record.danielsMaxRunMeters.isFinite() && record.danielsMaxRunMeters > 0.0)) &&
            (record.taperWeeks == null || record.taperWeeks in 0..maxWeeks) &&
            (record.downWeekEvery == null || record.downWeekEvery in PlanRequestValidator.DOWN_WEEK_INTERVALS) &&
            record.downWeekIndexes.all { it in PlanRevision.LAST_WEEK..maxWeeks } &&
            record.downWeekIndexes.distinct().size == record.downWeekIndexes.size &&
            record.guardHeldWeeks.all { it in 0..maxWeeks } &&
            record.guardHeldWeeks.distinct().size == record.guardHeldWeeks.size &&
            record.replacedLongestRuns.all { (index, volume) -> index in PlanRevision.LAST_WEEK..maxWeeks && nonnegative(volume) } &&
            record.replacedVolumes.all { (index, volume) -> index in PlanRevision.LAST_WEEK..maxWeeks && nonnegative(volume) } &&
            record.stretches.all {
                validRange(it.first, it.last) && it.availability in setOf("LIMITED", "UNAVAILABLE") && (it.capSec == null || it.capSec >= 0)
            } &&
            record.limitedWeekdays.all { (day, cap) -> day in days && (cap == null || cap >= 0) } &&
            (record.runCaps == null || record.runCaps.all { (date, cap) -> validDate(date) && nonnegative(cap) }) &&
            (record.runDays == null || record.runDays.all { it in days } && record.runDays.distinct().size == record.runDays.size) &&
            (record.longRunDay == null || record.longRunDay in days) &&
            (record.revisedFrom == null || record.revisedFrom > 0) &&
            (record.realignedLayoff == null || validRange(record.realignedLayoff.first, record.realignedLayoff.last)) &&
            (
                record.goalBeforeLayoff == null ||
                    (
                        record.goalBeforeLayoff.goalTimeSec > 0 &&
                            validRange(
                                record.goalBeforeLayoff.layoffStart,
                                record.goalBeforeLayoff.layoffLast ?: record.goalBeforeLayoff.layoffStart,
                            )
                    )
            ) &&
            (
                record.basis == null ||
                    listOf(
                        record.basis.currentVolume,
                        record.basis.recentLongestRun,
                    ).all(::nonnegative) &&
                    record.basis.recentRuns.all { validDate(it.date) && it.volume.isFinite() && it.volume > 0.0 }
            ) &&
            (
                record.levels == null ||
                    (
                        record.levels.weeks.size <= maxWeeks &&
                            (listOf(record.levels.beforeWeek1, record.levels.leadIn, record.levels.beforeLeadIn) + record.levels.weeks)
                                .all(::nonnegative)
                    )
            )
    }
}
