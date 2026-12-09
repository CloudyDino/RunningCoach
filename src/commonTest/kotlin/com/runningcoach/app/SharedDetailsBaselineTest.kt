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
    fun `a converged pending field is persisted even when its baseline is unchanged`() =
        kotlinx.coroutines.test.runTest {
            val shared = PlanRecord(42, "owner", "athlete", "DANIELS", goalTimeSec = 3600)
            val local =
                shared.copy(
                    sharedDetailsBaseline = SharedPlanDetailsBaseline.from(shared),
                    sharedDetailsPending = setOf(PlanDetailsBlock.GOAL),
                )
            val merged =
                requireNotNull(
                    PlanDetailsBlock.withSharedDetails(local, PlanDetailsBlock.descriptionFor(shared, null), "owner", "athlete", 42),
                )
            var stored = AppPreferences(plans = mapOf("42" to local))
            val access =
                object : ScopedPreferencesAccess {
                    override suspend fun load() = stored

                    override suspend fun loadScoped(resources: Set<String>) = load()

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
                        stored = transform(stored)
                        return stored
                    }

                    override suspend fun updateScoped(
                        resources: Set<String>,
                        transform: (AppPreferences) -> AppPreferences,
                    ) = update(transform)
                }

            persistSharedDetailsBaseline(
                object : PreferencesServices {
                    override val preferences = access
                },
                local,
                merged,
            )

            assertEquals(emptySet(), stored.plans.getValue("42").sharedDetailsPending)
            assertEquals(merged, stored.plans.getValue("42"))
        }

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

    @Test
    fun `a pending ceiling does not block saving a remote goal baseline`() =
        kotlinx.coroutines.test.runTest {
            val previous =
                PlanRecord(
                    42,
                    "owner",
                    "athlete",
                    "DANIELS",
                    goalTimeSec = 3600,
                    volumeCeilingMeters = 20000.0,
                    volumeCeilingMetersConfigured = true,
                )
            val baseline = SharedPlanDetailsBaseline.from(previous)
            val local =
                previous.copy(
                    volumeCeilingMeters = 24000.0,
                    sharedDetailsBaseline = baseline,
                    sharedDetailsPending = setOf(PlanDetailsBlock.VOLUME_CEILING_METERS),
                )
            val shared = previous.copy(goalTimeSec = 3500)
            val merged =
                requireNotNull(
                    PlanDetailsBlock.withSharedDetails(
                        local,
                        PlanDetailsBlock.descriptionFor(shared, null),
                        "owner",
                        "athlete",
                        42,
                    ),
                )
            var stored = AppPreferences(ownerAthleteId = "owner", plans = mapOf("42" to local))
            val access =
                object : ScopedPreferencesAccess {
                    override suspend fun load() = stored

                    override suspend fun loadScoped(resources: Set<String>) = load()

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
                        stored = transform(stored)
                        return stored
                    }

                    override suspend fun updateScoped(
                        resources: Set<String>,
                        transform: (AppPreferences) -> AppPreferences,
                    ): AppPreferences {
                        assertEquals(setOf(PreferenceResources.plan("42")), resources)
                        stored = transform(stored)
                        return stored
                    }
                }

            persistSharedDetailsBaseline(
                object : PreferencesServices {
                    override val preferences = access
                },
                local,
                merged,
            )

            val saved = stored.plans.getValue("42")
            assertEquals(3500, saved.goalTimeSec)
            assertEquals(3500, saved.sharedDetailsBaseline?.goalTimeSec)
            assertEquals(20000.0, saved.sharedDetailsBaseline?.volumeCeilingMeters)
            assertEquals(24000.0, saved.volumeCeilingMeters)
            assertEquals(setOf(PlanDetailsBlock.VOLUME_CEILING_METERS), saved.sharedDetailsPending)
        }
}
