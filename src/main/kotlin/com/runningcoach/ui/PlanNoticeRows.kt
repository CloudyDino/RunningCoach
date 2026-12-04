package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import com.runningcoach.domain.PlanType
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing

/**
 * The plan builder's non-blocking notes under the plan type's fields: the hand-off after a recovery with its two
 * actions (SPEC AC 130), the race-day note (AC 211), the readiness note in the display unit (AC 160, 161) and the
 * preview's later-race note (AC 46). None blocks the preview or Create.
 */
@Composable
internal fun PlanNoticeRows(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    state.handOff?.let { notice ->
        Notice("Your recovery runs to ${notice.lastRecoveryDay.format(Dates.dayMonth)}. Continue with a new plan from then.") {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(PlanType.MAINTENANCE.displayName, { holder.handOff(PlanType.MAINTENANCE) }, kind = ButtonKind.PRIMARY)
                AppButton(PlanType.BASE.displayName, { holder.handOff(PlanType.BASE) })
            }
        }
    }
    state.raceDayNote?.let { Notice(it) }
    val units = LocalUnits.current
    state.readinessNote?.let { note ->
        val text =
            note.message(
                units::readinessValue,
                units::readinessThreshold,
            ) { distanceLabel(it, units).replaceFirstChar(Char::lowercase) }
        Notice(text, tone = Tone.ATTENTION)
    }
    state.preview?.laterRaceNote?.let { Notice(it.message(), tone = Tone.ATTENTION) }
}
