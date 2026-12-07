package com.runningcoach.web

import com.runningcoach.app.AthleteSelection
import com.runningcoach.app.ConnectedSession
import com.runningcoach.app.WriteAccess
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.KeyValueStore
import kotlinx.coroutines.flow.StateFlow

/** In-memory Web Storage; [failing] makes every call throw, as a browser that blocks site data does. */
internal class FakeStorage : KeyValueStore {
    val entries = linkedMapOf<String, String>()
    var failing = false

    /** Fails only the writes this accepts, as a quota error on one particular record would. */
    var failWrite: (String) -> Boolean = { false }

    /** The writes [failWrite] rejected, in order. */
    val rejected = mutableListOf<String>()

    override fun get(key: String): String? = check().let { entries[key] }

    override fun set(
        key: String,
        value: String,
    ) {
        check()
        if (failWrite(value)) {
            rejected += value
            throw IllegalStateException("QuotaExceededError")
        }
        entries[key] = value
    }

    override fun remove(key: String) {
        check()
        entries.remove(key)
    }

    private fun check() {
        if (failing) throw IllegalStateException("SecurityError: storage is disabled")
    }
}

/** A page address with the history rewrites and navigations made to it. */
internal class FakeLocation(
    override var href: String,
) : BrowserLocation {
    val replaced = mutableListOf<String>()
    val assigned = mutableListOf<String>()

    override fun replace(url: String) {
        replaced += url
        href = url
    }

    override fun assign(url: String) {
        assigned += url
    }
}

/** The smallest session the connect flow can manage; it owns and closes [client]. */
internal class TestSession(
    override val client: IntervalsClient,
    override val ownerId: String,
    athleteIds: List<String>,
) : ConnectedSession {
    private val selection = AthleteSelection(ownerId, athleteIds)
    override val writes: WriteAccess = WriteCoordinator()
    override val selectedAthleteId: StateFlow<String> = selection.selectedAthleteId
    override val selectionEpoch: Long get() = selection.selectionEpoch
    override val athleteIds: List<String> get() = selection.athleteIds
    var closed = false

    override fun setCoached(coachedIds: List<String>) = selection.setCoached(coachedIds)

    override fun select(athleteId: String) = selection.select(athleteId)

    override fun close() {
        closed = true
        client.close()
    }
}
