package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.BottomSheet
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.PhoneFrameSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.badge
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.tabLabel
import kotlinx.coroutines.delay
import kotlin.time.Clock

/** The tabs a phone's bottom bar (or a short window's rail) holds; Settings opens from the athlete sheet instead. */
internal val PhoneTabs = listOf(AppTab.DASHBOARD, AppTab.CALENDAR, AppTab.GENERATE, AppTab.SUGGESTIONS)

/** What a phone's top bar shows at its end, the athlete avatar that opens the athlete sheet; none outside a phone frame. */
val LocalTopBarAvatar = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/**
 * The links the athlete sheet offers after Settings and Time off: [onDownload] ("Download desktop app") and [onPrivacy].
 * Each is left out when null, as the desktop app, already installed with its own privacy notes, needs neither.
 */
internal data class FrameLinks(
    val onDownload: (() -> Unit)? = null,
    val onPrivacy: (() -> Unit)? = null,
)

/**
 * The phone frame every shell uses in a [WindowClass.compact] window, whatever the platform: [CompactFrame] with the
 * selected athlete's [AvatarButton], which opens the [AvatarSheet] of [athletes] ([onSheetOpen], say to read their weeks
 * again). The sheet's Settings and Time off open the Settings tab through [onTab]; an athlete is chosen through
 * [onSelectAthlete]. Nothing opens while not [enabled], as while a move saves.
 */
@Composable
internal fun PhoneFrame(
    window: WindowClass,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    suggestionCount: Int,
    athletes: List<SheetAthlete>,
    selected: String,
    status: SheetStatus,
    enabled: Boolean,
    onSheetOpen: () -> Unit,
    onSelectAthlete: (String) -> Unit,
    links: FrameLinks,
    note: (@Composable () -> Unit)?,
    page: @Composable () -> Unit,
) {
    var sheetOpen by remember { mutableStateOf(false) }
    val index = athletes.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    val name = athletes.firstOrNull { it.id == selected }?.name ?: selected
    CompactFrame(
        window,
        tab,
        onTab,
        suggestionCount,
        {
            AvatarButton(name, athleteColor(index), athletes.any { it.id != selected && it.flag }, enabled) {
                sheetOpen = true
                onSheetOpen()
            }
        },
        note,
        page,
    )
    if (sheetOpen) {
        AvatarSheet(
            athletes,
            selected,
            { athleteColor(it) },
            status,
            onSelectAthlete,
            { onTab(AppTab.SETTINGS) },
            { onTab(AppTab.SETTINGS) },
            links.onDownload,
            links.onPrivacy,
        ) { sheetOpen = false }
    }
}

/**
 * The frame in a [WindowClass.compact] window (PLAN phase 2), inside [PhoneFrame]: on a phone, [page] above a bottom tab bar, each
 * page's top bar ending in [avatar]; in a short window, as a phone held sideways, a compact rail with [avatar] at its
 * top beside [page]. [note] shows once above the page. Both keep clear of the browser's safe area, and while the
 * on-screen keyboard is up (or a text field has focus) the bottom bar gives way so it never covers the field (G7).
 */
@Composable
private fun CompactFrame(
    window: WindowClass,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    suggestionCount: Int,
    avatar: @Composable () -> Unit,
    note: (@Composable () -> Unit)?,
    page: @Composable () -> Unit,
) {
    val insets = LocalScreenInsets.current
    // The frame's own count of focused fields, so the bar answers only to this frame's inputs; each is passed on to
    // the shell's count, so its single-key shortcuts stay quiet while the user types here.
    val enclosing = LocalTextFocus.current
    val textFocus = remember(enclosing) { TextFocus(enclosing) }
    val typing = textFocus.focused
    val content: @Composable ColumnScope.() -> Unit = {
        note?.invoke()
        Box(Modifier.weight(1f).fillMaxWidth()) { CompositionLocalProvider(LocalTextFocus provides textFocus) { page() } }
    }
    if (window.short) {
        Row(Modifier.fillMaxSize()) {
            CompactRail(tab, onTab, suggestionCount, avatar, insets)
            VerticalDivider(color = MaterialTheme.colorScheme.outline)
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(top = insets.top, end = insets.end, bottom = maxOf(insets.bottom, insets.keyboard)),
                content = content,
            )
        }
        return
    }
    val keyboard = insets.keyboard > NoKeyboard || typing
    Column(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalTopBarAvatar provides avatar) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = insets.start, top = insets.top, end = insets.end, bottom = insets.keyboard),
                content = content,
            )
        }
        if (!keyboard) BottomTabBar(tab, onTab, suggestionCount, insets)
    }
}

private val NoKeyboard = 0.dp

