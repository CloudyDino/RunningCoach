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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.Gap
import com.runningcoach.ui.components.Muted

/** Horizontal page padding for the current window width. */
@Composable
fun pagePadding(): Dp = if (LocalWindowWidth.current < Breakpoints.Rail) 20.dp else 28.dp

/**
 * A scrolling page: title, muted context and right-aligned actions, a thin loading line, then [content] in a column.
 * [footer] stays pinned below the scroll area.
 */
@Composable
fun Page(
    title: String,
    context: String? = null,
    loading: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val pad = pagePadding()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(scroll).padding(PaddingValues(start = pad, end = pad, top = 22.dp, bottom = 40.dp)),
                verticalArrangement = Arrangement.spacedBy(Gap),
            ) {
                PageHeader(title, context, loading, actions)
                content()
            }
            VerticalScrollbar(
                rememberScrollbarAdapter(scroll),
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp),
            )
        }
        footer?.invoke()
    }
}

@Composable
fun PageHeader(
    title: String,
    context: String?,
    loading: Boolean,
    actions: @Composable RowScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (context != null && LocalWindowWidth.current >= Breakpoints.CalendarStrips) {
                Muted(context, small = false)
            }
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
