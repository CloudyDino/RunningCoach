package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.formatThreeDecimal
import kotlin.math.abs

/** Writes an athlete's Run threshold pace to intervals.icu, only ever after the user confirmed it, and reads it back. */
class ThresholdWriter(
    private val session: ThresholdSession,
    private val recovery: ThresholdRecovery? = defaultThresholdRecovery(),
) {
    /**
     * Under [athleteId]'s write lock, first checks that [write] still holds: the athlete's first Run sport-settings
     * record is still [SuggestionAction.WriteThreshold.settingsId] with the threshold pace the card was built from, and
     * the default anchor as of today is still the card's (not unmarked, replaced, displaced or aged out of the
     * lookback); otherwise Stale, with nothing sent. Then PUTs the T pace (as m/s) to that record and reads the
     * athlete's records back: Success only when it holds the sent value within [READ_BACK_TOLERANCE_MPS], else
     * VerificationFailed (SPEC AC 89, 90, 92). Nothing is rolled back.
     */
    suspend fun write(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult = session.writes.runOrBusy(athleteId, AcceptResult.Busy) { writeExclusive(athleteId, write) }

    private suspend fun writeExclusive(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult {
        try {
            if (recovery?.find(athleteId, write.settingsId) != null) return AcceptResult.NotWritable(PENDING_CHANGE)
            if (recovery != null) {
                val sentMps = METERS_PER_MILE / write.tPaceSecPerMi
                val pending = recovery.begin(athleteId, write.settingsId, sentMps) ?: return AcceptResult.NotWritable(PENDING_CHANGE)
                return recovery.withPending(pending) { writeChecked(athleteId, write, pending) }
            }
        } catch (e: ThresholdRecoveryException) {
            return AcceptResult.NotWritable(e.message.orEmpty())
        }
        return writeChecked(athleteId, write, null)
    }

    private suspend fun writeChecked(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
        pending: PendingThresholdChange?,
    ): AcceptResult {
        val holds =
            try {
                stillHolds(athleteId, write)
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                if (pending != null && !finish(pending)) return AcceptResult.NotWritable(PENDING_CHANGE)
                return AcceptResult.Failure(call, emptyList(), "$call failed (${e.message}); the threshold pace was not sent.")
            } catch (e: PreferencesException) {
                if (pending != null && !finish(pending)) return AcceptResult.NotWritable(PENDING_CHANGE)
                return AcceptResult.Failure(PREFERENCES_CALL, emptyList(), "${e.message}; the threshold pace was not sent.")
            }
        if (!holds) {
            if (pending != null && !finish(pending)) return AcceptResult.NotWritable(PENDING_CHANGE)
            return AcceptResult.Stale
        }
        val sentMps = METERS_PER_MILE / write.tPaceSecPerMi
        val putCall = "PUT /athlete/$athleteId/sport-settings/${write.settingsId}"
        val settings = WrittenObject(WrittenObject.SPORT_SETTINGS, write.settingsId.toString())
        try {
            session.client.updateSportSettings(athleteId, write.settingsId, sentMps)
        } catch (e: IntervalsApiException) {
            if (pending != null) return AcceptResult.Failure(putCall, emptyList(), PENDING_CHANGE, listOf(settings))
            // A 2xx with an unreadable body most likely landed, which the read-back confirms or not.
            if (!e.answeredSuccess) return writeFailure(putCall, emptyList(), settings, e)
        }
        val readCall = "GET /athlete/$athleteId/sport-settings"
        val read =
            try {
                session.client
                    .getSportSettings(athleteId)
                    .firstOrNull { it.id == write.settingsId }
                    ?.thresholdPace
            } catch (e: IntervalsApiException) {
                val warning = if (pending != null) " $PENDING_CHANGE" else ""
                return AcceptResult.Failure(
                    readCall,
                    listOf(settings),
                    "The threshold pace was sent, but $readCall failed (${e.message}).$warning",
                )
            }
        val matches = read != null && abs(read - sentMps) <= READ_BACK_TOLERANCE_MPS
        val found = read?.let { "${mps(it)} m/s" } ?: "no threshold pace"
        val check =
            CheckResult(
                READ_BACK_CHECK,
                if (matches) CheckStatus.PASS else CheckStatus.FAIL,
                "Sent ${mps(sentMps)} m/s; $readCall reads back $found.",
            )
        val report = VerificationReport(listOf(check))
        val written = listOf(settings)
        if (pending != null && matches) {
            if (!finish(pending)) return AcceptResult.Failure(PREFERENCES_CALL, written, PENDING_CHANGE, listOf(settings))
        }
        if (pending != null && !matches) return AcceptResult.VerificationFailed(written, report, PENDING_CHANGE)
        return if (matches) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
    }

    private suspend fun finish(pending: PendingThresholdChange): Boolean =
        try {
            recovery?.finish(pending) == true
        } catch (_: ThresholdRecoveryException) {
            false
        }

    /**
     * Only after the user checks intervals.icu and accepts that the earlier request may still arrive, read the current
     * value and release its recovery marker. This does not send another write.
     */
    suspend fun confirmCheckedChange(
        athleteId: String,
        settingsId: Long,
    ): ThresholdReconcileResult =
        session.writes.runOrBusy(athleteId, ThresholdReconcileResult.Busy) {
            try {
                val pending = recovery?.find(athleteId, settingsId) ?: return@runOrBusy ThresholdReconcileResult.NotPending
                val current =
                    session.client
                        .getSportSettings(athleteId)
                        .firstOrNull { it.id == settingsId }
                if (recovery.finish(pending)) {
                    ThresholdReconcileResult.Checked(current?.thresholdPace, current != null)
                } else {
                    ThresholdReconcileResult.Failure(PENDING_CHANGE)
                }
            } catch (e: IntervalsApiException) {
                ThresholdReconcileResult.Failure("Couldn't read intervals.icu: ${e.message}")
            } catch (e: ThresholdRecoveryException) {
                ThresholdReconcileResult.Failure(e.message.orEmpty())
            }
        }

    /** Whether [write]'s settings record, setting and anchor are as they were when its card was analysed. */
    private suspend fun stillHolds(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): Boolean {
        val record = DtoMapping.runSportSettings(session.client.getSportSettings(athleteId)) ?: return false
        if (record.id != write.settingsId) return false
        val setting = DtoMapping.thresholdPaceSecPerMi(record)
        val unchanged =
            if (setting == null || write.settingSecPerMi == null) {
                setting == write.settingSecPerMi
            } else {
                abs(setting - write.settingSecPerMi) <= SETTING_TOLERANCE_SEC_PER_MI
            }
        if (!unchanged) return false
        return session.currentThresholdAnchor(athleteId, write.anchorFolderId) == write.anchor
    }

    private fun mps(value: Double): String = formatThreeDecimal(value)

    companion object {
        const val PENDING_CHANGE = "An earlier change may still arrive. Check intervals.icu and reconcile it before retrying."

        /** How far, in m/s, the read-back threshold pace may be from the sent one and still count as written. */
        const val READ_BACK_TOLERANCE_MPS = 0.001

        /** The one check of a threshold write's verification report. */
        const val READ_BACK_CHECK = "Threshold pace read back"

        // A setting this close to the analysed one, in sec/mi, is the same setting read again.
        private const val SETTING_TOLERANCE_SEC_PER_MI = 0.01
    }
}
