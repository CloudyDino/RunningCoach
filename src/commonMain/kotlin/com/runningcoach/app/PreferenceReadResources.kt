package com.runningcoach.app

import com.runningcoach.data.PreferenceResources

/** Resources on which an athlete's safety-history read depends. */
internal fun preferenceReadResources(
    athleteId: String,
    ownerId: String?,
    folderId: Long? = null,
): Set<String> =
    buildSet {
        add(PreferenceResources.athlete(athleteId))
        if (folderId != null) {
            add(PreferenceResources.plan("$folderId"))
            add(if (ownerId != null) WriteReservations.plan(ownerId, folderId) else "*")
        }
    }
