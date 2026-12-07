package com.runningcoach.app

import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import kotlinx.datetime.LocalDate

/** Read-only session operations used to verify a written plan. */
interface VerificationSession {
    val verificationPreferences: PreferencesServices
    val verificationOwnerId: String? get() = null

    suspend fun ownerFolders(): List<FolderSnapshot>

    suspend fun folderWorkouts(folderId: Long): List<PlanWorkout>

    suspend fun verificationTrainingPlan(athleteId: String): TrainingPlanDto

    fun verificationToday(plan: TrainingPlanDto): LocalDate

    suspend fun verificationFutureEvents(
        today: LocalDate,
        athleteId: String,
    ): List<CalendarEvent>
}
