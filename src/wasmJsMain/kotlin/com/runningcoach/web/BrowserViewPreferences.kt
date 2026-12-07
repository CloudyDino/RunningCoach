package com.runningcoach.web

import com.runningcoach.app.preferenceReadResources
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import kotlinx.coroutines.CancellationException

internal class BrowserViewPreferences(
    private val store: BrowserPreferencesStore,
    private val ownerId: String,
    private val upgrade: suspend (String, Long) -> BrowserPlanHistoryResult,
) {
    suspend fun load(
        athleteId: String,
        folderId: Long?,
    ): AppPreferences? {
        val resources = preferenceReadResources(athleteId, ownerId, folderId)
        val preferences =
            try {
                store.load(ownerId, resources)?.preferences
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Browser plan history unavailable: ${e::class.simpleName}")
                return null
            }
        if (folderId == null || preferences?.plans?.get("$folderId")?.external != true) return preferences
        return try {
            when (val result = upgrade(athleteId, folderId)) {
                BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing ->
                    store.load(ownerId, resources)?.preferences ?: preferences
                BrowserPlanHistoryResult.Busy -> {
                    println("Plan details refresh deferred: another change is in progress.")
                    preferences
                }
                is BrowserPlanHistoryResult.Refused -> {
                    println("Plan details refresh refused: ${result.message}")
                    preferences
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Plan details refresh failed: ${e::class.simpleName}")
            preferences
        }
    }
}
