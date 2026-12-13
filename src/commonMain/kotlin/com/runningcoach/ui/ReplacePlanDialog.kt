package com.runningcoach.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatShortDate
import com.runningcoach.ui.components.AdaptiveSheet
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.format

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
    return "\"${info.currentPlanName}\" is applied. $consequence $workouts from ${formatShortDate(from)} on " +
        "will be deleted from intervals.icu. Workouts before ${formatShortDate(from)} will be kept."
}

/**
 * What a replace's review sheet shows besides what it deletes ([replacePlanText]): the plan's [kind] in its caption, the
 * [adjective] its title calls the plan ("new"), the athlete [athleteName] whose calendar it is applied to, the workouts
 * it [adds], the goal it moves [goal] (before to after, in seconds) and the [days] it replaces, each when known.
 */
internal data class ReplaceReview(
    val kind: String = "New plan",
    val adjective: String = "new",
    val athleteName: String? = null,
    val adds: AddedWorkouts? = null,
    val goal: Pair<Int, Int>? = null,
    val days: List<DayChange> = emptyList(),
)

/** The review sheet of the new [plan] the plan builder applies to [athleteName]'s calendar: the workouts it adds. */
internal fun newPlanReview(
    plan: GeneratedPlan?,
    athleteName: String?,
): ReplaceReview {
    val dates = plan?.workouts?.map { it.date }.orEmpty()
    val adds = if (dates.isEmpty()) null else AddedWorkouts(dates.size, dates.min(), dates.max())
    return ReplaceReview(athleteName = athleteName, adds = adds)
}

/** The review sheet's caption, as in "New plan · review before applying". */
internal fun reviewCaption(review: ReplaceReview): String = "${review.kind} · review before applying"

/** The review sheet's title, as in "Apply the new plan to Alex Rivera's calendar?". */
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
 * Asks before the plan builder's plan replaces the applied one [info] names, saying the [consequence] (AC 89), in a
 * review sheet ([ReplaceReviewSheet]) showing what [review] knows of it. Nothing is written until [onConfirm]; [onDecline] sends nothing. While it shows, the app's shortcuts are off
 * ([DialogShown]).
 */
@Composable
internal fun ReplacePlanDialog(
    info: ReplaceInfo,
    consequence: String,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
    review: ReplaceReview = ReplaceReview(),
    confirmEnabled: Boolean = true,
) {
    // On a phone, a full-screen sheet with Apply and Cancel stacked in a bar that stays in view; ✕ and Back decline.
    AdaptiveSheet(
        onDecline,
        reviewCaption(review),
        actions = {
            AppButton(applyLabel(review), onConfirm, kind = ButtonKind.PRIMARY, enabled = confirmEnabled, fullWidth = true)
            AppButton("Cancel", onDecline, kind = ButtonKind.SECONDARY, fullWidth = true)
        },
        content = { ReviewFacts(info, consequence, review) },
    ) {
        ReplaceReviewSheet(info, consequence, review, onConfirm, onDecline, Modifier.padding(Spacing.pane), confirmEnabled)
    }
}

/**
 * The review before a replace writes anything: its caption and title, then what it adds, what it deletes from
 * intervals.icu ([replacePlanText], the warning) and the goal it moves, the days it replaces (the first [REVIEW_DAYS],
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
    confirmEnabled: Boolean = true,
) {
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
            ReviewFacts(info, consequence, review)
            // Cancel moves under Apply only when the row has no room for both, so neither is ever squeezed (R1).
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(applyLabel(review), onConfirm, kind = ButtonKind.PRIMARY, enabled = confirmEnabled)
                AppButton("Cancel", onDecline, kind = ButtonKind.GHOST)
            }
        }
    }
}

/**
 * What the review says: its title, what the plan adds, what replacing deletes ([replacePlanText]) and the goal it moves,
 * then the days it replaces, the first [REVIEW_DAYS] and all on request.
 */
@Composable
private fun ReviewFacts(
    info: ReplaceInfo,
    consequence: String,
    review: ReplaceReview,
) {
    var allDays by remember { mutableStateOf(false) }
    Text(reviewTitle(review), Modifier.asHeading(), style = MaterialTheme.typography.titleMedium)
    review.adds?.let { Fact(AppIcons.Plus, ext.successText) { Text(addsText(it), style = MaterialTheme.typography.bodyMedium) } }
    Fact(
        AppIcons.Warning,
        ext.attentionText,
    ) { Text(replacePlanText(info, consequence), style = MaterialTheme.typography.bodyMedium) }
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
