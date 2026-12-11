package com.runningcoach.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.runningcoach.ui.theme.AvatarSize
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.TouchTarget
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.control
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.notice
import com.runningcoach.ui.windowClass

/**
 * Whether a [Panel] draws bare, as its content alone: inside a phone sheet, whose surface is the card already (PLAN §3,
 * no panel inside a panel). Nothing provides it at desktop sizes.
 */
val LocalPanelBare = compositionLocalOf { false }

/** A hairline-bordered card, the app's one container; a little tighter on a phone, and bare in a sheet ([LocalPanelBare]). */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    padding: PaddingValues =
        if (windowClass.phone) {
            PaddingValues(PhoneSpacing.panel)
        } else {
            PaddingValues(horizontal = Spacing.section, vertical = Spacing.xxl)
        },
    spacing: Dp = Spacing.l,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalPanelBare.current) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(spacing), content = content)
        return
    }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(Strokes.hairline, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

/** A box inside a card, one step darker than it, with a hairline border; [onClick] makes it clickable, with a trailing chevron. */
@Composable
fun Inset(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(Strokes.hairline, ext.hairline, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = Spacing.xl, vertical = Spacing.inset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs), content = content)
        if (onClick !=
            null
        ) {
            Icon(AppIcons.ChevronRight, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * A card title with an optional [badge] right after it (a count tag), an optional muted period on the right and optional
 * trailing content.
 */
@Composable
fun PanelHeader(
    title: String,
    period: String? = null,
    badge: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    // On a phone the period takes its own line under the title, so the title never breaks mid-word (D2).
    if (windowClass.phone && period != null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            PanelHeader(title, null, badge, trailing)
            Text(period, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false).asHeading())
            badge?.invoke()
        }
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
) = Text(
    text.uppercase(),
    modifier = modifier,
    style = MaterialTheme.typography.labelSmall,
    color = color,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
)

@Composable
fun Muted(
    text: String,
    modifier: Modifier = Modifier,
    small: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = Int.MAX_VALUE,
) = Text(
    text,
    modifier = modifier,
    style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
    color = color,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
)

@Composable
fun ErrorText(
    text: String,
    modifier: Modifier = Modifier,
) = Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

/** A hairline divider in [color], by default the soft `outlineVariant` that separates content inside a card. */
@Composable
fun Hairline(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.outlineVariant,
) = HorizontalDivider(modifier, thickness = Strokes.hairline, color = color)

enum class Tone { NEUTRAL, ATTENTION, SUCCESS, DANGER, PRIMARY }

/** [this] tone's words and meaningful icons: the darker text variant of a warning or success colour. */
@Composable
private fun Tone.color(): Color =
    when (this) {
        Tone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
        Tone.ATTENTION -> ext.attentionText
        Tone.SUCCESS -> ext.successText
        Tone.DANGER -> MaterialTheme.colorScheme.error
        Tone.PRIMARY -> MaterialTheme.colorScheme.primary
    }

/** [this] tone's bright colour, which tints and outlines take. */
@Composable
private fun Tone.fill(): Color =
    when (this) {
        Tone.ATTENTION -> ext.attention
        Tone.SUCCESS -> ext.success
        else -> color()
    }

/**
 * A small rounded label, for example a state or a rule category; an [icon] in [iconTone] leads it, such as a warning
 * triangle on a neutral tag, so its meaning never rests on colour alone. With [wrap] a text too long for one line takes
 * more, where the whole label matters, as a move's violation does; else it ends in an ellipsis.
 */
@Composable
fun Tag(
    text: String,
    tone: Tone = Tone.NEUTRAL,
    icon: ImageVector? = null,
    iconTone: Tone = tone,
    wrap: Boolean = false,
) {
    val c = tone.color()
    Row(
        Modifier
            // A pill's ends would clip the corners of a wrapped label's lines.
            .clip(if (wrap) MaterialTheme.shapes.small else CircleShape)
            .background(if (tone == Tone.NEUTRAL) MaterialTheme.colorScheme.surfaceVariant else tone.fill().copy(alpha = 0.15f))
            .padding(horizontal = Spacing.m, vertical = Spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        icon?.let { Icon(it, null, Modifier.size(IconSize.small), tint = iconTone.color()) }
        Text(
            text,
            style = MaterialTheme.typography.caption,
            color = c,
            maxLines = if (wrap) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * How many dialogs are open, so the app-wide shortcuts stay quiet behind one (DESIGN "Keyboard shortcuts"); each dialog
 * reports to the shell's through [DialogShown].
 */
class OpenDialogs {
    private var count = 0

    val open: Boolean get() = count > 0

    internal fun enter() {
        count++
    }

    internal fun leave() {
        count = (count - 1).coerceAtLeast(0)
    }
}

/** The shell's [OpenDialogs]. */
val LocalOpenDialogs = staticCompositionLocalOf { OpenDialogs() }

/** Counts the dialog composed with this as open in [LocalOpenDialogs] for as long as it shows. */
@Composable
fun DialogShown() {
    val dialogs = LocalOpenDialogs.current
    DisposableEffect(dialogs) {
        dialogs.enter()
        onDispose { dialogs.leave() }
    }
}

/**
 * A modal confirmation on the surface colour with the large shape: [title], [text], a [confirmKind] [confirmLabel] button
 * and Cancel; dismissing it, by Cancel or outside it, calls [onDismiss]. While it shows, the app's shortcuts are off. In a
 * phone frame it is a full-screen [AdaptiveSheet], its two buttons stacked full width at its foot, and ✕ or Back
 * declines as Cancel does.
 */
@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmKind: ButtonKind = ButtonKind.PRIMARY,
    enabled: Boolean = true,
) {
    if (windowClass.compact) {
        AdaptiveSheet(
            onDismiss,
            title,
            actions = {
                AppButton(confirmLabel, onConfirm, kind = confirmKind, fullWidth = true, enabled = enabled)
                AppButton("Cancel", onDismiss, kind = ButtonKind.GHOST, fullWidth = true)
            },
            content = { Text(text, style = MaterialTheme.typography.bodyMedium) },
            dialog = {},
        )
        return
    }
    DialogShown()
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.modalContent(title, onDismiss),
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, Modifier.asHeading(), style = MaterialTheme.typography.titleMedium) },
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { AppButton(confirmLabel, onConfirm, kind = confirmKind, enabled = enabled) },
        dismissButton = { AppButton("Cancel", onDismiss, kind = ButtonKind.GHOST) },
    )
}

/** An inline message with an icon; [action] sits on the right. A [transparent] one is only outlined, for a quiet aside. */
@Composable
fun Notice(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.NEUTRAL,
    icon: ImageVector = AppIcons.Info,
    transparent: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) = Notice(AnnotatedString(text), modifier, tone, icon, transparent, action)

/** A [Notice] whose [text] carries its own styles, such as an emphasised path. */
@Composable
fun Notice(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.NEUTRAL,
    icon: ImageVector = AppIcons.Info,
    transparent: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.noticeFrame(tone, transparent),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
    ) {
        Icon(icon, null, Modifier.size(IconSize.notice), tint = tone.color())
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.notice)
        action?.invoke()
    }
}

