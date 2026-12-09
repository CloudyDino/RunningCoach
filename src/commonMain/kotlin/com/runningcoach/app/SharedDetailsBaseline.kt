package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.updateScoped

/** Persists newly seen shared values without overwriting a concurrent local plan edit. */
internal suspend fun persistSharedDetailsBaseline(
    preferences: PreferencesServices,
    local: PlanRecord,
    merged: PlanRecord,
) {
    if (local.sharedDetailsBaseline == merged.sharedDetailsBaseline &&
        local.sharedDetailsNotice == merged.sharedDetailsNotice
    ) {
        return
    }
    val key = local.folderId.toString()
    try {
        preferences.preferencesIo("save") { access ->
            access.updateScoped(setOf(PreferenceResources.plan(key))) { current ->
                if (current.plans[key] != local) {
                    current
                } else {
                    current.copy(plans = current.plans + (key to merged))
                }
            }
        }
    } catch (_: PreferencesException) {
        // Read-only analyses still use the merged record; saving its local baseline is only a cache update.
    }
}
