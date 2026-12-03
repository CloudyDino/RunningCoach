package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.METERS_PER_MILE
import java.util.Locale
import kotlin.math.abs

sealed interface ThresholdResult {
    /** The threshold pace was written and read back as sent (SPEC AC 90). */
    data class Success(
        val written: WrittenObject,
    ) : ThresholdResult

    /** [call] failed, or read back another value; [message] says which and whether the setting may have changed. */
    data class Failure(
        val call: String,
        val message: String,
    ) : ThresholdResult

    /** Another write for the athlete was in flight; nothing was sent. */
    data object Busy : ThresholdResult
}

/** Writes an athlete's Run threshold pace to intervals.icu, only ever after the user confirmed it, and reads it back. */
class ThresholdWriter(
    private val session: AthleteSession,
) {
    /**
     * Under [athleteId]'s write lock, PUTs the threshold pace of [tPaceSecPerMi] (as m/s) to that athlete's
     * sport-settings record [settingsId], then reads the athlete's records back: success only when [settingsId] holds
     * the sent value within [READ_BACK_TOLERANCE_MPS] (SPEC AC 89, 90, 92). A failure after the PUT is reported, never
     * rolled back.
     */
    suspend fun write(
        athleteId: String,
        settingsId: Long,
        tPaceSecPerMi: Double,
    ): ThresholdResult {
        val outcome = session.writes.runExclusive(athleteId) { writeExclusive(athleteId, settingsId, METERS_PER_MILE / tPaceSecPerMi) }
        return when (outcome) {
            is Exclusive.Ran -> outcome.value
            Exclusive.Busy -> ThresholdResult.Busy
        }
    }

    private suspend fun writeExclusive(
        athleteId: String,
        settingsId: Long,
        sentMps: Double,
    ): ThresholdResult {
        val putCall = "PUT /athlete/$athleteId/sport-settings/$settingsId"
        try {
            session.client.updateSportSettings(athleteId, settingsId, sentMps)
        } catch (e: IntervalsApiException) {
            val maybe = if (e.mayHaveLanded) " It may still have been applied; check the Run threshold pace in intervals.icu." else ""
            return ThresholdResult.Failure(putCall, "$putCall failed (${e.message}).$maybe")
        }
        val readCall = "GET /athlete/$athleteId/sport-settings"
        val read =
            try {
                session.client
                    .getSportSettings(athleteId)
                    .firstOrNull { it.id == settingsId }
                    ?.thresholdPace
            } catch (e: IntervalsApiException) {
                return ThresholdResult.Failure(readCall, "The threshold pace was sent, but $readCall failed (${e.message}).")
            }
        if (read == null || abs(read - sentMps) > READ_BACK_TOLERANCE_MPS) {
            val found = read?.let { "${mps(it)} m/s" } ?: "no threshold pace"
            return ThresholdResult.Failure(readCall, "The threshold pace was sent as ${mps(sentMps)} m/s, but $readCall reads back $found.")
        }
        return ThresholdResult.Success(WrittenObject(WrittenObject.SPORT_SETTINGS, settingsId.toString()))
    }

    private fun mps(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

    companion object {
        /** How far, in m/s, the read-back threshold pace may be from the sent one and still count as written. */
        const val READ_BACK_TOLERANCE_MPS = 0.001
    }
}
