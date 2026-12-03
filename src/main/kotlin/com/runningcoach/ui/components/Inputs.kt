package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.control
import com.runningcoach.ui.theme.ext

/** A labelled single-line input: label above, 38 dp field, help or error below; [onBlur] runs when it loses focus. */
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
    onBlur: (() -> Unit)? = null,
) {
    Labelled(label, modifier, error = error, help = help) {
        Input(value, onValueChange, Modifier.fillMaxWidth(), placeholder, error != null, suffix, secret, onSubmit, onBlur)
    }
}

/** The bare 38 dp input box used by [Field]; [trailing] sits at its end, after any suffix. */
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
    onBlur: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val blur by rememberUpdatedState(onBlur)
    LaunchedEffect(interaction) {
        interaction.interactions.collect { if (it is FocusInteraction.Unfocus) blur?.invoke() }
    }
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
                    .padding(horizontal = Spacing.l),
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
                trailing?.invoke()
            }
        },
    )
}

/** The lift of an [AppMenu] above the page. */
private val MenuShadow = 8.dp

/**
 * One [AppMenu] row: [label] in [color], an optional muted [subtitle] under it and [leading] content before it;
 * [value] is what the menu's selection is matched against.
 */
class MenuItem(
    val label: String,
    val onClick: () -> Unit,
    val value: Any? = label,
    val subtitle: String? = null,
    val leading: (@Composable () -> Unit)? = null,
    val color: Color = Color.Unspecified,
)

/**
 * The app's one drop-down menu (SPEC AC 100): the card surface with a hairline border and the menu shape, [header] in
 * capitals above the items, the item whose value is [selected] tinted and ticked, and a divider before each index in
 * [dividerBefore]. Choosing an item dismisses the menu, then runs the item.
 */
@Composable
fun AppMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<MenuItem>,
    selected: Any?,
    dividerBefore: Set<Int> = emptySet(),
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset.Zero,
    header: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier,
        offset = offset,
        shape = MaterialTheme.shapes.medium,
        containerColor = colors.surface,
        tonalElevation = 0.dp,
        shadowElevation = MenuShadow,
        border = BorderStroke(1.dp, ext.hairline),
    ) {
        header?.let { Cap(it, Modifier.padding(horizontal = Spacing.xxl, vertical = Spacing.s)) }
        items.forEachIndexed { i, item ->
            if (i in dividerBefore) HorizontalDivider(Modifier.padding(vertical = Spacing.xs), color = ext.hairline)
            val on = item.value == selected
            DropdownMenuItem(
                text = {
                    Column {
                        Text(item.label, style = MaterialTheme.typography.bodyMedium, color = item.color)
                        item.subtitle?.let { Muted(it) }
                    }
                },
                onClick = {
                    onDismiss()
                    item.onClick()
                },
                modifier =
                    Modifier
                        .padding(horizontal = Spacing.s)
                        .clip(MaterialTheme.shapes.small)
                        .background(if (on) colors.primaryContainer else Color.Transparent),
                leadingIcon = item.leading,
                trailingIcon = if (on) ({ Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = colors.primary) }) else null,
            )
        }
    }
}

/** The gap between a [Segmented] track's border and its options. */
private val TrackInset = 3.dp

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
            .padding(TrackInset),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        options.forEach { option ->
            val on = option == selected
            val active = enabled(option)
            Box(
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (on) colors.surfaceVariant else Color.Transparent)
                    .clickable(enabled = active && !on) { onSelect(option) }
                    .padding(horizontal = Spacing.l, vertical = Spacing.s),
            ) {
                Text(
                    labelOf(option),
                    style = MaterialTheme.typography.control.copy(fontWeight = if (on) FontWeight.Medium else FontWeight.Normal),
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
            .padding(horizontal = Spacing.l, vertical = Spacing.ml),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
    ) {
        Box(
            Modifier
                .size(16.dp)
                .border(2.dp, if (selected) colors.primary else colors.onSurfaceVariant, CircleShape)
                .padding(Spacing.xs)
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
