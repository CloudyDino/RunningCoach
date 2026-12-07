package com.runningcoach.app

import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/** Enough identity and reviewed text to inspect a possibly incomplete Accept after a restart. */
@Serializable
data class PendingAccept(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long,
    val workoutId: Long,
    val beforeName: String,
    val beforeText: String,
    val afterName: String,
    val afterText: String,
    val eventId: Long? = null,
    val eventDate: LocalDate? = null,
)

interface AcceptRecovery {
    suspend fun pending(athleteId: String): List<PendingAccept>

    suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        beforeName: String,
        beforeText: String,
        afterName: String,
        afterText: String,
    ): PendingAccept?

    suspend fun addEvent(
        pending: PendingAccept,
        eventId: Long,
        eventDate: LocalDate,
    ): PendingAccept?

    suspend fun finish(pending: PendingAccept): Boolean

    suspend fun <T> withPending(
        pending: PendingAccept,
        block: suspend () -> T,
    ): T
}

class AcceptRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
