package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppSession
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import kotlin.time.Instant

private val AthleteRailWidth = 48.dp
private val AthleteBorderWidth = 1.dp
private val AthleteChevronSize = 12.dp
private val AthleteMenuAvatarSize = 24.dp
private val MenuOffsetX = 0.dp

/** The hint a write in flight for the session gives the controls it locks. */
internal const val SAVING = "Saving…"

/**
 * The connected app's frame on every platform, chosen by the window's class: in a phone-sized window the shared
 * [PhoneFrame], otherwise the sidebar (an icon rail below the Expanded width) with the athlete switcher beside [page].
 * [chrome]'s note and links frame the page where the platform has them, as does a page's own [note]. Nothing that would
 * change what a write applies to opens while [lock] holds: athletes, Manage athletes. The tabs stay free: a write keeps
 * the athlete and plan it began with, and its page shows the outcome when opened again, as on the desktop.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppShell(
    session: AppSession,
    signIn: SignInHolder<*>,
    chrome: PlatformChrome,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    lock: LockState,
    suggestionCount: Int,
    summaries: AthleteSummaries,
    modifier: Modifier = Modifier,
    updatedAt: Instant? = null,
    note: String? = null,
    page: @Composable () -> Unit,
) {
    val athletes by session.athletes.collectAsState()
    val athlete by session.selectedAthleteId.collectAsState()
    val status by session.client.status.collectAsState()
    val names by signIn.state.collectAsState()
    val weeks by summaries.summaries.collectAsState()
    val locked = lock.locked()
    val uri = LocalUriHandler.current
    val onDownload = chrome.downloadUrl?.let { url -> { uri.openUri(url) } }
    val onPrivacy = chrome.privacyUrl?.let { url -> { uri.openUri(url) } }
    // The page keeps its state when the window crosses into or out of the phone frame, as a phone turns sideways.
    val movablePage = remember { movableContentOf { content: @Composable () -> Unit -> content() } }
    var noteDismissed by remember { mutableStateOf(false) }
    val window = windowClass
    if (window.compact) {
        Box(modifier.fillMaxSize()) {
            PhoneFrame(
                window,
                tab,
                onTab,
                suggestionCount,
                sheetAthletes(athletes, session.ownerId, weeks, names::nameOf),
                athlete,
                SheetStatus(status, updatedAt),
                enabled = !locked,
                onSheetOpen = { summaries.load() },
                onSelectAthlete = { id -> if (!lock.isLocked()) session.select(id) },
                links = FrameLinks(onDownload, onPrivacy),
                note = note?.takeIf { !noteDismissed }?.let { text -> { PhoneNote(text) { noteDismissed = true } } },
            ) { movablePage(page) }
        }
        return
    }
    val insets = LocalScreenInsets.current
    val rail = LocalWindowWidth.current < Breakpoints.Expanded
    Row(modifier.fillMaxSize().padding(start = insets.start, top = insets.top, end = insets.end, bottom = insets.bottom)) {
        AppSidebar(tab, onTab, rail, suggestionCount, status) {
            AthleteSwitcher(session, names::nameOf, summaries, rail, lock) { onTab(AppTab.SETTINGS) }
        }
        VerticalDivider(color = MaterialTheme.colorScheme.outline)
        if (chrome.note == null && note == null && onDownload == null && onPrivacy == null) {
            Box(Modifier.weight(1f).fillMaxHeight()) { movablePage(page) }
            return@Row
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            chrome.note?.let { Muted(it, Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s)) }
            note?.let { Muted(it, Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s)) }
            Box(Modifier.weight(1f).fillMaxWidth()) { movablePage(page) }
            if (onDownload != null || onPrivacy != null) {
                Hairline()
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.xs),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                ) {
                    onDownload?.let { AppButton(DOWNLOAD_LABEL, it, kind = ButtonKind.GHOST) }
                    onPrivacy?.let { AppButton(PRIVACY_LABEL, it, kind = ButtonKind.GHOST) }
                }
            }
        }
    }
}

/**
 * The selected athlete by name with a chevron; opens a menu of every athlete, each with this week's line and attention
 * flag, and a link to manage them (AC 76, SPEC AC 101, 102). Opening it reads the athletes' weeks again ([summaries]).
 * While [lock] holds, as while a move saves or a deletion is sent, it does not open and says why, so the athlete and the
 * plan shown stay (move-B RR-2, COR-4).
 */
