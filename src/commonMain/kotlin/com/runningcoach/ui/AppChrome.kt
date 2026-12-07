package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.runningcoach.data.AppInfo
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.topGlow
import com.runningcoach.ui.theme.ExtendedColors
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.brand
import com.runningcoach.ui.theme.ext

/** Shown for the moment it takes to read the stored key and athletes, so Connect never flashes on a reconnect. */
@Composable
fun LaunchScreen() {
    Box(Modifier.fillMaxSize().topGlow(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
            Brand(size = 18)
            LinearProgressIndicator(
                Modifier.width(160.dp).height(2.dp).clip(CircleShape),
                color = ext.data2,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Muted("Opening your account…")
        }
    }
}

/** The brand mark: a dot in the intervals.icu red and the app name at [size] sp. */
@Composable
fun Brand(
    showName: Boolean = true,
    size: Int = 15,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(ext.brand))
        if (showName) Text(AppInfo.NAME, style = MaterialTheme.typography.brand(size))
    }
}

/** The sidebar footer's text for [status] (SPEC AC 125). */
internal fun connectionText(status: ConnectionStatus): String =
    when (status) {
        ConnectionStatus.UNKNOWN -> "Connecting to intervals.icu…"
        ConnectionStatus.CONNECTED -> "Connected to intervals.icu"
        ConnectionStatus.RECONNECTING -> "Reconnecting…"
        ConnectionStatus.OFFLINE -> "Offline"
    }

/** The footer dot's colour for [status], from the theme's [colors] (SPEC AC 125). */
internal fun connectionDotColor(
    status: ConnectionStatus,
    colors: ExtendedColors,
): Color =
    when (status) {
        ConnectionStatus.CONNECTED -> colors.success
        ConnectionStatus.RECONNECTING -> colors.attention
        ConnectionStatus.UNKNOWN, ConnectionStatus.OFFLINE -> colors.faint
    }

/**
 * Below a hairline, a dot in [status]'s colour and [connectionText]; in the [rail], the dot alone, with the text as its
 * tooltip (SPEC AC 125, 126).
 */
@Composable
internal fun ConnectionFooter(
    status: ConnectionStatus,
    rail: Boolean,
) {
    val text = connectionText(status)
    val color = connectionDotColor(status, ext)
    val dot: @Composable () -> Unit = { Box(Modifier.size(7.dp).clip(CircleShape).background(color)) }
    Hairline(Modifier.padding(top = Spacing.s), color = ext.hairline)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = if (rail) 0.dp else Spacing.ml, vertical = Spacing.ml),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(Spacing.ml),
    ) {
        if (rail) {
            WithTooltip(text, dot)
        } else {
            dot()
            Muted(text)
        }
    }
}

/** An athlete's line in the switcher menu: "You" for the owner, then this week's [summary] when it has been read. */
internal fun switcherLine(
    isOwner: Boolean,
    summary: AthleteSummary?,
): String =
    when {
        summary == null -> if (isOwner) "You" else "Coached"
        isOwner -> "You · ${summary.subtitle}"
        else -> summary.subtitle
    }

/**
 * The switcher button's line under the selected athlete's name, of [count] athletes in all (QA-29): the owner is "You",
 * with how many they coach ("You · coaching 2"); a coached athlete is "Coached by you", never a count that reads as theirs.
 */
internal fun athleteSubtitle(
    isOwner: Boolean,
    count: Int,
): String =
    when {
        !isOwner -> "Coached by you"
        count > 1 -> "You · coaching ${count - 1}"
        else -> "You"
    }
