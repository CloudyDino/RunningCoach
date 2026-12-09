package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.ScopedPreferencesAccess
import com.runningcoach.data.SharedPlanDetailsBaseline
import kotlin.test.Test
import kotlin.test.assertEquals

class SharedDetailsBaselineTest {
    @Test
    fun `read only analysis keeps the merged details when baseline caching is refused`() =
        kotlinx.coroutines.test.runTest {
            val local = PlanRecord(42, "owner", "athlete", "DANIELS")
            val shared = local.copy(goalTimeSec = 3500)
            val merged =
                local.copy(
                    goalTimeSec = 3500,
                    sharedDetailsBaseline = SharedPlanDetailsBaseline.from(shared),
                )
            val preferences =
                object : ScopedPreferencesAccess {
                    override suspend fun load() = AppPreferences(ownerAthleteId = "owner")

                    override suspend fun loadScoped(resources: Set<String>) = load()

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences =
                        throw PreferencesAccessException("read only")

                    override suspend fun updateScoped(
                        resources: Set<String>,
                        transform: (AppPreferences) -> AppPreferences,
                    ): AppPreferences {
                        assertEquals(setOf(PreferenceResources.plan("42")), resources)
                        throw PreferencesAccessException("read only")
                    }
                }

            persistSharedDetailsBaseline(
                object : PreferencesServices {
                    override val preferences = preferences
                },
                local,
                merged,
            )

            assertEquals(3500, merged.goalTimeSec)
            assertEquals(null, local.sharedDetailsBaseline)
        }
}
