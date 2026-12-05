package com.runningcoach.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DialogShown
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.ext

/** What applying a newly generated plan does to the applied one (AC 89). */
internal const val NEW_PLAN_REPLACES = "Applying the new plan replaces it."

/** The replace prompt's last sentence when the athlete's time zone is unknown, so no old workout is deleted. */
internal const val OLD_WORKOUTS_KEPT_NO_TIMEZONE =
    "Old workouts won't be deleted because the athlete's time zone is unknown; remove them in intervals.icu."

/**
 * The replace prompt's text: the applied plan [info] names, the [consequence] of replacing it, then how many of its
 * planned workouts replacing it deletes, and from which day, or that none is deleted without the athlete's time zone.
 */
internal fun replacePlanText(
    info: ReplaceInfo,
    consequence: String,
): String {
    val from = info.deleteFrom ?: return "\"${info.currentPlanName}\" is applied. $consequence $OLD_WORKOUTS_KEPT_NO_TIMEZONE"
    val count = info.futureWorkoutEventCount
    val workouts = countOf(count, "planned workout")
    return "\"${info.currentPlanName}\" is applied. $consequence $workouts from ${from.format(Dates.weekdayDayMonth)} on " +
        "will be deleted from intervals.icu."
}

/**
 * A revision's warning (QA-5): what it [changes] in the plan ("Removes 5 workouts and eases 5"; null: not summed up), then
 * that the plan is rewritten in intervals.icu from the day [info] deletes from, with the exact count of planned workouts
 * the write replaces, so a one-week change never reads as the whole plan deleted. Without the athlete's time zone
 * nothing is deleted, and it says so ([OLD_WORKOUTS_KEPT_NO_TIMEZONE]).
 */
internal fun revisionReplaceText(
    info: ReplaceInfo,
    changes: String?,
): String {
    val rewritten = changes?.let { "$it; the plan is rewritten in intervals.icu" } ?: "The plan is rewritten in intervals.icu"
    val from = info.deleteFrom ?: return "$rewritten. $OLD_WORKOUTS_KEPT_NO_TIMEZONE"
    val replaced = countOf(info.futureWorkoutEventCount, "planned workout")
    return "$rewritten from ${from.format(Dates.weekdayDayMonth)} ($replaced replaced)."
}

/**
 * What a replace's review sheet shows besides what it deletes: the plan's [kind] in its caption, the [adjective] its title
 * calls the plan ("realigned", "revised", "new"), the athlete [athleteName] whose calendar it is applied to, the
 * workouts it [adds], the goal it moves [goal] (before to after, in seconds) and the [days] it replaces, each when known.
 * A revision of the applied plan (an Away or Realign card's, [revision]) states its deletion as a rewrite
 * ([revisionReplaceText]) led by what it [changes]; a new plan as a replace ([replacePlanText]).
 */
internal data class ReplaceReview(
    val kind: String = "New plan",
    val adjective: String = "new",
    val athleteName: String? = null,
    val adds: AddedWorkouts? = null,
    val goal: Pair<Int, Int>? = null,
    val days: List<DayChange> = emptyList(),
    val revision: Boolean = false,
    val changes: String? = null,
)

/** The review's deletion sentence for the plan [info] names: a revision's rewrite, else the replace's [consequence]. */
internal fun reviewDeletionText(
    info: ReplaceInfo,
    consequence: String,
    review: ReplaceReview,
): String = if (review.revision) revisionReplaceText(info, review.changes) else replacePlanText(info, consequence)

/** The review sheet of the new [plan] the plan builder applies to [athleteName]'s calendar: the workouts it adds. */
internal fun newPlanReview(
    plan: GeneratedPlan?,
    athleteName: String?,
): ReplaceReview {
    val dates = plan?.workouts?.map { it.date }.orEmpty()
    val adds = if (dates.isEmpty()) null else AddedWorkouts(dates.size, dates.min(), dates.max())
    return ReplaceReview(athleteName = athleteName, adds = adds)
}

/** The review sheet's caption, as in "Realign · review before applying". */
internal fun reviewCaption(review: ReplaceReview): String = "${review.kind} · review before applying"

/** The review sheet's title, as in "Apply the realigned plan to Alex Rivera's calendar?". */
internal fun reviewTitle(review: ReplaceReview): String = "Apply the ${review.adjective} plan to ${calendarOf(review.athleteName)}?"

