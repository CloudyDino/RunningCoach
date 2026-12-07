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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.theme.Spacing

/** Horizontal page padding for the current window width: narrower below the Expanded width. */
@Composable
fun pagePadding(): Dp = if (LocalWindowWidth.current < Breakpoints.Expanded) Spacing.pageCompact else Spacing.page

/**
 * A scrolling page: title, muted [context] (the athlete) and [contextDetail] (such as the plan), [titleActions] right
 * after them and right-aligned [actions] after the shortcuts hint, a thin loading line, then [content] in a column. [footer] stays pinned below
 * the scroll area.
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
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val pad = pagePadding()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(
                        scroll,
                    ).padding(PaddingValues(start = pad, end = pad, top = Spacing.wide, bottom = Spacing.pageEnd)),
                verticalArrangement = Arrangement.spacedBy(Spacing.section),
            ) {
                PageHeader(title, listOfNotNull(context, contextDetail), loading, titleActions, actions)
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
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
