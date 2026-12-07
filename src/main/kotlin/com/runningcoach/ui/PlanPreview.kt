package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.wholeMinutes
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.LegendMark
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.theme.ChecklistSize
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.toJavaLocalDate
import java.time.DayOfWeek
import kotlin.math.roundToLong

/**
 * The preview card, built as the form is filled in (SPEC AC 114), then the preview's Checks card (SPEC AC 115). Until the
 * plan can be built it teaches: what it has and what it still needs ([previewChecklist]). Create only and Create and
 * apply sit in the card, with why they are disabled beside them ([createBlockedReason]): at its foot while it is short,
 * and under its header once a built preview makes it tall, so they stay in reach; what Create did shows right under
 * them, its receipt offering [onViewCalendar].
 */
@Composable
internal fun PreviewCard(
    state: GeneratorState,
    holder: GeneratorHolder,
    athleteName: String?,
    onViewCalendar: (() -> Unit)? = null,
) {
    val plan = state.preview
    val units = LocalUnits.current
    val checklist = previewChecklist(state) { distanceLabel(it, units) }
    val actions =
        @Composable {
            CreateActions(state, holder, createBlockedReason(state, checklist), athleteName)
            // What Create did shows right under its buttons, never below the preview (QA-8).
            state.result?.let { CreateResultView(it, athleteName, state.replaced, state.renamedTo, onViewCalendar) }
        }
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Preview",
            plan?.let {
                "${it.spec.startDate.toJavaLocalDate().format(
                    Dates.dayMonthYear,
                )} – ${it.spec.endDate.toJavaLocalDate().format(Dates.dayMonthYear)}"
            },
        )
        (state.validation as? PlanValidation.Blocked)?.let { Notice(it.message, tone = Tone.DANGER) }
        if (plan == null) {
            Text(
                "The preview builds as soon as the plan has what it needs. Nothing is written to intervals.icu until you create it.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Checklist(checklist)
            Hairline()
            actions()
            return@Panel
        }
        actions()
        Hairline()
        // The plan is built either way; the notice says how far below the ceiling it peaks (SPEC AC 60).
        state.warning?.let { warning -> Notice(warning.message { units.volume(plan.spec.method.volumeUnit, it) }, tone = Tone.ATTENTION) }
        PlanPreview(plan, state.selectedWeek, holder::selectWeek)
    }
    if (state.checks.isNotEmpty()) ChecksCard(state.checks)
}

/**
 * Create only and the primary Create and apply, with a muted line before them: [reason] while they cannot write, else
 * what Create and apply adds to [athleteName]'s calendar. While a field has an error they still take a press, which
 * writes nothing and shows every error ([GeneratorState.createPressable]); the create and apply logic and its replace
 * review are the holder's.
 */
@Composable
private fun CreateActions(
    state: GeneratorState,
    holder: GeneratorHolder,
    reason: String?,
    athleteName: String?,
) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Muted(reason ?: "\"Create and apply\" also puts it on ${athleteName ?: "the athlete"}'s calendar.", Modifier.weight(1f))
        AppButton("Create only", { holder.createOnly() }, enabled = state.createPressable)
        AppButton(
            "Create and apply",
            { holder.createAndApply() },
            kind = ButtonKind.PRIMARY,
            enabled = state.createPressable,
            busy = state.writing,
        )
    }
}

