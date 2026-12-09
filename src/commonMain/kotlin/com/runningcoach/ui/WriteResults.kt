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
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.WrittenObject
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatShortDate
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext

/** What a write's result says when another write for the athlete was in flight, so nothing was sent. */
internal const val WRITE_BUSY = "Another write for this athlete is still running."

/** The receipt's headline once a plan or an edit is on [athleteName]'s calendar: "Applied to Alex Rivera's calendar." */
internal fun appliedHeadline(athleteName: String?): String = "Applied to ${calendarOf(athleteName)}."

/**
 * The headline of an Accept's receipt for what it [written]: [athleteName]'s settings, their calendar once it wrote the
 * workout's calendar event, else the folder of a plan that is not applied.
 */
internal fun acceptedHeadline(
    written: List<WrittenObject>,
    athleteName: String?,
): String =
    when {
        written.any { it.type == WrittenObject.SPORT_SETTINGS } -> "Written to ${athleteName ?: "the athlete"}'s intervals.icu settings."
        written.any { it.type == WrittenObject.EVENT } -> appliedHeadline(athleteName)
        else -> FOLDER_ONLY_HEADLINE
    }

/** The headline of an Accept that changed only the folder workout of a plan that is not applied to a calendar. */
internal const val FOLDER_ONLY_HEADLINE = "Written to the plan's folder; it isn't applied to a calendar."

/**
 * The receipt's muted line for a plan write [result]: how many workouts it wrote and, once it was applied in the place of
 * the plan the confirmed prompt [replaced] named with none left behind, from which day that plan's old workouts were
 * removed; then the checks when all pass. It gives no count of removed workouts: the write reports none, and the prompt's
 * count may be more than it deleted (a workout run or moved since was skipped).
 */
internal fun createdDetail(
    result: CreateResult.Success,
    replaced: ReplaceInfo?,
): String {
    val written = result.workoutIds.size
    val removedFrom =
        replaced
            ?.takeIf { result.applied && result.deleteFailure == null && it.futureWorkoutEventCount > 0 }
            ?.deleteFrom
    return listOfNotNull(
        "${countOf(written, "workout")} written",
        removedFrom?.let { "Old workouts from ${formatShortDate(it)} on removed" },
        checksPassed(result.report),
    ).joinToString(" · ")
}

/** The receipt's muted line for an Accept that wrote [written]: the workout, its calendar event, or the threshold setting. */
internal fun acceptedDetail(
    written: List<WrittenObject>,
    report: VerificationReport,
): String {
    val workouts = written.count { it.type == WrittenObject.WORKOUT }
    return listOfNotNull(
        workouts.takeIf { it > 0 }?.let { "${countOf(it, "workout")} written" },
        "calendar event updated".takeIf { written.any { it.type == WrittenObject.EVENT } },
        "Run threshold pace changed".takeIf { written.any { it.type == WrittenObject.SPORT_SETTINGS } },
        checksPassed(report),
    ).joinToString(" · ")
}

/** "12 of 12 checks pass" when every check of [report] does; null otherwise, as the failing ones are listed instead. */
private fun checksPassed(report: VerificationReport): String? {
    val n = report.checks.size
    return if (report.passed && n > 0) "$n of $n ${if (n == 1) "check passes" else "checks pass"}" else null
}

/**
 * What a plan write did: once applied, a receipt naming [athleteName]'s calendar, with what it wrote and removed of the
 * plan the confirmed prompt [replaced] named, and [onViewCalendar] when set; created only, the folder; or why nothing (or
 * only part) was written, with the free name [renamedTo] the plan took for writing again (QA-8). Old workouts left
 * behind and failing checks stay listed.
 */
@Composable
fun CreateResultView(
    result: CreateResult,
    athleteName: String? = null,
    replaced: ReplaceInfo? = null,
    renamedTo: String? = null,
    onViewCalendar: (() -> Unit)? = null,
) {
    when (result) {
        is CreateResult.Success -> {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                val headline =
                    if (result.applied) appliedHeadline(athleteName) else "Created the plan folder with ${result.workoutIds.size} workouts."
                Receipt(headline, createdDetail(result, replaced)) {
                    if (result.applied && onViewCalendar != null) AppButton("View in Calendar", onViewCalendar, kind = ButtonKind.PRIMARY)
                }
                result.deleteFailure?.let { Notice(it, tone = Tone.ATTENTION) }
                if (!result.report.passed) Panel(Modifier.fillMaxWidth()) { VerificationReportView(result.report) }
            }
        }
        is CreateResult.FolderExists ->
            Notice(renamedTo?.let { folderRenamedMessage(result.name, it) } ?: folderExistsMessage(result.name), tone = Tone.DANGER)
        is CreateResult.Failure ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Notice(result.message, tone = Tone.DANGER)
                renamedTo?.let { Muted(renamedAfterFailureText(it), small = false) }
            }
        CreateResult.Busy -> Notice(WRITE_BUSY, tone = Tone.ATTENTION)
        // The holder turns this into the replace dialog, or the card it updates, and never stores it as a result.
        is CreateResult.NeedsReplaceConfirmation -> Unit
    }
}

