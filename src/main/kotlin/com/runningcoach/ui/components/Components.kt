package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.ui.theme.ext

/** Space between cards and page sections. */
val Gap = 18.dp

/** A hairline-bordered card, the app's one container. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

/** A card title with an optional muted period on the right and optional trailing content. */
@Composable
fun PanelHeader(
    title: String,
    period: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        period?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        trailing?.invoke(this)
    }
}

/** Uppercase monospaced label for figures and column heads. */
@Composable
fun Cap(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) = Text(text.uppercase(), modifier = modifier, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)

@Composable
fun Muted(
    text: String,
    modifier: Modifier = Modifier,
    small: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) = Text(
    text,
    modifier = modifier,
    style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
    color = color,
)

@Composable
fun ErrorText(
    text: String,
    modifier: Modifier = Modifier,
) = Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

@Composable
fun Hairline(modifier: Modifier = Modifier) =
    HorizontalDivider(modifier, thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

enum class ButtonKind { PRIMARY, SECONDARY, GHOST, DANGER }

/** The app's one button: 36 dp, 9 dp corners, optional leading icon and busy spinner. */
@Composable
fun AppButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.SECONDARY,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    val content: @Composable RowScope.() -> Unit = {
        if (busy) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
    val shape = MaterialTheme.shapes.small
    val padding = PaddingValues(horizontal = 14.dp)
    val height = Modifier.heightIn(min = 36.dp).then(modifier)
    val colors = MaterialTheme.colorScheme
    when (kind) {
        ButtonKind.PRIMARY ->
            Button(onClick, height, enabled = enabled && !busy, shape = shape, contentPadding = padding, content = content)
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
                ).clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, tooltip, Modifier.size(17.dp), tint = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.5f))
        }
    }
}

/** Shows [text] in a small popup while the pointer rests on [content]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WithTooltip(
    text: String,
    content: @Composable () -> Unit,
) {
    TooltipArea(
        tooltip = {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shadowElevation = 6.dp,
            ) {
                Text(
                    text,
                    Modifier.padding(horizontal = 10.dp, vertical = 7.dp).widthIn(max = 260.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        delayMillis = 400,
        tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(8.dp, 16.dp)),
        content = content,
    )
}

/** A bordered button showing [value] with a chevron, so it reads as a drop-down. */
@Composable
fun SelectButton(
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    prefix: String? = null,
    expanded: Boolean = false,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        modifier
            .heightIn(min = 36.dp)
            .clip(MaterialTheme.shapes.small)
            .background(colors.surface)
            .border(1.dp, if (expanded || hovered) colors.primary else colors.outline, MaterialTheme.shapes.small)
            .clickable(interaction, null, enabled = enabled, onClick = onClick)
            .padding(start = 12.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        prefix?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1) }
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = fillWidth),
        )
        Icon(AppIcons.ChevronDown, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
    }
}

/** A [SelectButton] that opens a menu of [options]. */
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
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        SelectButton(
            labelOf(selected),
            { expanded = true },
            if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            prefix = prefix,
            expanded = expanded,
            enabled = enabled,
            fillWidth = fillWidth,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, shape = MaterialTheme.shapes.medium) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(labelOf(option), style = MaterialTheme.typography.bodyMedium) },
                    trailingIcon =
                        if (option ==
                            selected
                        ) {
                            ({ Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary) })
                        } else {
                            null
                        },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

/** A labelled single-line input: label above, 38 dp field, help or error below. */
@Composable
fun Field(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    help: String? = null,
    error: String? = null,
    suffix: String? = null,
    secret: Boolean = false,
    onSubmit: (() -> Unit)? = null,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label.isNotEmpty()) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Input(value, onValueChange, Modifier.fillMaxWidth(), placeholder, error != null, suffix, secret, onSubmit)
        when {
            error != null -> ErrorText(error)
            help != null -> Muted(help)
        }
    }
}

