package com.runningcoach.app

import com.runningcoach.data.EventDto
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

@Serializable
data class PendingLooseEvent(
    val event: EventDto,
    val from: LocalDate,
    val to: LocalDate,
)

@Serializable
data class PendingLooseEdit(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val planId: Long?,
    val eventId: Long,
    val date: LocalDate,
    val destination: LocalDate?,
    val eventIds: List<Long>,
    val today: LocalDate,
    val writes: List<PendingLooseEvent> = emptyList(),
    val sending: Boolean = false,
)

interface LooseEditRecovery {
    suspend fun pending(athleteId: String? = null): List<PendingLooseEdit>

    suspend fun begin(
        athleteId: String,
        ownerId: String,
        planId: Long?,
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
        eventIds: List<Long>,
        today: LocalDate,
    ): PendingLooseEdit?

    suspend fun expand(
        previous: PendingLooseEdit,
        next: PendingLooseEdit,
    ): Boolean

    suspend fun finish(pending: PendingLooseEdit): Boolean

    suspend fun <T> withPending(
        pending: PendingLooseEdit,
        block: suspend () -> T,
    ): T
}
