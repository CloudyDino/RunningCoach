package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.ConnectedSession
import com.runningcoach.data.IntervalsClient
import kotlinx.datetime.TimeZone
import kotlin.time.Clock

/**
 * A connected browser session: its reads, and the one write gate every browser write of the session runs under
 * ([BrowserCalendarSession] takes it), so a key replace or a log out is refused while a write runs, as on the desktop,
 * and none starts while either is under way.
 */
internal class BrowserReadSession(
    override val client: IntervalsClient,
    override val ownerId: String,
    athleteIds: List<String>,
) : ConnectedSession {
    val reads = AthleteReads(client, ownerId, athleteIds, { Clock.System.now() }, { TimeZone.currentSystemDefault() })
    override val selectedAthleteId get() = reads.selectedAthleteId
    override val selectionEpoch get() = reads.selectionEpoch
    override val athleteIds get() = reads.athleteIds
    override val writes = BrowserWriteCoordinator(ownerId)

    override fun setCoached(coachedIds: List<String>) = reads.setCoached(coachedIds)

    override fun select(athleteId: String) = reads.select(athleteId)

    override fun close() = client.close()
}
