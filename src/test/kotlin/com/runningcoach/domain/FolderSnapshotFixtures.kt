package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Temporary desktop fixture while dependent tests migrate to kotlinx dates. */
fun FolderSnapshot(
    id: Long,
    name: String,
    startDate: LocalDate,
): FolderSnapshot = FolderSnapshot(id, name, startDate.toKotlinLocalDate())