/** The phone's bottom bar: [PhoneTabs], each an icon over its label, Suggestions with its [count]; the selected one tinted. */
@Composable
internal fun BottomTabBar(
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    count: Int,
    insets: ScreenInsets = ScreenInsets(),
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surface)) {
        Hairline(color = colors.outline)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = insets.start, end = insets.end, top = PhoneFrameSize.tabBarTop, bottom = insets.bottom),
        ) {
            PhoneTabs.forEach { entry ->
                val selected = entry == tab
                Column(
                    Modifier
                        .weight(1f)
                        .height(PhoneFrameSize.tab)
                        .clickable(role = Role.Tab) { onTab(entry) }
                        .semantics {
                            this.selected = selected
                            if (entry == AppTab.SUGGESTIONS && count > 0) stateDescription = "$count to review"
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs, Alignment.CenterVertically),
                ) {
                    TabIcon(entry.icon, selected, if (entry == AppTab.SUGGESTIONS) count else 0)
                    Text(
                        entry.title,
                        style = MaterialTheme.typography.tabLabel.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                        color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A tab's icon in its pill, tinted while [selected], with a [count] badge at its top end when there is one. */
@Composable
private fun TabIcon(
    icon: ImageVector,
    selected: Boolean,
    count: Int,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(PhoneFrameSize.pillWidth, PhoneFrameSize.pillHeight)
            .clip(CircleShape)
            .background(if (selected) colors.primary.copy(alpha = SELECTED_PILL_ALPHA) else Clear),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(PhoneFrameSize.tabIcon), tint = if (selected) colors.primary else colors.onSurfaceVariant)
        if (count > 0) {
            Text(
                "$count",
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = -Spacing.xs)
                    .clip(CircleShape)
                    .background(colors.surface)
                    .padding(PhoneFrameSize.badgeRing)
                    .clip(CircleShape)
                    .background(colors.primary)
                    .widthIn(min = PhoneFrameSize.badgeMin)
                    .padding(horizontal = Spacing.xs)
                    .clearAndSetSemantics {},
                style = MaterialTheme.typography.badge.copy(fontWeight = FontWeight.Medium),
                color = colors.onPrimary,
                maxLines = 1,
            )
        }
    }
}

/** How strongly the selected tab's pill takes the primary colour. */
private const val SELECTED_PILL_ALPHA = 0.14f

/** No fill: an unselected tab's pill, rail item or sheet row. */
private val Clear = Color.Transparent

/**
 * A short window's rail: [avatar] at its top, then [PhoneTabs] as icons with their names as accessible labels, scrolling
 * when the window is too short for all of them, so none is ever clipped (G2).
 */
@Composable
private fun CompactRail(
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    count: Int,
    avatar: @Composable () -> Unit,
    insets: ScreenInsets,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxHeight()
            .background(ext.sidebar)
            .padding(start = insets.start)
            .width(PhoneFrameSize.rail)
            .verticalScroll(rememberScrollState())
            .padding(top = insets.top + Spacing.m, bottom = insets.bottom + Spacing.m),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        avatar()
        Spacer(Modifier.height(Spacing.xs))
        PhoneTabs.forEach { entry ->
            val selected = entry == tab
            Box(
                Modifier
                    .size(TouchTarget.min)
                    .clip(MaterialTheme.shapes.small)
                    .background(if (selected) colors.primaryContainer else Clear)
                    .clickable(role = Role.Tab) { onTab(entry) }
                    .semantics {
                        this.selected = selected
                        contentDescription = entry.title
                        if (entry == AppTab.SUGGESTIONS && count > 0) stateDescription = "$count to review"
                    },
                contentAlignment = Alignment.Center,
            ) {
                TabIcon(entry.icon, selected, if (entry == AppTab.SUGGESTIONS) count else 0)
            }
        }
    }
}

/** The avatar at a phone top bar's end or atop the rail: [name]'s initials in [color], with the attention dot when [flag]. */
@Composable
internal fun AvatarButton(
    name: String,
    color: Color,
    flag: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(TouchTarget.min)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = AVATAR_LABEL },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.clearAndSetSemantics {}) { Avatar(name, color, size = PhoneFrameSize.topAvatar, flag = flag) }
    }
}

/** The avatar button's accessible name. */
internal const val AVATAR_LABEL = "Athletes and settings"

/** One athlete in the athlete sheet. */
internal data class SheetAthlete(
    val id: String,
    val name: String,
    val line: String,
    val attention: Boolean,
    val flag: Boolean,
)

/** [ids] as the athlete sheet lists them: each by name ([nameOf]), with this week's line and flags from [summaries]. */
internal fun sheetAthletes(
    ids: List<String>,
    ownerId: String,
    summaries: Map<String, AthleteSummary>,
    nameOf: (String) -> String,
): List<SheetAthlete> =
    ids.map { id ->
        val summary = summaries[id]
        SheetAthlete(id, nameOf(id), switcherLine(id == ownerId, summary), summary?.missedRuns == true, summary?.flagged == true)
    }

