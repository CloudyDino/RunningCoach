package com.runningcoach.web

import com.runningcoach.ui.PendingWrites
import com.runningcoach.ui.PlanHistoryGate
import com.runningcoach.ui.PlanRecovery
import com.runningcoach.ui.SuggestionsRecovery
import com.runningcoach.ui.WebAcceptRecovery
import com.runningcoach.ui.WebThreshold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The session's unfinished suggestion writes, read again when Suggestions opens and after every write: the browser's
 * Accept and its batches, its plan writes, its plan-details changes and its threshold changes. None of them sends a
 * write; each entry is checked or released by hand (SPEC 256-261, 279-280).
 */
internal class BrowserSuggestionsRecovery(
    private val accept: WebAcceptRecovery,
    private val threshold: WebThreshold,
    private val details: PendingWrites,
    private val plans: PlanRecovery,
    private val selected: () -> String,
    private val gate: PlanHistoryGate,
) : SuggestionsRecovery {
    private val mutable = MutableStateFlow(false)
    override val busy: StateFlow<Boolean> = mutable.asStateFlow()

    override suspend fun refresh() {
        mutable.value = true
        try {
            accept.refresh()
            threshold.refresh()
            details.refresh()
            plans.refresh(selected())
            if (gate.state.value.ready) gate.refresh(selected())
        } finally {
            mutable.value = false
        }
    }
}
