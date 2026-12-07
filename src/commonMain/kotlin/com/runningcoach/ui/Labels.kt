package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import com.runningcoach.domain.Availability
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinutes
import com.runningcoach.ui.theme.ExtendedColors

/** The zone's name as every screen shows it. */
val Zone.displayName: String
    get() =
        when (this) {
            Zone.E -> "Easy"
            Zone.M -> "Marathon"
            Zone.SUB_T -> "Sub-threshold"
            Zone.T -> "Threshold"
            Zone.I -> "Interval"
            Zone.R -> "Repetition"
            Zone.STRIDE -> "Strides"
            Zone.HILL -> "Hills"
            Zone.REST -> "Rest"
        }

/** The Daniels letter of a pace zone, null for zones without one. */
val Zone.shortCode: String?
    get() =
        when (this) {
            Zone.E -> "E"
            Zone.M -> "M"
            Zone.T -> "T"
            Zone.I -> "I"
            Zone.R -> "R"
            Zone.SUB_T, Zone.STRIDE, Zone.HILL, Zone.REST -> null
        }

/** [displayName] followed by the [shortCode], for example `Easy (E)`. */
val Zone.nameWithCode: String get() = shortCode?.let { "$displayName ($it)" } ?: displayName

/** The training method's name. */
val MethodId.displayName: String
    get() =
        when (this) {
            MethodId.DANIELS -> "Daniels"
            MethodId.SINGLES -> "Norwegian Singles"
        }

/** The plan type's name on the plan builder's selector (SPEC AC 104). */
val PlanType.displayName: String
    get() =
        when (this) {
            PlanType.RACE -> "Race"
            PlanType.BASE -> "Base building"
            PlanType.MAINTENANCE -> "Maintenance"
            PlanType.POST_RACE -> "Post-race recovery"
        }

/** The span category's name as every screen shows it. */
val SpanKind.displayName: String
    get() =
        when (this) {
            SpanKind.SICK -> "Sick"
            SpanKind.INJURED -> "Injured"
            SpanKind.HOLIDAY -> "Holiday"
            SpanKind.AWAY -> "Away"
        }

/** The training availability's name as every screen shows it. */
val Availability.displayName: String
    get() =
        when (this) {
            Availability.UNAVAILABLE -> "Unavailable"
            Availability.LIMITED -> "Limited"
            Availability.NORMAL -> "Available"
        }

/**
 * The availability as every screen names it, a Limited one with its cap in minutes rounded to the nearest: `Limited ≤
 * 45 min` on the calendar bar and the plan builder's weekday toggle, or with [separator] ` · ` as Settings and the
 * calendar detail show it, `Limited · ≤ 45 min` (SPEC AC 6, 22, 60). A Limited day without a cap is `Limited`.
 */
fun Availability.label(
    capSec: Int?,
    separator: String = " ",
): String =
    if (this == Availability.LIMITED &&
        capSec != null
    ) {
        "$displayName$separator≤ ${formatMinutes(capSec.toDouble())}"
    } else {
        displayName
    }

/** The colour of a [kind] span on the calendar. */
fun ExtendedColors.span(kind: SpanKind): Color =
    when (kind) {
        SpanKind.SICK -> spanSick
        SpanKind.INJURED -> spanInjured
        SpanKind.HOLIDAY, SpanKind.AWAY -> spanHoliday
    }

/** The colour of [zone] on chips, legends and pace lists. */
fun ExtendedColors.zone(zone: Zone): Color =
    when (zone) {
        Zone.E -> zoneE
        Zone.M -> zoneM
        Zone.SUB_T -> zoneSubT
        Zone.T -> zoneT
        Zone.I -> zoneI
        Zone.R -> zoneR
        Zone.STRIDE, Zone.HILL -> zoneStride
        Zone.REST -> zoneRest
    }