/** The connection status row's words: [status], then when the data shown was last read. */
internal data class SheetStatus(
    val status: ConnectionStatus,
    val updatedAt: kotlin.time.Instant?,
)

/**
 * The athlete sheet a phone's avatar opens (option 1A): the [athletes], [selected] ticked, each switching to itself;
 * Settings, Time off, then Download desktop app and Privacy where given; then the connection [status]. Every row closes
 * the sheet first.
 */
@Composable
internal fun AvatarSheet(
    athletes: List<SheetAthlete>,
    selected: String,
    colorOf: @Composable (Int) -> Color,
    status: SheetStatus,
    onSelect: (String) -> Unit,
    onSettings: () -> Unit,
    onTimeOff: () -> Unit,
    onDownload: (() -> Unit)?,
    onPrivacy: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    BottomSheet(onDismiss) {
        Cap("Athletes", Modifier.padding(horizontal = Spacing.s, vertical = Spacing.s))
        athletes.forEachIndexed { i, athlete ->
            val on = athlete.id == selected
            SheetRow(
                {
                    onDismiss()
                    onSelect(athlete.id)
                },
                Modifier
                    .clip(MaterialTheme.shapes.medium)
                    .background(if (on) colors.primary.copy(alpha = SELECTED_PILL_ALPHA) else Clear)
                    .semantics { this.selected = on },
                leading = { Avatar(athlete.name, colorOf(i), size = PhoneFrameSize.sheetAvatar, flag = athlete.flag) },
                trailing = { if (on) Icon(AppIcons.Check, null, Modifier.size(IconSize.notice), tint = colors.primary) },
            ) {
                Text(athlete.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Muted(athlete.line, color = if (athlete.attention) ext.attentionText else colors.onSurfaceVariant, maxLines = 1)
            }
        }
        Hairline(Modifier.padding(vertical = Spacing.s), color = colors.outline)
        LinkRow(AppIcons.Settings, AppTab.SETTINGS.title, AppIcons.ChevronRight) {
            onDismiss()
            onSettings()
        }
        LinkRow(AppIcons.TimeOff, "Time off", AppIcons.ChevronRight) {
            onDismiss()
            onTimeOff()
        }
        onDownload?.let { open ->
            LinkRow(AppIcons.Download, DOWNLOAD_LABEL, AppIcons.External) {
                onDismiss()
                open()
            }
        }
        onPrivacy?.let { open ->
            LinkRow(AppIcons.Shield, PRIVACY_LABEL, AppIcons.External) {
                onDismiss()
                open()
            }
        }
        Hairline(Modifier.padding(vertical = Spacing.s), color = colors.outline)
        StatusRow(status)
    }
}

internal const val DOWNLOAD_LABEL = "Download desktop app"
internal const val PRIVACY_LABEL = "Privacy"

/** A sheet row at least [PhoneFrameSize.sheetRow] tall: [leading], [content] filling the middle, [trailing]. */
@Composable
private fun SheetRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = PhoneFrameSize.sheetRow)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Spacing.s, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xl),
    ) {
        leading()
        Column(Modifier.weight(1f), content = content)
        trailing()
    }
}

@Composable
private fun LinkRow(
    icon: ImageVector,
    label: String,
    trailing: ImageVector,
    onClick: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    SheetRow(
        onClick,
        leading = { Icon(icon, null, Modifier.size(PhoneFrameSize.sheetIcon), tint = muted) },
        trailing = { Icon(trailing, null, Modifier.size(IconSize.notice), tint = ext.faint) },
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The connection status: its dot and words (SPEC AC 125), and when the data shown was last read. */
@Composable
private fun StatusRow(status: SheetStatus) {
    var now by remember { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(status.updatedAt) {
        while (true) {
            now = Clock.System.now()
            delay(STATUS_TICK_MS)
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget.min).padding(horizontal = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xl),
    ) {
        Box(Modifier.width(PhoneFrameSize.sheetIcon), contentAlignment = Alignment.Center) {
            Box(Modifier.size(PhoneFrameSize.statusDot).clip(CircleShape).background(connectionDotColor(status.status, ext)))
        }
        Text(
            connectionText(status.status),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        status.updatedAt?.let { Muted(updatedText(it, now), maxLines = 1) }
    }
}

private const val STATUS_TICK_MS = 30_000L

/**
 * A note the desktop shows above every page, on a phone one dismissible line ([text]) above the page (G9); ✕ hides it
 * for the session.
 */
@Composable
internal fun PhoneNote(
    text: String,
    onDismiss: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(start = PhoneSpacing.page, end = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Icon(AppIcons.Info, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Muted(text, Modifier.weight(1f), maxLines = 2)
        IconAction(AppIcons.Close, "Dismiss", onDismiss, bordered = false)
    }
}
