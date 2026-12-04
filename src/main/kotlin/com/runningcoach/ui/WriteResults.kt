package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.app.CreateResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.VerificationReport
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext

/** What a plan write did: the created folder and its checks, or why nothing (or only part) was written. */
@Composable
fun CreateResultView(result: CreateResult) {
    when (result) {
        is CreateResult.Success -> {
            Panel(Modifier.fillMaxWidth()) {
                val applied = if (result.applied) " and applied it" else ""
                Notice(
                    "Created the plan folder with ${result.workoutIds.size} workouts$applied.",
                    tone = Tone.SUCCESS,
                    icon = AppIcons.Check,
                )
                result.deleteFailure?.let { Notice(it, tone = Tone.ATTENTION) }
                VerificationReportView(result.report)
            }
        }
        is CreateResult.FolderExists ->
            Notice(
                "A folder named \"${result.name}\" already exists; choose another plan name.",
                tone = Tone.DANGER,
            )
        is CreateResult.Failure -> Notice(result.message, tone = Tone.DANGER)
        CreateResult.Busy -> Notice("Another write for this athlete is still running.", tone = Tone.ATTENTION)
        // The holder turns this into the replace dialog and never stores it as a result.
        is CreateResult.NeedsReplaceConfirmation -> Unit
    }
}

/** Each check of [report] with its status and detail; failing checks are highlighted. */
@Composable
fun VerificationReportView(report: VerificationReport) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text("Checks", style = MaterialTheme.typography.titleSmall)
            if (report.passed) {
                Tag("${report.checks.size} of ${report.checks.size} pass", Tone.SUCCESS)
            } else {
                Tag("${report.failing.size} failing", Tone.DANGER)
            }
        }
        report.checks.forEach { check ->
            val (mark, tone) =
                when (check.status) {
                    CheckStatus.FAIL -> "✕" to MaterialTheme.colorScheme.error
                    CheckStatus.INFO -> "ℹ" to MaterialTheme.colorScheme.onSurfaceVariant
                    CheckStatus.PASS, CheckStatus.SKIPPED -> "✓" to ext.success
                }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text(mark, style = MaterialTheme.typography.bodySmall, color = tone)
                Column(Modifier.weight(1f)) {
                    Text(check.name, style = MaterialTheme.typography.bodyMedium)
                    if (check.detail.isNotBlank()) Muted(check.detail)
                }
            }
        }
    }
}
