package com.runningcoach.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.data.AppInfo
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.LOADING
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.components.topGlow
import com.runningcoach.ui.theme.ExtendedColors
import com.runningcoach.ui.theme.Motion
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.badge
import com.runningcoach.ui.theme.brand
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.sectionTitle

/** Shown for the moment it takes to read the stored key and athletes, so Connect never flashes on a reconnect. */
@Composable
fun LaunchScreen() {
    Box(Modifier.fillMaxSize().topGlow(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
            Brand(size = 18)
            val loading = Modifier.semantics { contentDescription = LOADING }
            LinearProgressIndicator(
                loading.width(160.dp).height(2.dp).clip(CircleShape),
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

private val SidebarWidth = 236.dp
private val RailWidth = 64.dp
private val NoInset = 0.dp
private val RailItemSize = 44.dp
private val NavItemHeight = 40.dp
private val NavIconSize = 18.dp
private val BadgeVerticalPadding = 1.dp

@Composable
internal fun AppSidebar(
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    rail: Boolean,
    suggestionCount: Int,
    status: ConnectionStatus,
    athleteSwitcher: @Composable () -> Unit,
) {
    val width: Dp = if (rail) RailWidth else SidebarWidth
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .background(ext.sidebar)
            .padding(horizontal = if (rail) Spacing.m else Spacing.ml, vertical = Spacing.xl),
        horizontalAlignment = if (rail) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Box(Modifier.padding(start = if (rail) NoInset else Spacing.ml, top = Spacing.xs, bottom = Spacing.xl)) { Brand(showName = !rail) }
        athleteSwitcher()
        Spacer(Modifier.height(Spacing.ml))
        AppTab.entries.filter { it != AppTab.SETTINGS }.forEach { entry ->
            NavItem(entry, tab == entry, rail, if (entry == AppTab.SUGGESTIONS) suggestionCount else 0) { onTab(entry) }
        }
        Spacer(Modifier.weight(1f))
        NavItem(AppTab.SETTINGS, tab == AppTab.SETTINGS, rail, 0) { onTab(AppTab.SETTINGS) }
        ConnectionFooter(status, rail)
    }
}

@Composable
internal fun NavItem(
    entry: AppTab,
    selected: Boolean,
    rail: Boolean,
    count: Int,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background by animateColorAsState(
        when {
            selected -> colors.primaryContainer
            hovered -> colors.surfaceVariant
            else -> colors.surfaceVariant.copy(alpha = 0f)
        },
        Motion.short(),
    )
    val content = if (selected || hovered) colors.onSurface else colors.onSurfaceVariant
    val item: @Composable () -> Unit = {
        Row(
            Modifier
                .then(if (rail) Modifier.size(RailItemSize) else Modifier.fillMaxWidth().height(NavItemHeight))
                .clip(MaterialTheme.shapes.small)
                .background(background)
                .clickable(interaction, null, role = Role.Tab, onClick = onClick)
                .semantics { this.selected = selected }
                .padding(horizontal = if (rail) NoInset else Spacing.ml),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(Spacing.l),
        ) {
            Box {
                Icon(entry.icon, entry.title, Modifier.size(NavIconSize), tint = if (selected) colors.primary else content)
                if (rail && count > 0) {
                    Text(
                        "$count",
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(start = Spacing.xl)
                            .clip(CircleShape)
                            .background(colors.surfaceVariant)
                            .padding(horizontal = Spacing.xs),
                        style = MaterialTheme.typography.badge,
                    )
                }
            }
            if (!rail) {
                Text(
                    entry.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (count > 0) {
                    Text(
                        "$count",
                        Modifier
                            .clip(
                                CircleShape,
                            ).background(colors.surfaceVariant)
                            .padding(horizontal = Spacing.m, vertical = BadgeVerticalPadding),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
    if (rail) WithTooltip(entry.title, item) else item()
}

/** A titled settings section: the title and description in a fixed column beside the controls, or above them when [stacked]. */
@Composable
internal fun Section(
    title: String,
    description: String?,
    stacked: Boolean,
    content: @Composable () -> Unit,
) = Split(
    stacked,
    1f,
    1f,
    {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(title, Modifier.asHeading(), style = MaterialTheme.typography.sectionTitle)
            description?.let { Muted(it) }
        }
    },
    { Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) { content() } },
    gap = Spacing.pane,
    stackedGap = Spacing.l,
    equalHeight = false,
    firstWidth = SectionTitleWidth,
)

private val SectionTitleWidth = 220.dp
