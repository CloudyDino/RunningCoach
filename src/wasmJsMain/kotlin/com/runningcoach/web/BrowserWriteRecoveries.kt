package com.runningcoach.web

import com.runningcoach.app.BrowserAcceptBatchRecovery
import com.runningcoach.app.BrowserAcceptRecovery
import com.runningcoach.app.BrowserLooseEditRecovery
import com.runningcoach.app.BrowserMoveRecovery
import com.runningcoach.app.BrowserPlanDetailsRecovery
import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.BrowserSpanChangeRecovery
import com.runningcoach.app.BrowserSpanCreateRecovery
import com.runningcoach.app.BrowserThresholdRecovery
import com.runningcoach.app.BrowserWorkoutDeleteRecovery
import com.runningcoach.app.SpanChangeRecovery
import com.runningcoach.app.SpanCreateRecovery
import com.runningcoach.app.ThresholdRecovery
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.data.BrowserWriteJournal

/**
 * Every write recovery of [ownerId]'s browser session, durable in the owner's database: each write reserves what it may
 * change and journals it before its first request, so a tab closed mid-write leaves it to check, never to send blindly
 * again. Span and threshold writes first create this browser's record when it has none. The pending lists read the same
 * [spanCreate], [spanChange] and [threshold] the services write through.
 */
internal class BrowserWriteRecoveries(
    ownerId: String,
) {
    private val database = browserDatabase(ownerId)
    private val journal = BrowserWriteJournal(database, ownerId)
    private val record = BrowserRecordPresence(database, ownerId)

    val spanCreate: SpanCreateRecovery = RecordedSpanCreates(BrowserSpanCreateRecovery(journal), record)
    val spanChange: SpanChangeRecovery = RecordedSpanChanges(BrowserSpanChangeRecovery(journal), record)
    val threshold: ThresholdRecovery = RecordedThresholds(BrowserThresholdRecovery(journal), record)

    /** All of them, for the session's services. */
    val forServices =
        WriteRecoveries(
            move = BrowserMoveRecovery(journal),
            delete = BrowserWorkoutDeleteRecovery(journal),
            loose = BrowserLooseEditRecovery(journal),
            planWrite = BrowserPlanWriteRecovery(journal),
            accept = BrowserAcceptRecovery(journal),
            acceptBatch = BrowserAcceptBatchRecovery(journal),
            threshold = threshold,
            planDetails = BrowserPlanDetailsRecovery(journal),
            spanCreate = spanCreate,
            spanChange = spanChange,
        ).also { check(it.absent().isEmpty()) { "Browser writes without recovery: ${it.absent()}" } }
}