/** The bare 38 dp input box used by [Field]. */
@Composable
fun Input(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    isError: Boolean = false,
    suffix: String? = null,
    secret: Boolean = false,
    onSubmit: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var reveal by remember { mutableStateOf(false) }
    val border =
        when {
            isError -> colors.error
            focused -> colors.primary
            else -> colors.outline
        }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        interactionSource = interaction,
        visualTransformation = if (secret && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke() }),
        decorationBox = { inner ->
            Row(
                Modifier
                    .height(38.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.background)
                    .border(if (focused) 1.5.dp else 1.dp, border, MaterialTheme.shapes.small)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = ext.faint, maxLines = 1)
                    }
                    inner()
                }
                suffix?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                if (secret) {
                    Icon(
                        if (reveal) AppIcons.EyeOff else AppIcons.Eye,
                        if (reveal) "Hide" else "Show",
                        Modifier.size(18.dp).clip(CircleShape).clickable { reveal = !reveal },
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

/** A row of mutually exclusive options in a pill track. */
@Composable
fun <T> Segmented(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: (T) -> Boolean = { true },
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.background)
            .border(1.dp, colors.outline, RoundedCornerShape(10.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { option ->
            val on = option == selected
            val active = enabled(option)
            Box(
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (on) colors.surfaceVariant else Color.Transparent)
                    .clickable(enabled = active && !on) { onSelect(option) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    labelOf(option),
                    style =
                        MaterialTheme.typography.bodySmall.copy(
                            fontSize = 13.sp,
                            fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                        ),
                    color =
                        when {
                            on -> colors.onSurface
                            active -> colors.onSurfaceVariant
                            else -> ext.faint
                        },
                )
            }
        }
    }
}

enum class Tone { NEUTRAL, ATTENTION, SUCCESS, DANGER, PRIMARY }

@Composable
private fun Tone.color(): Color =
    when (this) {
        Tone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
        Tone.ATTENTION -> ext.attention
        Tone.SUCCESS -> ext.success
        Tone.DANGER -> MaterialTheme.colorScheme.error
        Tone.PRIMARY -> MaterialTheme.colorScheme.primary
    }

/** A small rounded label, for example a state or a rule category. */
@Composable
fun Tag(
    text: String,
    tone: Tone = Tone.NEUTRAL,
) {
    val c = tone.color()
    Text(
        text,
        Modifier
            .clip(CircleShape)
            .background(if (tone == Tone.NEUTRAL) MaterialTheme.colorScheme.surfaceVariant else c.copy(alpha = 0.15f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
        color = c,
        maxLines = 1,
    )
}

/** An inline message with an icon; [action] sits on the right. */
@Composable
fun Notice(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.NEUTRAL,
    icon: ImageVector = AppIcons.Info,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val accent = tone.color()
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(if (tone == Tone.NEUTRAL) colors.surfaceContainerLow else accent.copy(alpha = 0.1f))
            .border(1.dp, if (tone == Tone.NEUTRAL) colors.outline else accent.copy(alpha = 0.45f), MaterialTheme.shapes.medium)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (tone == Tone.NEUTRAL) colors.onSurfaceVariant else accent)
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp))
        action?.invoke()
    }
}

/** A selectable option card with a radio dot, a title, an optional detail line and trailing text. */
@Composable
fun OptionCard(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    trailing: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.primaryContainer else Color.Transparent)
            .border(1.dp, if (selected) colors.primary else colors.outline, MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(16.dp)
                .border(2.dp, if (selected) colors.primary else colors.onSurfaceVariant, CircleShape)
                .padding(4.dp)
                .clip(CircleShape)
                .background(if (selected) colors.primary else Color.Transparent),
        )
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
            detail?.let { Muted(it) }
        }
        trailing?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant) }
    }
}

/** A round avatar with the athlete's initials; [flag] adds an amber attention dot. */
@Composable
fun Avatar(
    name: String,
    color: Color,
    size: Dp = 30.dp,
    flag: Boolean = false,
) {
    Box(Modifier.size(size)) {
        Box(Modifier.size(size).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
            Text(
                initials(name),
                style = MaterialTheme.typography.labelMedium.copy(fontSize = (size.value * 0.38f).sp),
                color = Color(0xFF0F0F1A),
            )
        }
        if (flag) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(ext.sidebar)
                    .padding(2.dp)
                    .clip(CircleShape)
                    .background(ext.attention),
            )
        }
    }
}

/** Up to two initials from [name]; an id like `i123456` gives its first two characters. */
fun initials(name: String): String {
    val words = name.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
    return when {
        words.size >= 2 -> "${words.first().first()}${words.last().first()}"
        words.size == 1 -> words.first().take(2)
        else -> "?"
    }.uppercase()
}

/** Avatar colour for the athlete at [index] in the switcher. */
@Composable
fun athleteColor(index: Int): Color {
    val palette = listOf(ext.data1, ext.data2, ext.data3, ext.success, ext.attention, ext.zoneT)
    return palette[index.mod(palette.size)]
}