/** The empty preview's checklist: a ticked mark and `Label: value` for each item done, a dot and "still needed" for the rest. */
@Composable
private fun Checklist(items: List<ChecklistItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        items.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                ChecklistMark(item.done)
                val value = item.value
                if (value != null) {
                    Text("${item.label}: $value", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(item.label) }
                            append(" — still needed")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/** A checklist line's round mark: a check on the success tint when done, else a dot in a faint ring. */
@Composable
private fun ChecklistMark(done: Boolean) {
    val modifier = Modifier.size(ChecklistSize.mark).clip(CircleShape)
    if (done) {
        Box(modifier.background(ext.success.copy(alpha = CHECK_TINT_ALPHA)), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Check, "Done", Modifier.size(IconSize.small), tint = ext.successText)
        }
    } else {
        Box(modifier.border(Strokes.hairline, ext.faint, CircleShape), contentAlignment = Alignment.Center) {
            Text("·", style = MaterialTheme.typography.labelSmall, color = ext.faint)
        }
    }
}

/** How strongly a done checklist mark is tinted with the success colour. */
private const val CHECK_TINT_ALPHA = 0.18f

/**
 * The plan's figures, its weekly volume against the ceiling with [selectedWeek]'s bar outlined, and a peek at that
 * week's workouts; clicking a bar selects its week through [onSelectWeek]. Every week's workouts show on request.
 */
@Composable
internal fun PlanPreview(
    plan: GeneratedPlan,
    selectedWeek: Int,
    onSelectWeek: (Int) -> Unit,
) {
    val units = LocalUnits.current
    val distance = plan.spec.method.volumeUnit == VolumeUnit.DISTANCE_M

    fun shown(v: Double): Double = if (distance) units.of(v) else v / SECONDS_PER_MINUTE

    fun volume(v: Double): String = if (distance) units.distance(v) else "${wholeMinutes(v)}"
    val volumeUnit = if (distance) units.distanceLabel else "min"
    val weeks = (0 until plan.spec.weeks).map { plan.weekVolume(it) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.wide), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        MiniFigure("Weeks", "${plan.spec.weeks}")
        MiniFigure("Runs", "${plan.workouts.size}")
        MiniFigure("Peak week", volume(weeks.maxOrNull() ?: 0.0), volumeUnit)
        MiniFigure("VDOT", formatOneDecimal(plan.spec.anchorVdot), "estimated".takeIf { plan.spec.anchorEstimated })
    }
    // Paces with no race or hard effort behind them say so (QA-1).
    if (plan.spec.anchorEstimated) Notice(ESTIMATED_PACES_TEXT)
    val phases = phasesFor(plan)
    val colors = ext
    val timeOffWeeks = timeOffWeekFlags(plan)
    BarChart(
        weeks.mapIndexed {
            i,
            v,
            ->
            ChartBar(
                "${shown(v).roundToLong()}",
                shown(v),
                BarKind.PAST,
                color = weekBarColor(plan.weeks[i], colors),
                hatched = timeOffWeeks[i] && !plan.weeks[i].downWeek,
            )
        },
        { "${it.roundToLong()}" },
        height = 180.dp,
        ceiling = shown(plan.spec.volumeCeiling),
        ceilingLabel = "ceiling ${volume(plan.spec.volumeCeiling)} $volumeUnit",
        selected = selectedWeek,
        onBarClick = onSelectWeek,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
        PlanPhaseName.entries.filter { it in phases }.forEach { LegendItem(phaseLabel(it), phaseColor(it, colors)) }
        if (showsDownWeeks(plan)) LegendItem("Down week", colors.hairline)
        if (timeOffWeeks.any { it }) LegendItem("Time off", colors.spanHoliday, LegendMark.HATCHED)
    }
    Hairline()
    WeekPeek(plan, selectedWeek, ::volume, volumeUnit)
    var allWeeks by remember { mutableStateOf(false) }
    AppButton(if (allWeeks) "Hide the other weeks" else "Show all weeks", { allWeeks = !allWeeks }, kind = ButtonKind.GHOST)
    if (allWeeks) AllWeeks(plan, ::volume, volumeUnit)
}

/** The width of the weekday column of the week peek. */
private val PeekDayWidth = 52.dp

/**
 * Week [week] of [plan], day by day from its start through its race: each workout's chip and, for one of several steps,
 * those steps as the calendar lists them, or Away, Limited or Rest; a lead-in with no run says so instead.
 */
@Composable
private fun WeekPeek(
    plan: GeneratedPlan,
    week: Int,
    volume: (Double) -> String,
    volumeUnit: String,
) {
    val units = LocalUnits.current
    val spec = plan.spec
    val monday = spec.folderStart.toJavaLocalDate().plusWeeks(week.toLong())
    val workouts = plan.workouts.filter { it.weekIndex == week }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text(
                "Week ${week + 1} · ${monday.format(Dates.dayMonth)} – ${monday.with(DayOfWeek.SUNDAY).format(Dates.dayMonth)}",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            if (plan.weeks.getOrNull(week)?.downWeek == true) Tag("Down week")
            Muted("${volume(plan.weekVolume(week))} $volumeUnit")
        }
        val leadIn = emptyLeadInLabel(plan)?.takeIf { week == 0 }
        if (leadIn != null) {
            Muted(leadIn)
            return@Column
        }
        val planDates = spec.startDate.toJavaLocalDate()..spec.endDate.toJavaLocalDate()
        DayOfWeek.entries.map(monday::with).filter { it in planDates }.forEach { date ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                Cap(date.format(Dates.weekdayDay), Modifier.width(PeekDayWidth).padding(top = Spacing.xs))
                val day = workouts.filter { it.date.toJavaLocalDate() == date }
                if (day.isEmpty()) {
                    val heldLabel =
                        timeOffDayLabel(plan, date) { "${volume(it)} $volumeUnit" }
                    Muted(heldLabel ?: "Rest", Modifier.padding(top = Spacing.xxs))
                    return@Row
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    day.forEach { w ->
                        WorkoutChip(w.name, meta = null, workoutColor(w), ChipLook.PLANNED, singleLine = true)
                        // A one-step workout's title already says what its step does.
                        stepRows(WorkoutDoc(w.steps), units).takeIf { it.size > 1 }?.let(::oneLine)?.let { Muted(it) }
                    }
                }
            }
        }
    }
}

