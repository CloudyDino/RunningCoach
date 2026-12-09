package com.runningcoach.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Motion
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.windowClass

/** A button's look; [DANGER_FILLED] confirms a destructive action, [DANGER] offers one. */
enum class ButtonKind { PRIMARY, SECONDARY, GHOST, DANGER, DANGER_FILLED }

/**
 * The app's one button: 36 dp, 9 dp corners, optional leading icon and busy spinner; in a phone frame
 * ([WindowClass.compact]) at least [TouchTarget.button] tall and [TouchTarget.min] wide; as wide as its container when
 * [fullWidth].
 */
@Composable
fun AppButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.SECONDARY,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    fullWidth: Boolean = false,
) {
    val content: @Composable RowScope.() -> Unit = {
        if (busy) {
            // Its own node, so the button keeps its label as its name and the spinner is named apart.
            val spinner = Modifier.semantics(mergeDescendants = true) { contentDescription = LOADING }
            CircularProgressIndicator(spinner.size(14.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
            Spacer(Modifier.width(Spacing.m))
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(IconSize.inline))
            Spacer(Modifier.width(Spacing.m))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val shape = MaterialTheme.shapes.small
    val phone = windowClass.compact
    val padding = PaddingValues(horizontal = if (phone) Spacing.xxl else Spacing.xl)
    val height =
        when {
            phone -> Modifier.heightIn(min = TouchTarget.button).widthIn(min = TouchTarget.min)
            else -> Modifier.heightIn(min = 36.dp)
        }.then(if (fullWidth) Modifier.fillMaxWidth() else Modifier).then(modifier)
    val colors = MaterialTheme.colorScheme
    when (kind) {
        ButtonKind.PRIMARY, ButtonKind.DANGER_FILLED ->
            Button(
                onClick,
                height,
                enabled = enabled && !busy,
                shape = shape,
                contentPadding = padding,
                colors =
                    if (kind == ButtonKind.DANGER_FILLED) {
                        ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                content = content,
            )
        ButtonKind.SECONDARY ->
            OutlinedButton(
                onClick,
                height,
                enabled = enabled && !busy,
                shape = shape,
                contentPadding = padding,
                border = BorderStroke(1.dp, colors.outline),
                colors = ButtonDefaults.outlinedButtonColors(containerColor = colors.surface, contentColor = colors.onSurface),
                content = content,
            )
        ButtonKind.GHOST ->
            TextButton(
                onClick,
                height,
                enabled = enabled && !busy,
                shape = shape,
                contentPadding = padding,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                content = content,
            )
        ButtonKind.DANGER ->
            OutlinedButton(
                onClick,
                height,
                enabled = enabled && !busy,
                shape = shape,
                contentPadding = padding,
                border = BorderStroke(1.dp, colors.error.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                content = content,
            )
    }
}

/** A square 36 dp icon button with a tooltip. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun IconAction(
    icon: ImageVector,
    tooltip: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    bordered: Boolean = true,
) {
    WithTooltip(tooltip) {
        val colors = MaterialTheme.colorScheme
        // In a phone frame the 36 dp button sits in a [TouchTarget.min] hit area that takes the press.
        val phone = windowClass.compact
        Box(
            if (phone) {
                Modifier
                    .size(TouchTarget.min)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            } else {
                Modifier
            },
            contentAlignment = Alignment.Center,
        ) {
            IconFace(icon, tooltip, if (phone) null else onClick, enabled, bordered)
        }
    }
}

/** An [IconAction]'s 36 dp face: bordered on the surface, or bare; clickable unless [onClick] is null (its hit area is). */
@Composable
private fun IconFace(
    icon: ImageVector,
    tooltip: String,
    onClick: (() -> Unit)?,
    enabled: Boolean,
    bordered: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(36.dp)
            .clip(MaterialTheme.shapes.small)
            .then(
                if (bordered) {
                    Modifier
                        .border(
                            1.dp,
                            colors.outline,
                            MaterialTheme.shapes.small,
                        ).background(colors.surface)
                } else {
                    Modifier
                },
            ).then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, tooltip, Modifier.size(17.dp), tint = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.5f))
    }
}

/** Shows [text] in a small popup ([TooltipBubble]) while the pointer rests on [content]. */
@Composable
expect fun WithTooltip(
    text: String,
    content: @Composable () -> Unit,
)

/** The popup [WithTooltip] shows. */
@Composable
internal fun TooltipBubble(text: String) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 6.dp,
    ) {
        Text(
            text,
            Modifier.padding(horizontal = Spacing.ml, vertical = Spacing.m).widthIn(max = 260.dp),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * A bordered button showing [value] with a chevron, so it reads as a drop-down. [leading] and a muted [subtitle] under
 * the value make it an identity switcher; [fillWidth] stretches it and pins the chevron to the end.
 */
@Composable
fun SelectButton(
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    prefix: String? = null,
    expanded: Boolean = false,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    subtitle: String? = null,
    shape: Shape = MaterialTheme.shapes.small,
    contentPadding: PaddingValues = PaddingValues(start = Spacing.l, end = Spacing.ml),
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = if (windowClass.compact) TouchTarget.button else 36.dp)
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (expanded || hovered) colors.primary else colors.outline, shape)
            .clickable(interaction, null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (leading != null) Spacing.ml else Spacing.m),
    ) {
        leading?.invoke()
        prefix?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(Modifier.weight(1f, fill = fillWidth)) {
            Text(
                value,
                style = if (subtitle != null) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let { Muted(it) }
        }
        ExpandChevron(expanded, 16.dp)
    }
}

/** A drop-down's chevron, [size] square, turned to point up while [expanded]. */
@Composable
fun ExpandChevron(
    expanded: Boolean,
    size: Dp,
    contentDescription: String? = null,
) {
    val turn by animateFloatAsState(if (expanded) 180f else 0f, Motion.short())
    Icon(AppIcons.ChevronDown, contentDescription, Modifier.size(size).rotate(turn), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * A [SelectButton] that opens a menu of [options], each with the muted line [subtitleOf] gives it, if any; [fillWidth]
 * makes it as wide as its container.
 */
@Composable
fun <T> Dropdown(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    prefix: String? = null,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    subtitleOf: (T) -> String? = { null },
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier.then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)) {
        SelectButton(
            labelOf(selected),
            { expanded = true },
            prefix = prefix,
            expanded = expanded,
            enabled = enabled,
            fillWidth = fillWidth,
        )
        AppMenu(expanded, { expanded = false }) {
            options.forEach { option ->
                MenuRow(labelOf(option), { onSelect(option) }, selected = option == selected, subtitle = subtitleOf(option))
            }
        }
    }
}
