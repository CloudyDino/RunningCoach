package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PlanWriter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/** The desktop's plan builder for [session]: its load errors and log, and today falling back to this computer's zone. */
class GeneratorHolder(
    session: AthleteSession,
    writer: PlanWriter,
    planDetailsWriter: PlanDetailsWriter,
    scope: CoroutineScope,
    compute: CoroutineDispatcher,
    onWritten: () -> Unit = {},
    onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
    onPlanGenerated: () -> Unit = {},
) : SharedGeneratorHolder(
        AppGeneratorSession(session, { loadErrorText(it, session) }, session.services.logger),
        writer,
        scope,
        compute,
        onWritten,
        onApplied,
        planDetailsWriter,
        session.services.logger,
        onPlanGenerated = onPlanGenerated,
    ) {
    companion object {
        const val FIELD_NAME = SharedGeneratorHolder.FIELD_NAME
        const val FIELD_CURRENT_VOLUME = SharedGeneratorHolder.FIELD_CURRENT_VOLUME
        const val FIELD_GOAL_TIME = SharedGeneratorHolder.FIELD_GOAL_TIME
        const val CEILING_SAVE_DELAY_MS = SharedGeneratorHolder.CEILING_SAVE_DELAY_MS
        const val AUTO_PREVIEW_DELAY_MS = SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS
        const val CALENDAR_UNREAD_NOTE = SharedGeneratorHolder.CALENDAR_UNREAD_NOTE
    }
}