/** Every week's workouts as planned chips, the empty lead-in's rest included. */
@Composable
private fun AllWeeks(
    plan: GeneratedPlan,
    volume: (Double) -> String,
    volumeUnit: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.ml)) {
        emptyLeadInLabel(plan)?.let { label ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Cap("Week 1 · ${plan.spec.startDate.toJavaLocalDate().format(Dates.dayMonth)}")
                Muted(label)
            }
        }
        plan.workouts.groupBy { it.weekIndex }.forEach { (week, workouts) ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    Cap("Week ${week + 1} · ${workouts.first().date.toJavaLocalDate().format(Dates.dayMonth)}")
                    Muted("${volume(plan.weekVolume(week))} $volumeUnit")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    workouts.forEach { w ->
                        WorkoutChip(
                            "${dayLabel(w.date.toJavaLocalDate().dayOfWeek)} · ${w.name}",
                            meta = null,
                            color = workoutColor(w),
                            look = ChipLook.PLANNED,
                            singleLine = true,
                        )
                    }
                }
            }
        }
    }
}

/** A planned workout's chip colour: the race's, else its main zone's. */
@Composable
private fun workoutColor(w: PlannedWorkout): Color =
    if (w.kind == WorkoutKind.RACE) ext.race else ext.zone(WorkoutClassifier.mainZone(w.steps))

/** The Checks card: each check passing or failing, with why when it fails, under a count of those that pass. */
@Composable
private fun ChecksCard(checks: List<CheckRow>) {
    val passed = checks.count { it.passed }
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Checks",
            badge = { Tag("$passed of ${checks.size} pass", if (passed == checks.size) Tone.SUCCESS else Tone.ATTENTION) },
        )
        checks.forEach { check ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Icon(
                    if (check.passed) AppIcons.Check else AppIcons.Close,
                    if (check.passed) "Passes" else "Fails",
                    Modifier.size(IconSize.inline),
                    tint = if (check.passed) ext.successText else MaterialTheme.colorScheme.error,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    Text(check.name, style = MaterialTheme.typography.bodySmall)
                    if (!check.passed) Muted(check.detail)
                }
            }
        }
    }
}

/**
 * The lead-in week's row text when the plan has a lead-in that keeps no run, so the preview says the days before the
 * first full week are rest instead of skipping the week; null otherwise.
 */
internal fun emptyLeadInLabel(plan: GeneratedPlan): String? {
    val spec = plan.spec
    if (spec.leadInWeeks == 0 || plan.workouts.any { it.weekIndex == 0 }) return null
    val firstMonday = spec.folderStart.toJavaLocalDate().plusWeeks(spec.weekIndex(1).toLong())
    return "Lead-in: rest, plan starts Monday ${firstMonday.format(Dates.dayMonth)}"
}

/** What the preview and the Dashboard's paces say of paces estimated from the easy runs (QA-1). */
internal const val ESTIMATED_PACES_TEXT =
    "Paces are estimated from your easy runs. Enter a race result or tick a hard effort on the Plan page to set them from a " +
        "real effort."

/**
 * The Dashboard's line under an applied plan built from estimated paces (batch A COR-4): a tick changes no written
 * workout, so it says what does, a new plan or Realign once there is a race or hard effort.
 */
internal const val APPLIED_ESTIMATED_PACES_TEXT =
    "This plan's paces were estimated from your easy runs. Once you have a race result or a hard effort, a new plan or " +
        "Realign sets them from it."
