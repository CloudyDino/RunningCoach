package com.runningcoach.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.runningcoach.ui.components.LOADING
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.PhoneFrameSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.phoneTitle

/** Horizontal page padding for the current window width: narrower below the Expanded width, and again on a phone. */
@Composable
fun pagePadding(): Dp =
    when {
        windowClass.phone -> PhoneSpacing.page
        LocalWindowWidth.current < Breakpoints.Expanded -> Spacing.pageCompact
        else -> Spacing.page
    }

/** The gap between a page's sections: a little tighter on a phone. */
@Composable
fun sectionGap(): Dp = if (windowClass.phone) PhoneSpacing.section else Spacing.section

/**
 * A scrolling page: title, muted [context] (the athlete) and [contextDetail] (such as the plan), [titleActions] right
 * after them and right-aligned [actions] after the shortcuts hint, a thin loading line, then [content] in a column. [footer] stays pinned below
 * the scroll area. In a phone frame ([WindowClass.compact]) the header is a top bar ([PhoneTopBar]) that scrolls with the
 * page; with [pinnedHeader] its title and [titleActions] stay above the scrolling content, as the Calendar's agenda keeps
 * its month, arrows and Today in view, and [actions] scroll away first.
 * Then a new [scrollKey] scrolls the content back to its top.
 */
@Composable
fun Page(
    title: String,
    context: String? = null,
    contextDetail: String? = null,
    loading: Boolean = false,
    titleActions: @Composable RowScope.() -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    footer: (@Composable () -> Unit)? = null,
    pinnedHeader: Boolean = false,
    scrollKey: Any? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val pad = pagePadding()
    // A phone, or one held sideways: the top bar, whose actions wrap under the title rather than squeeze (G5).
    val phone = windowClass.compact
    val pinned = phone && pinnedHeader
    // Under a pinned header the content starts again at its top as [scrollKey] changes, as the agenda does for a new month.
    if (pinned) LaunchedEffect(scrollKey) { scroll.scrollTo(0) }
    val shownContext = listOfNotNull(context, contextDetail)
    Column(Modifier.fillMaxSize()) {
        if (pinned) {
            Box(
                Modifier.fillMaxWidth().padding(
                    start = pad,
                    end = pad,
                    top = PhoneSpacing.pageTop,
                    bottom = Spacing.m,
                ),
            ) {
                PhoneTopBar(title, shownContext, loading, titleActions) {}
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(
                        scroll,
                    ).padding(
                        PaddingValues(
                            start = pad,
                            end = pad,
                            top =
                                when {
                                    pinned -> Spacing.xs
                                    phone -> PhoneSpacing.pageTop
                                    else -> Spacing.wide
                                },
                            bottom = Spacing.pageEnd,
                        ),
                    ),
                verticalArrangement = Arrangement.spacedBy(sectionGap()),
            ) {
                when {
                    pinned ->
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                            verticalArrangement = Arrangement.spacedBy(Spacing.m),
                            itemVerticalAlignment = Alignment.CenterVertically,
                            content = { actions() },
                        )
                    phone -> PhoneTopBar(title, shownContext, loading, titleActions, actions)
                    else -> PageHeader(title, shownContext, loading, titleActions, actions)
                }
                content()
            }
            VerticalScrollbar(
                rememberScrollbarAdapter(scroll),
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = Spacing.xs),
            )
        }
        footer?.invoke()
    }
}

@Composable
private fun PageHeader(
    title: String,
    context: List<String>,
    loading: Boolean,
    titleActions: @Composable RowScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            // The context shows at every width: the athlete stays whole, and the detail after it shortens first.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                Text(
                    title,
                    Modifier.asHeading(),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (context.isNotEmpty()) {
                    Row(Modifier.weight(1f, fill = false)) {
                        Muted(context.first(), small = false, maxLines = 1)
                        context.getOrNull(1)?.let { Muted(" · $it", Modifier.weight(1f, fill = false), small = false, maxLines = 1) }
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                verticalAlignment = Alignment.CenterVertically,
                content = titleActions,
            )
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(Spacing.m, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShortcutHint()
                actions()
            }
        }
        if (loading) LoadingLine()
    }
}

/**
 * A phone page's top bar (PLAN phase 2): the title over its [context] on one muted line, and the athlete avatar
 * ([LocalTopBarAvatar]) at the end. The page's [titleActions] and [actions] sit beside the title when they take little
 * room, or on their own row under it, wrapping, so none is ever squeezed (G5).
 */
@Composable
private fun PhoneTopBar(
    title: String,
    context: List<String>,
    loading: Boolean,
    titleActions: @Composable RowScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val avatar = LocalTopBarAvatar.current
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        TopBarLayout(
            {
                Column(Modifier.heightIn(min = PhoneFrameSize.topBar), verticalArrangement = Arrangement.Center) {
                    Text(
                        title,
                        Modifier.asHeading(),
                        style = MaterialTheme.typography.phoneTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (context.isNotEmpty()) Muted(context.joinToString(" · "), maxLines = 1)
                }
            },
            {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                    verticalArrangement = Arrangement.spacedBy(Spacing.m),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    titleActions()
                    actions()
                }
            },
            { avatar?.invoke() },
        )
        if (loading) LoadingLine()
    }
}

/** The page's thin loading line, named for assistive technology. */
@Composable
private fun LoadingLine() = LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = LOADING })

/** At most this share of the top bar's width goes to actions beside the title; more moves them to their own row. */
private const val INLINE_ACTIONS_SHARE = 0.4f

/**
 * Lays out [title], [actions] and [avatar]: the avatar at the end; the actions before it when narrow enough
 * ([INLINE_ACTIONS_SHARE]) and one row high, else on a row of their own under the title; the title takes the rest.
 */
@Composable
private fun TopBarLayout(
    title: @Composable () -> Unit,
    actions: @Composable () -> Unit,
    avatar: @Composable () -> Unit,
) {
    val gap = Spacing.m
    Layout({
        Box { title() }
        Box { actions() }
        Box { avatar() }
    }) { (titleM, actionsM, avatarM), constraints ->
        val width = constraints.maxWidth
        val gapPx = gap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val avatarP = avatarM.measure(loose)
        val avatarW = if (avatarP.width > 0) avatarP.width + gapPx else 0
        val actionsP = actionsM.measure(loose.copy(maxWidth = (width - avatarW).coerceAtLeast(0)))
        val rowHeight = PhoneFrameSize.topBar.roundToPx()
        val inline = actionsP.width == 0 || (actionsP.width <= width * INLINE_ACTIONS_SHARE && actionsP.height <= rowHeight)
        val actionsW = if (inline && actionsP.width > 0) actionsP.width + gapPx else 0
        val titleP = titleM.measure(loose.copy(maxWidth = (width - avatarW - actionsW).coerceAtLeast(0)))
        val top = maxOf(titleP.height, avatarP.height, if (inline) actionsP.height else 0)
        val below = if (inline || actionsP.height == 0) 0 else actionsP.height + gapPx
        layout(width, top + below) {
            titleP.place(0, (top - titleP.height) / 2)
            avatarP.place(width - avatarP.width, (top - avatarP.height) / 2)
            if (inline) {
                actionsP.place(width - avatarW - actionsP.width, (top - actionsP.height) / 2)
            } else {
                actionsP.place(0, top + gapPx)
            }
        }
    }
}