/** The review sheet's Apply button, naming the athlete by first name: "Apply to Alex's calendar". */
internal fun applyLabel(review: ReplaceReview): String = "Apply to ${calendarOf(review.athleteName?.let(::firstName))}"

/** What the write adds, as in "Adds 63 workouts from Thu 10 Dec to Sun 21 Mar." */
internal fun addsText(adds: AddedWorkouts): String =
    "Adds ${countOf(adds.count, "workout")} from ${adds.first.format(Dates.weekdayDayMonth)} to " +
        "${adds.last.format(Dates.weekdayDayMonth)}."

/** The goal line, as in "Goal moves from 1:45:00 to 1:46:03." */
internal fun goalMoveText(goal: Pair<Int, Int>): String =
    "Goal moves from ${formatDuration(goal.first.toLong())} to ${formatDuration(goal.second.toLong())}."

/** Replaced days the review sheet lists before "Show all". */
internal const val REVIEW_DAYS = 4

/**
 * Asks before a plan replaces the applied one [info] names, saying the [consequence] (AC 89, SPEC AC 69): a generated
 * plan's, a revised one's or a realigned one's, in a review sheet ([ReplaceReviewSheet]) showing what [review] knows of
 * it. Nothing is written until [onConfirm]; [onDecline] sends nothing. While it shows, the app's shortcuts are off
 * ([DialogShown]).
 */
@Composable
internal fun ReplacePlanDialog(
    info: ReplaceInfo,
    consequence: String,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
    review: ReplaceReview = ReplaceReview(),
) {
    DialogShown()
    Dialog(onDecline, DialogProperties(usePlatformDefaultWidth = false)) {
        ReplaceReviewSheet(info, consequence, review, onConfirm, onDecline, Modifier.padding(Spacing.pane))
    }
}

/**
 * The review before a replace writes anything: its caption and title, then what it adds, what it deletes from
 * intervals.icu ([reviewDeletionText], the warning) and the goal it moves, the days it replaces (the first [REVIEW_DAYS],
 * then all on request), and Apply, naming the athlete, or Cancel.
 */
@Composable
internal fun ReplaceReviewSheet(
    info: ReplaceInfo,
    consequence: String,
    review: ReplaceReview,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var allDays by remember { mutableStateOf(false) }
    Surface(
        modifier.widthIn(max = TriageSize.sheetWidth),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(Strokes.hairline, MaterialTheme.colorScheme.primary),
        shadowElevation = Elevation.overlay,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(Spacing.section),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            Cap(reviewCaption(review))
            Text(reviewTitle(review), style = MaterialTheme.typography.titleMedium)
            review.adds?.let { Fact(AppIcons.Plus, ext.successText) { Text(addsText(it), style = MaterialTheme.typography.bodyMedium) } }
            Fact(
                AppIcons.Warning,
                ext.attentionText,
            ) { Text(reviewDeletionText(info, consequence, review), style = MaterialTheme.typography.bodyMedium) }
            review.goal?.let { Fact(AppIcons.Info, MaterialTheme.colorScheme.onSurfaceVariant) { Muted(goalMoveText(it), small = false) } }
            if (review.days.isNotEmpty()) {
                val shown = if (allDays) review.days else review.days.take(REVIEW_DAYS)
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    shown.forEach { DayChangeRow(it) }
                }
                if (review.days.size > REVIEW_DAYS) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                        Muted("Showing ${shown.size} of ${review.days.size} replaced days")
                        if (!allDays) AppButton("Show all", { allDays = true }, kind = ButtonKind.GHOST)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(applyLabel(review), onConfirm, kind = ButtonKind.PRIMARY)
                AppButton("Cancel", onDecline, kind = ButtonKind.GHOST)
            }
        }
    }
}

/** One fact of the review: [icon] in [tint], then [content]. */
@Composable
private fun Fact(
    icon: ImageVector,
    tint: Color,
    content: @Composable () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.ml)) {
        Icon(icon, null, Modifier.padding(top = Spacing.xxs).size(IconSize.inline), tint = tint)
        Box(Modifier.weight(1f)) { content() }
    }
}

/** A replaced day: its date, then what it holds now struck through and what it will hold. */
@Composable
internal fun DayChangeRow(day: DayChange) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Text(
            day.label,
            Modifier.width(TriageSize.dayLabel),
            style = DataStyles.small,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        WorkoutChange(day.now.map { it.spec() }, day.proposed.map { it.spec() }, Modifier.weight(1f))
    }
}
