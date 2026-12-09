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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.control
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.windowClass

/**
 * How many text inputs have focus, so app-wide single-key shortcuts stay quiet while the user types (DESIGN "Keyboard
 * shortcuts"), and a phone's bottom bar gives way to the on-screen keyboard. Observable in composition. A part of the
 * window that keeps its own count, as the phone frame does, passes each input on to its [enclosing] one, so the shell's
 * shortcuts still hear of it.
 */
class TextFocus(
    private val enclosing: TextFocus? = null,
) {
    private var count by mutableIntStateOf(0)

    val focused: Boolean get() = count > 0

    internal fun enter() {
        count++
        enclosing?.enter()
    }

    internal fun leave() {
        if (count == 0) return
        count--
        enclosing?.leave()
    }
}

/** What an [Input] marked as an error says of itself when no [Labelled] error names the problem. */
internal const val INVALID = "Invalid entry"

/** The shell's [TextFocus], which every [Input] reports to. */
val LocalTextFocus = staticCompositionLocalOf { TextFocus() }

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

/**
 * The bare 38 dp input box used by [Field]; [trailing] sits at its end, after any suffix. Its accessible name is [label]
 * or, inside [Labelled], that label with its error or help; [isError] marks it invalid for assistive technology too.
 */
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
    label: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val field = LocalFieldLabel.current
    val spoken = label?.let { listOfNotNull(it, field?.error ?: field?.help).joinToString(", ") } ?: field?.spoken
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val textFocus = LocalTextFocus.current
    DisposableEffect(focused, textFocus) {
        // Taken now: `focused` read when the effect is disposed is already the new value.
        val entered = focused
        if (entered) textFocus.enter()
        onDispose { if (entered) textFocus.leave() }
    }
    val blur by rememberUpdatedState(onBlur)
    LaunchedEffect(interaction) {
        interaction.interactions.collect { if (it is FocusInteraction.Unfocus) blur?.invoke() }
    }
    var reveal by remember { mutableStateOf(false) }
    val phone = windowClass.compact
    val border =
        when {
            isError -> colors.error
            focused -> colors.primary
            else -> colors.outline
        }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        // Named by its label rather than its placeholder, which the browser's mirror would otherwise read as its name.
        modifier =
            modifier.semantics {
                spoken?.takeIf { it.isNotEmpty() }?.let { contentDescription = it }
                if (isError) error(field?.error ?: INVALID)
            },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        interactionSource = interaction,
        visualTransformation = if (secret && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke() }),
        decorationBox = { inner ->
            Row(
                Modifier
                    .height(if (phone) TouchTarget.field else 38.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.background)
                    .border(if (focused) 1.5.dp else 1.dp, border, MaterialTheme.shapes.small)
                    .padding(horizontal = Spacing.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.faint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                suffix?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                if (secret) {
                    val icon = if (reveal) AppIcons.EyeOff else AppIcons.Eye
                    val label = if (reveal) "Hide" else "Show"
                    if (phone) {
                        // The eye keeps its look in a [TouchTarget.min] hit area at the field's end.
                        Box(
                            Modifier.size(TouchTarget.min).clip(CircleShape).clickable(role = Role.Button) { reveal = !reveal },
                            contentAlignment = Alignment.Center,
                        ) { Icon(icon, label, Modifier.size(TouchTarget.fieldIcon), tint = colors.onSurfaceVariant) }
                    } else {
                        Icon(
                            icon,
                            label,
                            Modifier.size(18.dp).clip(CircleShape).clickable(role = Role.Button) { reveal = !reveal },
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
                trailing?.invoke()
            }
        },
    )
}

/**
 * The rows an [AppMenu] holds: choices, actions and dividers. Choosing a row dismisses the menu, then runs the row.
 */
class AppMenuScope internal constructor(
    private val dismiss: () -> Unit,
    private val sheet: Boolean = false,
) {
    /**
     * A choice: [label] with an optional [subtitle] under it, muted unless [subtitleColor] says otherwise, and [leading]
     * content before it; [selected] tints and ticks it.
     */
    @Composable
    fun MenuRow(
        label: String,
        onClick: () -> Unit,
        selected: Boolean = false,
        subtitle: String? = null,
        subtitleColor: Color = Color.Unspecified,
        leading: (@Composable () -> Unit)? = null,
    ) = MenuItemRow(label, Color.Unspecified, onClick, selected, subtitle, subtitleColor, leading)

    /** An action the menu leads to, such as "Manage athletes…", in the primary colour. */
    @Composable
    fun MenuAction(
        label: String,
        onClick: () -> Unit,
    ) = MenuItemRow(
        label,
        MaterialTheme.colorScheme.primary,
        onClick,
        selected = false,
        subtitle = null,
        subtitleColor = Color.Unspecified,
        leading = null,
    )

    /** A hairline between groups of rows. */
    @Composable
    fun MenuDivider() = Hairline(Modifier.padding(vertical = Spacing.xs), color = ext.hairline)

    @Composable
    private fun MenuItemRow(
        label: String,
        color: Color,
        onClick: () -> Unit,
        selected: Boolean,
        subtitle: String?,
        subtitleColor: Color,
        leading: (@Composable () -> Unit)?,
    ) {
        val colors = MaterialTheme.colorScheme
        if (sheet) {
            SheetMenuRow(label, color, selected, subtitle, subtitleColor, leading) {
                dismiss()
                onClick()
            }
            return
        }
        DropdownMenuItem(
            text = {
                Column {
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = color)
                    subtitle?.let { Muted(it, color = subtitleColor.takeOrElse { MaterialTheme.colorScheme.onSurfaceVariant }) }
                }
            },
            onClick = {
                dismiss()
                onClick()
            },
            modifier =
                Modifier
                    .padding(horizontal = Spacing.s)
                    .clip(MaterialTheme.shapes.small)
                    .background(if (selected) colors.primaryContainer else Color.Transparent),
            leadingIcon = leading,
            trailingIcon = if (selected) ({ Icon(AppIcons.Check, null, Modifier.size(IconSize.inline), tint = colors.primary) }) else null,
        )
    }
}

/**
 * The app's one drop-down menu (SPEC AC 100): the card surface with a hairline border, no shadow and the menu shape,
 * [header] in capitals above the [content] rows.
 */
@Composable
fun AppMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset.Zero,
    header: String? = null,
    content: @Composable AppMenuScope.() -> Unit,
) {
    // In a phone frame the menu is a sheet from the bottom, its rows the full width and at least [TouchTarget.min] tall.
    if (windowClass.compact) {
        if (expanded) {
            BottomSheet(onDismiss, title = header) {
                header?.let { Cap(it, Modifier.padding(horizontal = Spacing.s, vertical = Spacing.s)) }
                AppMenuScope(onDismiss, sheet = true).content()
            }
        }
        return
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier,
        offset = offset,
        shape = MaterialTheme.shapes.medium,
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, ext.hairline),
    ) {
        header?.let { Cap(it, Modifier.padding(horizontal = Spacing.xxl, vertical = Spacing.s)) }
        AppMenuScope(onDismiss).content()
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
    // In a phone frame each option is a whole touch target.
    val phone = windowClass.compact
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
                    .then(if (phone) Modifier.heightIn(min = TouchTarget.button).widthIn(min = TouchTarget.min) else Modifier)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (on) colors.surfaceVariant else Color.Transparent)
                    .clickable(enabled = active && !on, role = Role.Tab) { onSelect(option) }
                    .semantics { this.selected = on }
                    .padding(horizontal = Spacing.l, vertical = Spacing.s),
                contentAlignment = Alignment.Center,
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
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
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

private val NoFill = Color.Transparent

/** A menu row in a phone's sheet: [leading], [label] over its [subtitle], and a tick when [selected]. */
@Composable
private fun SheetMenuRow(
    label: String,
    color: Color,
    selected: Boolean,
    subtitle: String?,
    subtitleColor: Color,
    leading: (@Composable () -> Unit)?,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TouchTarget.min)
            .clip(MaterialTheme.shapes.small)
            .background(if (selected) colors.primaryContainer else NoFill)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = Spacing.l, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = color.takeOrElse { colors.onSurface })
            subtitle?.let { Muted(it, color = subtitleColor.takeOrElse { colors.onSurfaceVariant }) }
        }
        if (selected) Icon(AppIcons.Check, null, Modifier.size(IconSize.notice), tint = colors.primary)
    }
}
