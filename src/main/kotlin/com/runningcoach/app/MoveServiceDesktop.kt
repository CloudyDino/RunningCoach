package com.runningcoach.app

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** [MoveService.preview] for a desktop caller holding a `java.time` destination. */
suspend fun MoveService.preview(
    folderId: Long,
    sourceWorkoutId: Long,
    destination: LocalDate,
): MovePreviewResult = preview(folderId, sourceWorkoutId, destination.toKotlinLocalDate())