/**
 * Why Create wrote nothing: the owner's library has a folder named [name] already (AC 86). The default plan name avoids
 * the library's names only when they could be read, so this is what says to pick another.
 */
internal fun folderExistsMessage(name: String): String = "A folder named \"$name\" already exists; choose another plan name."

/** Why Create wrote nothing when the default plan name [name] was taken, and the free name [renamed] it now has (QA-8). */
internal fun folderRenamedMessage(
    name: String,
    renamed: String,
): String = "A folder named \"$name\" already exists, so the plan is now named \"$renamed\". Create it again."

/** After a failed write left a partial folder of its name: the free name [renamed] the plan now has (QA-8). */
internal fun renamedAfterFailureText(renamed: String): String = "The plan is now named \"$renamed\", so you can create it again."

/**
 * What an Accept did: once written and verified, a receipt naming what it changed ([acceptedHeadline]), with
 * [onViewCalendar] when set and it changed the calendar; else what was written before it stopped, what may have changed,
 * and the failing checks, each listed, as they are what to look at in intervals.icu.
 */
@Composable
fun AcceptResultView(
    result: AcceptResult,
    athleteName: String? = null,
    onViewCalendar: (() -> Unit)? = null,
) {
    when (result) {
        is AcceptResult.Success -> {
            // Only an edit that wrote the workout's calendar event changed the calendar.
            val calendar = result.written.any { it.type == WrittenObject.EVENT }
            Receipt(acceptedHeadline(result.written, athleteName), acceptedDetail(result.written, result.report)) {
                if (calendar && onViewCalendar != null) AppButton("View in Calendar", onViewCalendar, kind = ButtonKind.PRIMARY)
            }
            result.warning?.let { Notice(it, tone = Tone.ATTENTION) }
            if (!result.report.passed) Panel(Modifier.fillMaxWidth()) { VerificationReportView(result.report) }
        }
        is AcceptResult.VerificationFailed ->
            Panel(Modifier.fillMaxWidth()) {
                Notice("Written, but verification failed: ${result.failingChecks.joinToString(", ")}", tone = Tone.DANGER)
                result.warning?.let { Notice(it, tone = Tone.ATTENTION) }
                result.written.forEach { Muted("${it.type} ${it.id}") }
                VerificationReportView(result.report)
            }
        is AcceptResult.Failure ->
            Panel(Modifier.fillMaxWidth()) {
                Notice(result.message, tone = Tone.DANGER)
                if (result.written.isNotEmpty()) {
                    Muted("Already written to intervals.icu before it stopped:")
                    result.written.forEach { Muted("${it.type} ${it.id}") }
                }
                if (result.restored.isNotEmpty()) {
                    Muted("Written, then restored to the text before the edit:")
                    result.restored.forEach { Muted("${it.type} ${it.id}") }
                }
                if (result.uncertain.isNotEmpty()) {
                    Muted("May have been changed in intervals.icu; check the workout and the applied plan:")
                    result.uncertain.forEach { Muted("${it.type} ${it.id}") }
                }
            }
        is AcceptResult.NotWritable -> Notice("Not written: ${result.reason}.", tone = Tone.ATTENTION)
        AcceptResult.Busy -> Notice(WRITE_BUSY, tone = Tone.ATTENTION)
        AcceptResult.Stale ->
            Notice(
                "Not written: this suggestion is out of date (the plan, its settings, the fitness anchor or the threshold " +
                    "setting changed since the analysis); it is being analysed again.",
                tone = Tone.ATTENTION,
            )
    }
}

/** Each check of [report] with its status and detail; failing checks are highlighted. */
@Composable
fun VerificationReportView(report: VerificationReport) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text("Checks", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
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
                    CheckStatus.PASS, CheckStatus.SKIPPED -> "✓" to ext.successText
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
