package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VerificationReport
import kotlinx.datetime.toKotlinLocalDate
import java.util.Locale
import kotlin.math.abs

/** Writes an athlete's Run threshold pace to intervals.icu, only ever after the user confirmed it, and reads it back. */
class ThresholdWriter(
    private val session: AthleteSession,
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
        val holds =
            try {
                stillHolds(athleteId, write)
            } catch (e: IntervalsApiException) {
                val call = "${e.method} ${e.path}"
                return AcceptResult.Failure(call, emptyList(), "$call failed (${e.message}); the threshold pace was not sent.")
            } catch (e: PreferencesException) {
                return AcceptResult.Failure(PREFERENCES_CALL, emptyList(), "${e.message}; the threshold pace was not sent.")
            }
        if (!holds) return AcceptResult.Stale
        val sentMps = METERS_PER_MILE / write.tPaceSecPerMi
        val putCall = "PUT /athlete/$athleteId/sport-settings/${write.settingsId}"
        val settings = WrittenObject(WrittenObject.SPORT_SETTINGS, write.settingsId.toString())
        try {
            session.client.updateSportSettings(athleteId, write.settingsId, sentMps)
        } catch (e: IntervalsApiException) {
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
                return AcceptResult.Failure(readCall, listOf(settings), "The threshold pace was sent, but $readCall failed (${e.message}).")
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
        return if (matches) AcceptResult.Success(written, report) else AcceptResult.VerificationFailed(written, report)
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
        val today = session.today(session.trainingPlan(athleteId))
        val prefs = session.services.preferencesIo("read") { it.load() }
        val athleteSettings = prefs.settings(athleteId)
        val window = session.windowActivities(athleteId, today, athleteSettings.hardEffortActivityIds)
        return currentAnchor(window.runs, athleteSettings, today.toKotlinLocalDate()) == write.anchor
    }

    private fun mps(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

    companion object {
        /** How far, in m/s, the read-back threshold pace may be from the sent one and still count as written. */
        const val READ_BACK_TOLERANCE_MPS = 0.001

        /** The one check of a threshold write's verification report. */
        const val READ_BACK_CHECK = "Threshold pace read back"

        // A setting this close to the analysed one, in sec/mi, is the same setting read again.
        private const val SETTING_TOLERANCE_SEC_PER_MI = 0.01
    }
}
