package com.runningcoach.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.runningcoach.domain.Suggestion
import com.runningcoach.ui.components.AppButton

/**
 * An Away card's plan diff (SPEC AC 62): each workout it changes with its date ([PlanDiff]); then its notes
 * ([awayCardNotes]), such as its goal line (AC 214) and the later-race note, and, when [onRealign] is set, the Realign
 * action that opens the Realign card instead (AC 77).
 */
@Composable
internal fun AwayCardBody(
    suggestion: Suggestion,
    onRealign: (() -> Unit)? = null,
) {
    PlanDiff(suggestion.planDiff, "Date")
    awayCardNotes(suggestion).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    onRealign?.let { AppButton("Realign", it) }
}
