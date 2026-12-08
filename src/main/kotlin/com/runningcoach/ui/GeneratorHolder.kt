package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.datetime.toKotlinLocalDate

private class DesktopGeneratorSession(
    private val session: AthleteSession,
) : GeneratorSession,
    PlanWriteSession by session {
    override fun generatorToday(plan: TrainingPlanDto) = session.today(plan).toKotlinLocalDate()

    override fun generatorLoadError(error: IntervalsApiException) = loadErrorText(error, session)

    override fun generatorLog(message: String) = session.services.logger(message)
}

class GeneratorHolder(
    session: AthleteSession,
    writer: PlanWriter,
    scope: CoroutineScope,
    compute: CoroutineDispatcher,
    onWritten: () -> Unit = {},
    onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
) : SharedGeneratorHolder(
        DesktopGeneratorSession(session),
        writer,
        scope,
        compute,
        onWritten,
        onApplied,
        PlanDetailsWriter(session, null),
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
