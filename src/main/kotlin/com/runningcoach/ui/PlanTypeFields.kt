package com.runningcoach.ui

import androidx.compose.runtime.Composable
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Segmented

/** The Down weeks select's options, every interval then Off (SPEC AC 84). */
private val DOWN_WEEK_OPTIONS: List<Int?> = PlanRequestValidator.DOWN_WEEK_INTERVALS.sorted() + null

/** A Maintenance plan's ceiling help: its fixed length, and how to go on (SPEC AC 107). */
private val MAINTENANCE_HELP =
    "${PlanRequestValidator.MAINTENANCE_WEEKS} weeks in four 4-week blocks; rebuild it to extend"

/** The plan-type selector at the top of the form, with why a type was preselected under it (SPEC AC 104, 129). */
@Composable
internal fun PlanTypeSelector(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    Labelled("Plan type", help = state.planTypeHelp.takeIf { state.planType == PlanType.POST_RACE }) {
        Segmented(PlanType.entries, state.planType, { it.displayName }, holder::setPlanType)
    }
}

/**
 * The plan type's own fields ahead of the run pattern (SPEC AC 105–108): a Race plan's name, race distance, start and
 * race date, in that tab order; a Base plan's name, weeks and start; a Maintenance plan's name and start; a Post-race
 * plan's name, race run, race day and start.
 */
@Composable
internal fun PlanTypeFields(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val errors = state.fieldErrors
    val units = LocalUnits.current
    val name: @Composable () -> Unit = {
        Field("Plan name", state.name, holder::setName, help = state.nameHelp, error = errors[GeneratorHolder.FIELD_NAME])
    }
    val start: @Composable () -> Unit = {
        DateField(
            "Start date",
            state.startDate,
            holder::setStartDate,
            holder::startSelectable,
            error = errors[PlanRequestValidator.FIELD_START_DATE],
            help = state.weeksHelp().takeIf { state.planType == PlanType.RACE },
        )
    }
    when (state.planType) {
        PlanType.RACE -> {
            FieldRow(name) {
                Labelled("Race distance", error = errors[PlanRequestValidator.FIELD_RACE_DISTANCE], help = state.raceDistanceHelp) {
                    Dropdown(
                        AnchorSelector.STANDARD_DISTANCES_M,
                        state.raceDistanceM,
                        { distanceLabel(it, units) },
                        holder::setRaceDistance,
                        fillWidth = true,
                    )
                }
            }
            FieldRow(start) {
                DateField(
                    "Race date",
                    state.raceDate,
                    holder::setRaceDate,
                    holder::raceSelectable,
                    error = errors[PlanRequestValidator.FIELD_RACE_DATE],
                    help = state.raceDateHelp,
                )
            }
        }
        PlanType.BASE -> {
            FieldRow(name) {
                Field(
                    "Weeks",
                    state.baseWeeks,
                    holder::setBaseWeeks,
                    placeholder = "${PlanRequestValidator.DEFAULT_BASE_WEEKS}",
                    help = "${PlanRequestValidator.BASE_WEEKS.first} to ${PlanRequestValidator.BASE_WEEKS.last} full weeks",
                    error = errors[PlanRequestValidator.FIELD_WEEKS],
                )
            }
            FieldRow(start) {}
        }
        PlanType.MAINTENANCE -> FieldRow(name, start)
        PlanType.POST_RACE -> {
            FieldRow(name) {
                Labelled("Race run") {
                    Dropdown(
                        AnchorSelector.STANDARD_DISTANCES_M,
                        state.postRaceDistanceM,
                        { distanceLabel(it, units) },
                        holder::setPostRaceDistance,
                        fillWidth = true,
                    )
                }
            }
            FieldRow({
                DateField(
                    "Race day",
                    state.postRaceDate,
                    holder::setPostRaceDate,
                    holder::manualRaceSelectable,
                    error = errors[PlanRequestValidator.FIELD_RACE_DAY],
                )
            }, start)
        }
    }
}

/**
 * The [longRunDay] field's row: beside it a Race plan's goal time, then its Down weeks select; a Base plan's Down weeks
 * select; nothing for the plans without down weeks (SPEC AC 84, 105–108).
 */
@Composable
internal fun LongRunRow(
    state: GeneratorState,
    holder: GeneratorHolder,
    longRunDay: @Composable () -> Unit,
) {
    when (state.planType) {
        PlanType.RACE -> {
            FieldRow(longRunDay) {
                Field(
                    "Goal time",
                    state.goalTime,
                    holder::setGoalTime,
                    placeholder = RACE_TIME_PLACEHOLDER,
                    help = state.goalHelp ?: "Optional; a layoff moves it, never the paces",
                    error = state.fieldErrors[GeneratorHolder.FIELD_GOAL_TIME],
                )
            }
            FieldRow({ DownWeeksSelect(state, holder) }) {}
        }
        PlanType.BASE -> FieldRow(longRunDay) { DownWeeksSelect(state, holder) }
        PlanType.MAINTENANCE, PlanType.POST_RACE -> FieldRow(longRunDay) {}
    }
}

/** The ceiling field's label for [type], null when its plan has no ceiling field (SPEC AC 106–108). */
internal fun ceilingLabel(type: PlanType): String? =
    when (type) {
        PlanType.RACE, PlanType.MAINTENANCE -> "Weekly ceiling"
        PlanType.BASE -> "Target weekly volume"
        PlanType.POST_RACE -> null
    }

/** The ceiling field's help for [type]: [default], else the Maintenance plan's length (SPEC AC 107). */
internal fun ceilingHelp(
    type: PlanType,
    default: String,
): String = if (type == PlanType.MAINTENANCE) MAINTENANCE_HELP else default

@Composable
private fun DownWeeksSelect(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    Labelled("Down weeks", error = state.fieldErrors[PlanRequestValidator.FIELD_DOWN_WEEKS]) {
        Dropdown(DOWN_WEEK_OPTIONS, state.downWeekEvery, {
            it?.let { n ->
                "Every $n weeks"
            } ?: "Off"
        }, holder::setDownWeeks, fillWidth = true)
    }
}
