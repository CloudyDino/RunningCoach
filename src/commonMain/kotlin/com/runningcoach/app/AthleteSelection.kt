package com.runningcoach.app

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Connected athlete selection and its epoch, shared by desktop and browser sessions. */
internal class AthleteSelection(
    private val ownerId: String,
    athleteIds: List<String>,
) {
    private val lock = CoordinatorLock()
    private val ids = MutableStateFlow(athleteIds)
    private val selected = MutableStateFlow(ownerId)
    private var epoch = 0L
    private val changes =
        MutableSharedFlow<AthleteSelectionChange>(
            replay = 1,
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    init {
        requireValidIds(athleteIds)
        changes.tryEmit(AthleteSelectionChange(ownerId, 0))
    }

    val athletes: StateFlow<List<String>> = ids.asStateFlow()
    val selectedAthleteId: StateFlow<String> = selected.asStateFlow()
    val selectionChanges = changes.asSharedFlow()
    val athleteIds: List<String> get() = ids.value
    val selectionEpoch: Long get() = lock.withLock { epoch }

    fun setCoached(coachedIds: List<String>) =
        lock.withLock {
            val next = athleteIds(ownerId, coachedIds)
            requireValidIds(next)
            ids.value = next
            if (selected.value !in next) selectId(ownerId)
        }

    fun select(athleteId: String) =
        lock.withLock {
            require(athleteId in ids.value) { "Unknown athlete id: $athleteId" }
            selectId(athleteId)
        }

    private fun selectId(athleteId: String) {
        if (selected.value != athleteId) {
            epoch++
            selected.value = athleteId
            changes.tryEmit(AthleteSelectionChange(athleteId, epoch))
        }
    }

    private fun requireValidIds(list: List<String>) =
        require(list.firstOrNull() == ownerId && list.distinct() == list) {
            "athleteIds must start with the owner and repeat no id: $list"
        }

    companion object {
        fun athleteIds(
            ownerId: String,
            coachedIds: List<String>,
        ): List<String> = (listOf(ownerId) + coachedIds).distinct()
    }
}
