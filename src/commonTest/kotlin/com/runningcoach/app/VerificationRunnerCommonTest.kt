package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.VerificationScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class VerificationRunnerCommonTest {
    @Test
    fun missingFolderFailsBeforeReadingOtherData() =
        runTest {
            val session = FakeVerificationSession(folder = null, applied = false)
            val report = VerificationRunner(session).run(7, 0, null, null, VerificationScope.AfterCreate, "runner")
            assertEquals(CheckNames.WORKOUT_COUNT, report.checks.first().name)
            assertEquals(CheckStatus.FAIL, report.checks.first().status)
            assertEquals(listOf("folders"), session.calls)
        }

    @Test
    fun onlyAnAppliedFolderReadsTheAthletesCalendar() =
        runTest {
            for (applied in listOf(false, true)) {
                val session = FakeVerificationSession(FolderSnapshot(7, "Synthetic", LocalDate(2027, 1, 18)), applied)
                val report = VerificationRunner(session).run(7, 0, null, null, VerificationScope.AfterCreate, "runner")
                assertEquals(CheckStatus.PASS, report.checks.first { it.name == CheckNames.WORKOUT_COUNT }.status)
                assertEquals(
                    listOf("folders", "workouts:7", "plan:runner") +
                        (if (applied) listOf("events:runner:2027-01-19") else emptyList()) +
                        "preferences",
                    session.calls,
                )
            }
        }

    private class FakeVerificationSession(
        private val folder: FolderSnapshot?,
        private val applied: Boolean,
    ) : VerificationSession {
        val calls = mutableListOf<String>()
        override val verificationPreferences =
            object : PreferencesServices {
                override val preferences =
                    object : PreferencesAccess {
                        override suspend fun load(): AppPreferences {
                            calls += "preferences"
                            return AppPreferences(ownerAthleteId = "owner")
                        }

                        override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences =
                            error("Verification must not write preferences")
                    }
            }

        override suspend fun ownerFolders(): List<FolderSnapshot> {
            calls += "folders"
            return listOfNotNull(folder)
        }

        override suspend fun folderWorkouts(folderId: Long): List<PlanWorkout> {
            calls += "workouts:$folderId"
            return emptyList()
        }

        override suspend fun verificationTrainingPlan(athleteId: String): TrainingPlanDto {
            calls += "plan:$athleteId"
            return TrainingPlanDto(athleteId, if (applied) 7 else null)
        }

        override fun verificationToday(plan: TrainingPlanDto): LocalDate = LocalDate(2027, 1, 19)

        override suspend fun verificationFutureEvents(
            today: LocalDate,
            athleteId: String,
        ): List<CalendarEvent> {
            calls += "events:$athleteId:$today"
            return emptyList()
        }
    }
}