@Composable
internal fun AthleteSwitcher(
    session: AppSession,
    nameOf: (String) -> String,
    summaries: AthleteSummaries,
    rail: Boolean,
    lock: LockState,
    onManage: () -> Unit,
) {
    val ids by session.athletes.collectAsState()
    val selected by session.selectedAthleteId.collectAsState()
    val weeks by summaries.summaries.collectAsState()
    val locked = lock.locked()
    val hint = lock.lockHint()
    var expanded by remember { mutableStateOf(false) }
    val open = {
        expanded = true
        summaries.load()
        Unit
    }
    val colors = MaterialTheme.colorScheme
    val index = ids.indexOf(selected).coerceAtLeast(0)
    val flagged = othersFlagged(weeks, selected)
    Box {
        if (rail) {
            // The rail has room only for the avatar over the first name and a chevron.
            Column(
                Modifier
                    .width(AthleteRailWidth)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surface)
                    .border(AthleteBorderWidth, if (expanded) colors.primary else colors.outline, MaterialTheme.shapes.medium)
                    .clickable(enabled = !locked, role = Role.Button, onClickLabel = "Switch athlete") { open() }
                    .padding(horizontal = Spacing.xs, vertical = Spacing.s),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Avatar(nameOf(selected), athleteColor(index), flag = flagged)
                Text(
                    hint?.takeIf { locked } ?: firstName(nameOf(selected)),
                    Modifier.padding(top = Spacing.xxs),
                    style = MaterialTheme.typography.caption,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ExpandChevron(expanded, AthleteChevronSize, "Switch athlete")
            }
        } else {
            SelectButton(
                nameOf(selected),
                { open() },
                expanded = expanded,
                fillWidth = true,
                leading = { Avatar(nameOf(selected), athleteColor(index), flag = flagged) },
                enabled = !locked,
                subtitle = hint?.takeIf { locked } ?: athleteSubtitle(selected == session.ownerId, ids.size),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = Spacing.ml, vertical = Spacing.ml),
            )
        }
        AppMenu(expanded, { expanded = false }, offset = DpOffset(MenuOffsetX, Spacing.s), header = "Athletes") {
            ids.forEachIndexed { i, id ->
                val summary = weeks[id]
                MenuRow(
                    nameOf(id),
                    { if (!lock.isLocked()) session.select(id) },
                    selected = id == selected,
                    subtitle = switcherLine(id == session.ownerId, summary),
                    subtitleColor = if (summary?.missedRuns == true) ext.attentionText else MaterialTheme.colorScheme.onSurfaceVariant,
                    leading = { Avatar(nameOf(id), athleteColor(i), size = AthleteMenuAvatarSize, flag = summary?.flagged == true) },
                )
            }
            MenuDivider()
            MenuAction("Manage athletes…") { if (!lock.isLocked()) onManage() }
        }
    }
}

/**
 * Settings on every platform: the account (Replace key, log out, and Remember me where [signIn] offers it), coached
 * athletes, the selected athlete's [timeOff] when given, display choices, the AI placeholder and About. Nothing that
 * would end or change the session acts while [lock] holds or a write runs.
 */
@Composable
internal fun SettingsPage(
    signIn: SignInHolder<*>,
    session: AppSession,
    display: DisplayHolder,
    chrome: PlatformChrome,
    lock: LockState,
    timeOff: (@Composable () -> Unit)? = null,
) {
    val state by signIn.state.collectAsState()
    val ids by session.athletes.collectAsState()
    val writing by session.writes.inFlight.collectAsState()
    val displayState by display.state.collectAsState()
    val errors by display.errors.collectAsState()
    val locked = lock.locked()
    // Below the Expanded width each section's title sits above its controls.
    val stacked = LocalWindowWidth.current < Breakpoints.Expanded
    Page("Settings") {
        Section("Account", "Your connected intervals.icu account.", stacked) {
            AccountSection(signIn, state, session.ownerId, writing = locked || writing.isNotEmpty(), removeDetail = chrome.removeDetail)
            if (signIn.offersRemember) {
                RememberChoice(state.rememberCredentials, enabled = !state.loggingOut, onChange = signIn::setRememberCredentials)
            }
        }
        Hairline()
        Section(
            "Athletes",
            "Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.",
            stacked,
        ) {
            AthleteRows(signIn, state, session.ownerId, ids) { !locked && it !in writing }
        }
        Hairline()
        timeOff?.let { section ->
            // One line (COR-8).
            Section("Time off and injuries", "Time off from intervals.icu and this app.", stacked) { section() }
            Hairline()
        }
        Section("Display", null, stacked) {
            errors.units?.let { ErrorText(it) }
            errors.theme?.let { ErrorText(it) }
            errors.form?.let { ErrorText(it) }
            DisplayChoices(
                displayState.units,
                displayState.theme,
                displayState.formDisplay,
                { display.setUnits(it) },
                { display.setTheme(it) },
                { display.setFormDisplay(it) },
            )
        }
        AiAndAboutSections(stacked, chrome.aboutLocation)
        // A phone has no line above every page, so a platform's note sits here.
        if (windowClass.compact) chrome.note?.let { Muted(it) }
    }
}

/** [session]'s athletes' weeks for the switcher; [pendingWritable] flags those with suggestions to review. */
internal fun athleteSummaries(
    session: AppSession,
    scope: kotlinx.coroutines.CoroutineScope,
    pendingWritable: kotlinx.coroutines.flow.StateFlow<Map<String, Int>>,
    log: (String) -> Unit,
): AthleteSummaries = AthleteSummaries(scope, { session.athleteIds }, session.athletes, pendingWritable, session.reads::weekProgress, log)
