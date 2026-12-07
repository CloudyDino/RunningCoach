package com.runningcoach.app

import kotlinx.datetime.LocalDate

private fun unavailable(): Nothing = throw AcceptRecoveryException(AcceptService.BROWSER_WRITE_RECOVERY)

/** Refuses every browser Accept, before any read, until [browserAcceptService] supplies durable recovery. */
internal actual fun defaultAcceptRecovery(): AcceptRecovery? =
    object : AcceptRecovery {
        override suspend fun pending(athleteId: String?): List<PendingAccept> = unavailable()

        override suspend fun begin(
            athleteId: String,
            ownerId: String,
            folderId: Long,
            workoutId: Long,
            analysedToday: LocalDate?,
        ): PendingAccept = unavailable()

        override suspend fun expand(
            pending: PendingAccept,
            next: PendingAccept,
        ): PendingAccept = unavailable()

        override suspend fun finish(pending: PendingAccept): Boolean = unavailable()

        override suspend fun <T> withPending(
            pending: PendingAccept,
            block: suspend () -> T,
        ): T = unavailable()
    }
