package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.BrowserSpanChangeRecovery
import com.runningcoach.app.BrowserSpanCreateRecovery
import com.runningcoach.app.BrowserThresholdRecovery
import com.runningcoach.app.ThresholdSession
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsApiException

// Time off and threshold writes recovered over one journal, built directly for tests; the app builds them in its
// SessionGraph from BrowserWriteRecoveries.

/** Time off on [session] with span recovery over [journal], this browser's record ensured through [record]. */
internal fun BrowserTimeOffSession(
    session: BrowserSession,
    reads: AthleteReads,
    store: BrowserPreferencesStore,
    journal: BrowserWriteJournal,
    record: BrowserRecordPresence,
    errorText: (IntervalsApiException) -> String,
): BrowserTimeOffSession {
    val creates = RecordedSpanCreates(BrowserSpanCreateRecovery(journal), record)
    val changes = RecordedSpanChanges(BrowserSpanChangeRecovery(journal), record)
    return BrowserTimeOffSession(session, reads, store, creates, changes, AvailabilityService(session, creates, changes), errorText)
}

/** Threshold writes on [session] with recovery over [journal], this browser's record ensured through [record]. */
internal fun BrowserThreshold(
    session: ThresholdSession,
    athleteIds: () -> List<String>,
    selectedAthleteId: () -> String,
    journal: BrowserWriteJournal,
    record: BrowserRecordPresence,
): BrowserThreshold {
    val recovery = RecordedThresholds(BrowserThresholdRecovery(journal), record)
    return BrowserThreshold(ThresholdWriter(session, recovery), recovery, athleteIds, selectedAthleteId)
}
