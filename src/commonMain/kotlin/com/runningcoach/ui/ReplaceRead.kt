package com.runningcoach.ui

import com.runningcoach.app.CreateResult

/**
 * What applying a revision of the analysed plan replaces in [athleteId]'s calendar, read when its card was built or
 * opened (SPEC AC 69, 146): [prompt], which the card shows and whose token its Apply writes with, null when it couldn't
 * be read, so Apply stays off; [changed] once a write found the calendar changed since it was shown, [prompt] being that
 * write's fresh read.
 */
data class ReplaceRead(
    val athleteId: String,
    val prompt: CreateResult.NeedsReplaceConfirmation?,
    val changed: Boolean = false,
) {
    /** The read Apply writes with while [selected] is the athlete it was read for; none once another is selected. */
    fun applying(selected: String): CreateResult.NeedsReplaceConfirmation? = prompt.takeIf { selected == athleteId }
}