/**
 * A notice's frame in [tone]: the full width, the medium shape, a tint of the tone's bright colour (the low surface when
 * neutral, none when [transparent]) and a hairline in it, and the notice's padding. [Receipt] shares it.
 */
@Composable
private fun Modifier.noticeFrame(
    tone: Tone,
    transparent: Boolean = false,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val bright = tone.fill()
    val shape = MaterialTheme.shapes.medium
    val fill =
        when {
            transparent -> null
            tone == Tone.NEUTRAL -> colors.surfaceContainerLow
            else -> bright.copy(alpha = NOTICE_TINT_ALPHA)
        }
    return fillMaxWidth()
        .clip(shape)
        .then(if (fill != null) Modifier.background(fill) else Modifier)
        .border(Strokes.hairline, if (tone == Tone.NEUTRAL) colors.outline else bright.copy(alpha = NOTICE_BORDER_ALPHA), shape)
        .padding(horizontal = Spacing.xl, vertical = Spacing.l)
}

/** A notice's tint and border, from its tone's bright colour. */
private const val NOTICE_TINT_ALPHA = 0.1f
private const val NOTICE_BORDER_ALPHA = 0.45f

/** A round avatar with the athlete's initials; [flag] adds an amber attention dot. */
@Composable
fun Avatar(
    name: String,
    color: Color,
    size: Dp = AvatarSize.regular,
    flag: Boolean = false,
) {
    Box(Modifier.size(size)) {
        Box(Modifier.size(size).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
            Text(
                initials(name),
                style = MaterialTheme.typography.labelMedium.copy(fontSize = (size.value * 0.38f).sp),
                color = ext.onData,
            )
        }
        if (flag) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(AvatarSize.flag)
                    .clip(CircleShape)
                    .background(ext.sidebar)
                    .padding(Spacing.xxs)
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

/** The first word of [name], as the icon rail shows the athlete; an id like `i123456` stays whole. */
fun firstName(name: String): String = name.trim().split(Regex("""\s+""")).first()

/** Avatar colour for the athlete at [index] in the switcher. */
@Composable
fun athleteColor(index: Int): Color {
    val palette = listOf(ext.data1, ext.data2, ext.data3, ext.success, ext.attention, ext.zoneT)
    return palette[index.mod(palette.size)]
}

/** A keyboard key as a hint shows it, such as `J`: monospaced in a small bordered box. */
@Composable
fun Kbd(key: String) {
    val shape = RoundedCornerShape(TriageSize.kbdCorner)
    Text(
        key,
        Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(Strokes.hairline, ext.hairline, shape)
            .padding(horizontal = Spacing.xs),
        style = DataStyles.small,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * A filter pill with its [count], such as "Volume 9": outlined, or tinted in the primary colour while [selected]; a tab
 * to assistive technology.
 */
@Composable
fun FilterPill(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .background(if (selected) colors.primary.copy(alpha = SELECTED_TINT_ALPHA) else colors.surface)
            .border(Strokes.hairline, if (selected) colors.primary else ext.hairline, CircleShape)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .then(if (windowClass.compact) Modifier.heightIn(min = TouchTarget.button) else Modifier)
            .padding(horizontal = Spacing.ml, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.control,
            color = if (selected) colors.onSurface else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text("$count", style = DataStyles.small, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** How strongly a selected pill is tinted with the primary colour. */
private const val SELECTED_TINT_ALPHA = 0.12f

/**
 * A card of rows under a header band: [title], its [count], an optional muted [note] and [trailing] content on the right;
 * [content] holds the rows, each set apart by a [Hairline].
 */
@Composable
fun GroupCard(
    title: String,
    count: Int?,
    modifier: Modifier = Modifier,
    note: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(Strokes.hairline, MaterialTheme.colorScheme.outline),
    ) {
        Column {
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = Spacing.section, vertical = Spacing.l),
                horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    Modifier.asHeading(),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                count?.let { Text("$it", style = DataStyles.small, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                note?.let { Muted(it) }
                if (trailing != null) {
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.m, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        content = trailing,
                    )
                }
            }
            if (content != null) {
                Hairline(color = MaterialTheme.colorScheme.outline)
                Column(content = content)
            }
        }
    }
}

/**
 * What a write did, in a [Notice]'s success frame: a check, the [headline], a muted [detail] and [actions], such as
 * "View in Calendar". One row, never a FlowRow: a FlowRow with a weighted child under-reports its intrinsic height, so
 * in an equal-height split ([Panes]) it was held to the check's height and left the rest unplaced (QA-30).
 */
@Composable
fun Receipt(
    headline: String,
    detail: String?,
    modifier: Modifier = Modifier,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier.noticeFrame(Tone.SUCCESS),
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            AppIcons.Check,
            "Done",
            Modifier.clip(CircleShape).background(Tone.SUCCESS.color()).padding(Spacing.xs),
            tint = MaterialTheme.colorScheme.surface,
        )
        Column(Modifier.weight(1f)) {
            Text(headline, style = MaterialTheme.typography.titleSmall)
            detail?.let { Muted(it) }
        }
        if (actions != null) Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), content = actions)
    }
}

/**
 * One line, [title] with a chevron, that shows [text] under it once tapped, and hides it again: on a phone, the notes a
 * desktop page shows in full, said once and out of the way (G9). It is a whole touch target.
 */
@Composable
fun Disclosure(
    title: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = TouchTarget.min)
                .clip(MaterialTheme.shapes.medium)
                .clickable(role = Role.Button) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            Icon(AppIcons.Info, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Muted(title, Modifier.weight(1f), small = false, maxLines = 1)
            ExpandChevron(open, IconSize.inline)
        }
        if (open) Muted(text)
    }
}
