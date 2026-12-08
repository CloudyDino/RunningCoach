package com.runningcoach.app

import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.AnchorCandidate

/** The fresh account state needed to validate a threshold change. */
interface ThresholdSession {
    val client: IntervalsClient
    val writes: WriteAccess

    suspend fun currentThresholdAnchor(athleteId: String): AnchorCandidate?

    suspend fun currentThresholdAnchor(
        athleteId: String,
        planFolderId: Long?,
    ): AnchorCandidate? = currentThresholdAnchor(athleteId)
}
