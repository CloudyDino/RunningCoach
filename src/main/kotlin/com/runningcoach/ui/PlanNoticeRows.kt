package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import com.runningcoach.domain.NewTerritory
import com.runningcoach.domain.PlanNotes
import com.runningcoach.domain.PlanType
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.toKotlinLocalDate

/**
 * The plan builder's non-blocking notes under the plan type's fields: the hand-off after a recovery with its two
 * actions (SPEC AC 130), the race-day note (AC 211), the readiness note's lines, or before a race date its
 * base advice, in the display unit (AC 160, 161) and the
 * preview's later-race note (AC 46), its new-territory notice ([NewTerritory.warning]) and the note that its long runs
 * start below the runner's recent longest run ([PlanNotes.longRunStart], QA-27). None blocks the preview or Create.
 */
@Composable
internal fun PlanNoticeRows(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    state.handOff?.let { notice ->
        Notice(PlanNotes.handOff(notice.lastRecoveryDay.toKotlinLocalDate())) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(PlanType.MAINTENANCE.displayName, { holder.handOff(PlanType.MAINTENANCE) }, kind = ButtonKind.PRIMARY)
                AppButton(PlanType.BASE.displayName, { holder.handOff(PlanType.BASE) })
            }
        }
    }
    state.raceDayNote?.let { Notice(it) }
    val units = LocalUnits.current
    val raceName = { m: Double -> distanceLabel(m, units).replaceFirstChar(Char::lowercase) }
    val readiness =
        state.readinessNote?.lines(units::readinessValue, units::readinessThreshold, raceName)
            ?: listOfNotNull(state.readinessBaseNote?.line(units::readinessThreshold, raceName))
    readiness.forEach { Notice(it.text, tone = if (it.good) Tone.SUCCESS else Tone.ATTENTION) }
    state.preview?.laterRaceNote?.let { Notice(it.message(), tone = Tone.ATTENTION) }
    state.preview?.let { plan ->
        NewTerritory.warning(plan)?.let { Notice(it.message { v -> units.volume(plan.spec.method.volumeUnit, v) }, tone = Tone.ATTENTION) }
        PlanNotes.longRunStart(plan) { v -> units.volume(plan.spec.method.volumeUnit, v) }?.let { Notice(it) }
    }
}
