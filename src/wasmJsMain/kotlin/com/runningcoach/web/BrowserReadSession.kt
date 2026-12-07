package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.ConnectedSession
import com.runningcoach.app.WriteAccess
import com.runningcoach.data.IntervalsClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.TimeZone
import kotlin.time.Clock

/** A connected session that exposes reads but never starts a plan write. */
internal class BrowserReadSession(
    override val client: IntervalsClient,
    override val ownerId: String,
    athleteIds: List<String>,
) : ConnectedSession {
    val reads = AthleteReads(client, ownerId, athleteIds, { Clock.System.now() }, { TimeZone.currentSystemDefault() })
    override val selectedAthleteId get() = reads.selectedAthleteId
    override val selectionEpoch get() = reads.selectionEpoch
    override val athleteIds get() = reads.athleteIds
    override val writes: WriteAccess = NoBrowserWrites

    override fun setCoached(coachedIds: List<String>) = reads.setCoached(coachedIds)

    override fun select(athleteId: String) = reads.select(athleteId)

    override fun close() = client.close()
}

private object NoBrowserWrites : WriteAccess {
    override val inFlight = MutableStateFlow<Set<String>>(emptySet())
    override val finishedWrites = MutableStateFlow(0L)

    override suspend fun <T> runOrBusy(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T = busy

    override fun close(): Boolean = true

    override fun reopen() = Unit
}
