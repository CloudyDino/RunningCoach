package com.runningcoach.app

import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.data.updateScoped
import com.runningcoach.domain.MAX_GOAL_TIME_SEC
import com.runningcoach.domain.VolumeUnit
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

sealed interface PlanDetailsWriteResult {
    data object Verified : PlanDetailsWriteResult

    data object Busy : PlanDetailsWriteResult

    data class Refused(
        val message: String,
    ) : PlanDetailsWriteResult

    data class Uncertain(
        val message: String,
    ) : PlanDetailsWriteResult
}

sealed interface PlanDetailsCheckResult {
    data class Checked(
        val message: String,
    ) : PlanDetailsCheckResult

    data class Failure(
        val message: String,
    ) : PlanDetailsCheckResult

    data object NotPending : PlanDetailsCheckResult

    data object Busy : PlanDetailsCheckResult
}

/**
 * Writes only plan intent, reading the complete folder and verifying every field. The caller saves a local
 * edit first. Browser callers must supply durable recovery on the same database as their preferences and write gate.
 */
class PlanDetailsWriter(
    private val session: CalendarEditSession,
    private val recovery: PlanDetailsRecovery?,
) {
    init {
        require(recovery != null || !planDetailsRecoveryRequired()) { "Browser plan-details writes require durable recovery" }
    }

    suspend fun updateGoal(record: PlanRecord): PlanDetailsWriteResult =
        session.writes.runOrBusy(record.athleteId, PlanDetailsWriteResult.Busy) {
            val result =
                writeExclusive(record, setup = false) { local, base ->
                    base.copy(goalTimeSec = local.goalTimeSec, goalBeforeLayoff = local.goalBeforeLayoff)
                }
            if (result == PlanDetailsWriteResult.Verified && PlanDetailsBlock.GOAL in record.sharedDetailsPending) {
                clearPending(record, setOf(PlanDetailsBlock.GOAL))
            } else {
                result
            }
        }

    /** Saves a reviewed goal locally and syncs its folder while the plan and folder remain reserved. */
    suspend fun editGoal(
        expected: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult {
        val epoch = session.selectionEpoch
        return session.writes.runOrBusy(expected.athleteId, PlanDetailsWriteResult.Busy) {
            if (session.selectedAthleteId.value != expected.athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy PlanDetailsWriteResult.Refused("The selected athlete changed. Analyse again.")
            }
            if (expected.ownerId != session.ownerId || expected.athleteId !in session.analysisAthleteIds || expected.folderId <= 0) {
                return@runOrBusy PlanDetailsWriteResult.Refused("The plan does not belong to this account and athlete.")
            }
            if (seconds !in 1..MAX_GOAL_TIME_SEC) return@runOrBusy PlanDetailsWriteResult.Refused("Enter a valid goal time.")
            val active = recovery ?: return@runOrBusy PlanDetailsWriteResult.Refused("Browser safety history is unavailable.")
            val pending =
                try {
                    active.begin(expected.athleteId, expected.ownerId, expected.folderId)
                        ?: return@runOrBusy PlanDetailsWriteResult.Refused(PENDING)
                } catch (e: PlanDetailsRecoveryException) {
                    return@runOrBusy PlanDetailsWriteResult.Refused(e.message.orEmpty())
                }
            var savedRecord: PlanRecord? = null
            val result =
                active.withPending(pending) {
                    val description =
                        try {
                            readOwnedDescription(expected)
                        } catch (e: IntervalsApiException) {
                            return@withPending beforeSendFailure(pending, "Could not read the folder; no plan details were sent.")
                        } catch (e: IllegalArgumentException) {
                            return@withPending beforeSendFailure(pending, e.message ?: INVALID)
                        }
                    val key = expected.folderId.toString()
                    var saved: PlanRecord? = null
                    try {
                        session.verificationPreferences.preferencesIo("save") { access ->
                            access.updateScoped(setOf(PreferenceResources.plan(key))) { preferences ->
                                val current = preferences.plans[key]
                                val base =
                                    PlanDetailsBlock.withSharedDetails(
                                        current,
                                        description,
                                        expected.ownerId,
                                        expected.athleteId,
                                        expected.folderId,
                                    )
                                if (base == null ||
                                    !samePlanState(base, expected) ||
                                    session.selectedAthleteId.value != expected.athleteId ||
                                    session.selectionEpoch != epoch
                                ) {
                                    preferences
                                } else {
                                    val changed =
                                        base.copy(
                                            goalTimeSec = seconds,
                                            goalBeforeLayoff = beforeLayoff,
                                            sharedDetailsPending = base.sharedDetailsPending + PlanDetailsBlock.GOAL,
                                        )
                                    saved = changed
                                    preferences.copy(plans = preferences.plans + (key to changed))
                                }
                            }
                        }
                    } catch (e: PreferencesException) {
                        return@withPending beforeSendFailure(
                            pending,
                            "${e.message}; no plan details were sent. Check the saved goal before retrying.",
                        )
                    }
                    val record =
                        saved ?: return@withPending beforeSendFailure(pending, "The plan changed. Analyse again before editing its goal.")
                    savedRecord = record
                    if (session.selectedAthleteId.value != expected.athleteId || session.selectionEpoch != epoch) {
                        return@withPending beforeSendFailure(
                            pending,
                            "The selected athlete changed. Check the saved goal; no plan details were sent.",
                        )
                    }
                    prepareAndWrite(record, setup = false, pending, { expected, base ->
                        base.copy(goalTimeSec = expected.goalTimeSec, goalBeforeLayoff = expected.goalBeforeLayoff)
                    }) {
                        session.selectedAthleteId.value == expected.athleteId && session.selectionEpoch == epoch
                    }
                }
            if (result == PlanDetailsWriteResult.Verified) {
                clearPending(checkNotNull(savedRecord), setOf(PlanDetailsBlock.GOAL))
            } else {
                result
            }
        }
    }

    /** Saves and shares the selected plan's ceiling override, preserving the other shared plan details. */
    suspend fun editVolumeCeiling(
        expected: PlanRecord,
        unit: VolumeUnit,
        value: Double?,
    ): PlanDetailsWriteResult {
        val epoch = session.selectionEpoch
        return session.writes.runOrBusy(expected.athleteId, PlanDetailsWriteResult.Busy) {
            if (session.selectedAthleteId.value != expected.athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy PlanDetailsWriteResult.Refused("The selected athlete changed. Analyse again.")
            }
            if (expected.ownerId != session.ownerId || expected.athleteId !in session.analysisAthleteIds || expected.folderId <= 0) {
                return@runOrBusy PlanDetailsWriteResult.Refused("The plan does not belong to this account and athlete.")
            }
            if (expected.external) {
                return@runOrBusy PlanDetailsWriteResult.Refused("Only a generated plan can store a shared volume ceiling.")
            }
            if (value != null && (!value.isFinite() || value <= 0.0)) {
                return@runOrBusy PlanDetailsWriteResult.Refused("Enter a valid weekly ceiling.")
            }
            val active = recovery
            val pending =
                try {
                    if (active == null) {
                        null
                    } else {
                        active.begin(expected.athleteId, expected.ownerId, expected.folderId)
                            ?: return@runOrBusy PlanDetailsWriteResult.Refused(PENDING)
                    }
                } catch (e: PlanDetailsRecoveryException) {
                    return@runOrBusy PlanDetailsWriteResult.Refused(e.message.orEmpty())
                }

            var savedRecord: PlanRecord? = null

            suspend fun saveAndWrite(): PlanDetailsWriteResult {
                val description =
                    try {
                        readOwnedDescription(expected)
                    } catch (e: IntervalsApiException) {
                        return beforeSendFailure(pending, "Could not read the folder; no plan details were sent.")
                    } catch (e: IllegalArgumentException) {
                        return beforeSendFailure(pending, e.message ?: INVALID)
                    }
                val key = expected.folderId.toString()
                var saved: PlanRecord? = null
                try {
                    session.verificationPreferences.preferencesIo("save") { access ->
                        access.updateScoped(setOf(PreferenceResources.plan(key))) { preferences ->
                            val current = preferences.plans[key]
                            val base =
                                PlanDetailsBlock.withSharedDetails(
                                    current,
                                    description,
                                    expected.ownerId,
                                    expected.athleteId,
                                    expected.folderId,
                                )
                            if (base == null ||
                                !samePlanState(base, expected) ||
                                session.selectedAthleteId.value != expected.athleteId ||
                                session.selectionEpoch != epoch
                            ) {
                                preferences
                            } else {
                                val pendingField =
                                    if (unit == VolumeUnit.DISTANCE_M) {
                                        PlanDetailsBlock.VOLUME_CEILING_METERS
                                    } else {
                                        PlanDetailsBlock.VOLUME_CEILING_SECONDS
                                    }
                                val changed =
                                    when (unit) {
                                        VolumeUnit.DISTANCE_M ->
                                            base.copy(
                                                volumeCeilingMeters = value,
                                                volumeCeilingMetersConfigured = true,
                                                sharedDetailsPending = base.sharedDetailsPending + pendingField,
                                            )
                                        VolumeUnit.TIME_SEC ->
                                            base.copy(
                                                volumeCeilingSeconds = value,
                                                volumeCeilingSecondsConfigured = true,
                                                sharedDetailsPending = base.sharedDetailsPending + pendingField,
                                            )
                                    }
                                saved = changed
                                preferences.copy(plans = preferences.plans + (key to changed))
                            }
                        }
                    }
                } catch (e: PreferencesException) {
                    return beforeSendFailure(
                        pending,
                        "${e.message}; no plan details were sent. Check the saved ceiling before retrying.",
                    )
                }
                val record =
                    saved ?: return beforeSendFailure(pending, "The plan changed. Analyse again before editing its ceiling.")
                savedRecord = record
                if (session.selectedAthleteId.value != expected.athleteId || session.selectionEpoch != epoch) {
                    return beforeSendFailure(
                        pending,
                        "The selected athlete changed. Check the saved ceiling; no plan details were sent.",
                    )
                }
                val result =
                    prepareAndWrite(record, setup = false, pending, { local, base ->
                        when (unit) {
                            VolumeUnit.DISTANCE_M ->
                                base.copy(
                                    volumeCeilingMeters = local.volumeCeilingMeters,
                                    volumeCeilingMetersConfigured = local.volumeCeilingMetersConfigured,
                                )
                            VolumeUnit.TIME_SEC ->
                                base.copy(
                                    volumeCeilingSeconds = local.volumeCeilingSeconds,
                                    volumeCeilingSecondsConfigured = local.volumeCeilingSecondsConfigured,
                                )
                        }
                    }) {
                        session.selectedAthleteId.value == expected.athleteId && session.selectionEpoch == epoch
                    }
                return result
            }
            val result = if (pending == null) saveAndWrite() else active!!.withPending(pending) { saveAndWrite() }
            if (result == PlanDetailsWriteResult.Verified) {
                val field =
                    if (unit == VolumeUnit.DISTANCE_M) {
                        PlanDetailsBlock.VOLUME_CEILING_METERS
                    } else {
                        PlanDetailsBlock.VOLUME_CEILING_SECONDS
                    }
                clearPending(checkNotNull(savedRecord), setOf(field))
            } else {
                result
            }
        }
    }

    /** Creates a block only when no block exists; it never replaces another device's shared details. */
    suspend fun setup(record: PlanRecord): PlanDetailsWriteResult =
        session.writes.runOrBusy(record.athleteId, PlanDetailsWriteResult.Busy) {
            writeExclusive(record, setup = true)
        }

    suspend fun pending(): List<PendingPlanDetails> = recovery?.pending().orEmpty()

    /** Release only after the user checks the folder and acknowledges that an earlier request might still arrive. */
    suspend fun confirmChecked(pending: PendingPlanDetails): PlanDetailsCheckResult =
        session.writes.runOrBusy(pending.athleteId, PlanDetailsCheckResult.Busy) {
            try {
                val activeRecovery = recovery ?: return@runOrBusy PlanDetailsCheckResult.NotPending
                if (activeRecovery.pending().singleOrNull { it.id == pending.id } != pending) {
                    return@runOrBusy PlanDetailsCheckResult.NotPending
                }
                if (pending.ownerId != session.ownerId || pending.athleteId !in session.analysisAthleteIds) {
                    return@runOrBusy PlanDetailsCheckResult.Failure("This plan no longer belongs to this account and athlete.")
                }
                if (ownedFolder(pending.ownerId, pending.folderId) == null) {
                    return@runOrBusy PlanDetailsCheckResult.Failure("The owned plan folder could not be found uniquely.")
                }
                if (activeRecovery.finish(pending)) {
                    PlanDetailsCheckResult.Checked("The earlier request could still arrive after this check.")
                } else {
                    PlanDetailsCheckResult.Failure(PENDING)
                }
            } catch (e: IntervalsApiException) {
                PlanDetailsCheckResult.Failure("Could not read the plan folder. Try checking again.")
            } catch (e: PlanDetailsRecoveryException) {
                PlanDetailsCheckResult.Failure(e.message.orEmpty())
            }
        }

    private suspend fun writeExclusive(
        record: PlanRecord,
        setup: Boolean,
        sharedEdit: (PlanRecord, PlanRecord) -> PlanRecord = { _, base -> base },
    ): PlanDetailsWriteResult {
        if (record.ownerId != session.ownerId || record.athleteId !in session.analysisAthleteIds || record.folderId <= 0) {
            return PlanDetailsWriteResult.Refused("The plan does not belong to this account and athlete.")
        }
        val pending =
            try {
                recovery?.begin(record.athleteId, record.ownerId, record.folderId)
                    ?: if (recovery == null) null else return PlanDetailsWriteResult.Refused(PENDING)
            } catch (e: PlanDetailsRecoveryException) {
                return PlanDetailsWriteResult.Refused(e.message.orEmpty())
            }
        return if (pending == null) {
            prepareAndWrite(record, setup, null, sharedEdit)
        } else {
            recovery!!.withPending(pending) { prepareAndWrite(record, setup, pending, sharedEdit) }
        }
    }

    private suspend fun prepareAndWrite(
        record: PlanRecord,
        setup: Boolean,
        pending: PendingPlanDetails?,
        sharedEdit: (PlanRecord, PlanRecord) -> PlanRecord = { _, base -> base },
        selectionValid: () -> Boolean = { true },
    ): PlanDetailsWriteResult {
        val before =
            try {
                ownedFolder(record.ownerId, record.folderId)
            } catch (e: IntervalsApiException) {
                return beforeSendFailure(pending, "Could not read the folder; no plan details were sent.")
            }
                ?: return beforeSendFailure(pending, "The owned plan folder was not found uniquely; no plan details were sent.")
        val description =
            when (val value = before["description"]) {
                null, JsonNull -> null
                is JsonPrimitive -> if (value.isString) value.content else return beforeSendFailure(pending, INVALID)
                else -> return beforeSendFailure(pending, INVALID)
            }
        val nextDescription =
            try {
                if (setup) {
                    if (PlanDetailsBlock.read(description, record.ownerId, record.athleteId, record.folderId) != PlanDetailsRead.Missing) {
                        return beforeSendFailure(pending, "This folder already has plan details; reload before continuing.")
                    }
                    PlanDetailsBlock.descriptionFor(record, description)
                } else {
                    PlanDetailsBlock.descriptionForEdit(record, description) { base -> sharedEdit(record, base) }
                }
            } catch (e: IllegalArgumentException) {
                return beforeSendFailure(pending, INVALID)
            }
        val after = JsonObject(before + ("description" to JsonPrimitive(nextDescription)))
        if (!selectionValid()) {
            return beforeSendFailure(pending, "The selected athlete changed. Check the saved goal; no plan details were sent.")
        }
        if (after == before) return if (finish(pending)) PlanDetailsWriteResult.Verified else PlanDetailsWriteResult.Uncertain(PENDING)
        val name = before["name"] as? JsonPrimitive
        if (name == null || !name.isString) return beforeSendFailure(pending, "The folder's name is missing; no plan details were sent.")
        val body =
            JsonObject(mapOf("id" to JsonPrimitive(record.folderId), "name" to name, "description" to JsonPrimitive(nextDescription)))
        val sending =
            try {
                if (pending == null) {
                    null
                } else {
                    recovery!!.markSending(pending) ?: return PlanDetailsWriteResult.Uncertain(PENDING)
                }
            } catch (e: PlanDetailsRecoveryException) {
                return PlanDetailsWriteResult.Uncertain(e.message.orEmpty())
            }
        if (!selectionValid()) {
            return beforeSendFailure(sending, "The selected athlete changed. Check the saved goal; no plan details were sent.")
        }
        try {
            session.client.updateFolderDocument(record.ownerId, record.folderId, body)
            val read = ownedFolder(record.ownerId, record.folderId)
            if (read != after) return PlanDetailsWriteResult.Uncertain(VERIFY)
        } catch (e: IntervalsApiException) {
            return PlanDetailsWriteResult.Uncertain(PENDING)
        }
        return if (finish(sending)) PlanDetailsWriteResult.Verified else PlanDetailsWriteResult.Uncertain(PENDING)
    }

    private suspend fun ownedFolder(
        ownerId: String,
        folderId: Long,
    ): JsonObject? {
        val folders =
            session.client.getFolderDocuments(ownerId).filter {
                (it["id"] as? JsonPrimitive)?.longOrNull == folderId
            }
        val folder = folders.singleOrNull() ?: return null
        val owner = folder["athlete_id"] as? JsonPrimitive
        return folder.takeIf { owner != null && owner.isString && owner.content == ownerId }
    }

    private suspend fun readOwnedDescription(record: PlanRecord): String? {
        val folder = ownedFolder(record.ownerId, record.folderId) ?: throw IllegalArgumentException(FOLDER_MISSING)
        return when (val value = folder["description"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (value.isString) value.content else throw IllegalArgumentException(INVALID)
            else -> throw IllegalArgumentException(INVALID)
        }
    }

    private suspend fun beforeSendFailure(
        pending: PendingPlanDetails?,
        message: String,
    ): PlanDetailsWriteResult =
        if (finish(pending)) {
            PlanDetailsWriteResult.Refused(message)
        } else {
            PlanDetailsWriteResult.Uncertain(PENDING)
        }

    private suspend fun finish(pending: PendingPlanDetails?): Boolean {
        if (pending == null) return true
        return try {
            recovery!!.finish(pending)
        } catch (e: PlanDetailsRecoveryException) {
            false
        }
    }

    private suspend fun clearPending(
        record: PlanRecord,
        fields: Set<String>,
    ): PlanDetailsWriteResult =
        try {
            val key = record.folderId.toString()
            session.verificationPreferences.preferencesIo("save") { access ->
                access.updateScoped(setOf(PreferenceResources.plan(key))) { preferences ->
                    val current = preferences.plans[key]
                    if (current == null || current.ownerId != record.ownerId || current.athleteId != record.athleteId) {
                        preferences
                    } else {
                        val sameValues =
                            fields.all { field ->
                                when (field) {
                                    PlanDetailsBlock.GOAL ->
                                        current.goalTimeSec == record.goalTimeSec &&
                                            current.goalBeforeLayoff == record.goalBeforeLayoff
                                    PlanDetailsBlock.VOLUME_CEILING_METERS ->
                                        current.volumeCeilingMeters == record.volumeCeilingMeters &&
                                            current.volumeCeilingMetersConfigured == record.volumeCeilingMetersConfigured
                                    PlanDetailsBlock.VOLUME_CEILING_SECONDS ->
                                        current.volumeCeilingSeconds == record.volumeCeilingSeconds &&
                                            current.volumeCeilingSecondsConfigured == record.volumeCeilingSecondsConfigured
                                    else -> false
                                }
                            }
                        if (!sameValues) {
                            preferences
                        } else {
                            val baseline =
                                (current.sharedDetailsBaseline ?: SharedPlanDetailsBaseline.from(current)).let { old ->
                                    var next = old
                                    if (PlanDetailsBlock.GOAL in fields) {
                                        next =
                                            next.copy(
                                                goalTimeSec = record.goalTimeSec,
                                                goalBeforeLayoff = record.goalBeforeLayoff,
                                            )
                                    }
                                    if (PlanDetailsBlock.VOLUME_CEILING_METERS in fields) {
                                        next =
                                            next.copy(
                                                volumeCeilingMeters = record.volumeCeilingMeters,
                                                volumeCeilingMetersConfigured = record.volumeCeilingMetersConfigured,
                                            )
                                    }
                                    if (PlanDetailsBlock.VOLUME_CEILING_SECONDS in fields) {
                                        next =
                                            next.copy(
                                                volumeCeilingSeconds = record.volumeCeilingSeconds,
                                                volumeCeilingSecondsConfigured = record.volumeCeilingSecondsConfigured,
                                            )
                                    }
                                    next
                                }
                            preferences.copy(
                                plans =
                                    preferences.plans +
                                        (
                                            key to
                                                current.copy(
                                                    sharedDetailsPending = current.sharedDetailsPending - fields,
                                                    sharedDetailsBaseline = baseline,
                                                    sharedDetailsNotice = false,
                                                )
                                        ),
                            )
                        }
                    }
                }
            }
            PlanDetailsWriteResult.Verified
        } catch (e: PreferencesException) {
            PlanDetailsWriteResult.Uncertain("${e.message}; the folder was verified, but local sync status could not be cleared.")
        }

    private fun samePlanState(
        first: PlanRecord,
        second: PlanRecord,
    ): Boolean =
        first.copy(sharedDetailsPending = emptySet(), sharedDetailsBaseline = null, sharedDetailsNotice = false) ==
            second.copy(sharedDetailsPending = emptySet(), sharedDetailsBaseline = null, sharedDetailsNotice = false)

    companion object {
        const val PENDING = "An earlier plan-details change may still arrive. Check intervals.icu before trying again."
        const val VERIFY = "The folder was sent, but its complete contents could not be verified. Check intervals.icu."
        private const val INVALID = "The folder's plan details are invalid; no plan details were sent."
        private const val FOLDER_MISSING = "The owned plan folder could not be found uniquely; no plan details were sent."
    }
}

internal expect fun planDetailsRecoveryRequired(): Boolean
