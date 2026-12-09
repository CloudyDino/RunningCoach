package com.runningcoach.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Kbd
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.ShortcutSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.ext

/** The "Keyboard shortcuts" list ⌘/ opens over the page ([shortcutLines]); its close button, ⌘/ or Esc close it. */
@Composable
internal fun ShortcutList(
    modifier: Modifier,
    onClose: () -> Unit,
) {
    Surface(
        modifier.width(ShortcutSize.listWidth),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(Strokes.hairline, ext.hairline),
        shadowElevation = Elevation.overlay,
    ) {
        Column(
            Modifier.padding(start = Spacing.xxl, end = Spacing.m, top = Spacing.s, bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Keyboard shortcuts", Modifier.weight(1f).asHeading(), style = MaterialTheme.typography.titleSmall)
                IconAction(AppIcons.Close, "Close shortcuts", onClose, bordered = false)
            }
            shortcutLines().forEach { line ->
                Row(Modifier.padding(end = Spacing.m), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.width(ShortcutSize.keyColumn), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        line.keys.forEach { Kbd(it) }
                    }
                    Muted(line.what, Modifier.weight(1f))
                }
            }
        }
    }
}

/** The page header's "⌘ / shortcuts" hint, which opens the list; shown from the Medium width, inside the shell only. */
@Composable
internal fun ShortcutHint() {
    val shortcuts = LocalShortcuts.current ?: return
    if (LocalWindowWidth.current < Breakpoints.Medium) return
    Row(
        Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button) { shortcuts.helpOpen = !shortcuts.helpOpen }
            .semantics(mergeDescendants = true) { contentDescription = "Keyboard shortcuts" }
            .padding(horizontal = Spacing.xs, vertical = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Kbd(commandKey())
        Kbd("/")
        Muted("shortcuts", maxLines = 1)
    }
}
