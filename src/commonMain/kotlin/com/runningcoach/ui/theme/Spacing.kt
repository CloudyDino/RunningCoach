package com.runningcoach.ui.theme

import androidx.compose.ui.unit.dp

/** The app's spacing scale: every padding and gap between elements is one of these. */
object Spacing {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 6.dp
    val m = 8.dp
    val ml = 10.dp
    val l = 12.dp
    val xl = 14.dp
    val xxl = 16.dp

    /** Above and below the content of an inset box, with [xl] at its sides. */
    val inset = 11.dp

    /** Between cards and page sections. */
    val section = 18.dp
    val wide = 22.dp
    val pane = 24.dp

    /** Page padding in a wide window, and in a narrow one. */
    val page = 28.dp
    val pageCompact = 20.dp

    /** Below a page's last section. */
    val pageEnd = 40.dp
}

/** The stripes over an away period's span bar (`spanHatch`): the gap between them and their width. */
object Hatch {
    val spacing = 6.dp
    val stroke = 1.dp

    /** A hatched chart bar's height when it has none, so an away week with nothing planned still shows. */
    val stub = 10.dp
}

/** Line widths: the hairline border of every card, inset, notice, pill, keyboard hint and divider. */
object Strokes {
    val hairline = 1.dp

    /** The ring a control added for the keyboard draws while it has focus, and only then. */
    val focus = 2.dp
}

/**
 * Sizes the suggestions triage list and its review sheet use: the keyboard hint's corner, the review sheet's width, a
 * changed-week row's label and figure columns, and the date column of the replaced days.
 */
object TriageSize {
    val kbdCorner = 5.dp
    val sheetWidth = 640.dp
    val weekLabel = 110.dp
    val weekFigure = 120.dp
    val dayLabel = 96.dp
}

/**
 * Shadows: a panel laid over the page, such as the calendar's overlaid drawer, the shortcut list and the review sheet;
 * a calendar chip lifted off the grid while it is dragged or swapped.
 */
object Elevation {
    val overlay = 16.dp
    val lifted = 6.dp
}

/** The app's icon sizes. */
object IconSize {
    /** A notice's leading icon. */
    val notice = 18.dp

    /** An icon set in a line of text or a button: check marks, chevrons, arrows, button icons. */
    val inline = 16.dp

    /** An icon the height of a tag's or a chip's small text: a chip's check and off-target triangle, a tag's icon. */
    val small = 11.dp
}

/**
 * The Dashboard's strips: a workout profile's height in the calendar drawer and on Today and the gap between its blocks;
 * the season ribbon's week height, gap and corner, and its "you" marker line; a readiness range bar's height, its
 * marker's width and height, its label and value columns, and the verdict badge.
 */
object StripSize {
    val profile = 40.dp
    val profileToday = 46.dp
    val profileGap = 2.dp
    val ribbon = 12.dp
    val ribbonGap = 3.dp
    val ribbonCorner = 3.dp
    val marker = 2.dp
    val range = 6.dp
    val rangeMarkerWidth = 3.dp
    val rangeMarkerHeight = 12.dp
    val rangeLabel = 84.dp
    val rangeValue = 72.dp
    val badge = 34.dp
}

/** An athlete's avatar: its usual size, and the attention dot on its corner. */
object AvatarSize {
    val regular = 30.dp
    val flag = 10.dp
}

/** The plan form's controls: the height of an input, and the width of a runs-per-week stepper's − and + buttons. */
object FormSize {
    val control = 38.dp
    val stepperButton = 34.dp
}

/**
 * The date picker dialog: Material's own width and tallest height, the window it needs around it before it is shown
 * constrained instead (a phone's width, or a Short window's height; P3), the margin it keeps from the window's edges then,
 * and its buttons' spacing and padding, as Material's. Constrained, it scrolls, and below [width], which its seven 48 dp
 * day columns need, it is scaled down rather than cut.
 */
object PickerSize {
    val width = 360.dp
    val height = 568.dp
    val fitWidth = 392.dp
    val fitHeight = 480.dp
    val margin = 8.dp
    val buttonGap = 8.dp
    val buttonsEnd = 6.dp
    val buttonsBottom = 8.dp
}

/** The plan builder's empty preview: the round mark before each checklist line. */
object ChecklistSize {
    val mark = 18.dp
}

/** The keyboard shortcut list: its width, its keys' column, and how far below the page top it opens, clear of the header. */
object ShortcutSize {
    val listWidth = 340.dp
    val keyColumn = 76.dp
    val listTop = 72.dp
}

/**
 * The Fitness card: the form block's width beside the chart, its zone scale's height, bar, gap between zones and
 * markers, and the fitness and fatigue chart's height.
 */
object FitnessSize {
    val formBlock = 360.dp
    val scale = 36.dp
    val scaleBar = 8.dp
    val scaleGap = 2.dp
    val scaleMarker = 12.dp
    val chart = 140.dp
}

/** Spacing on a phone (PLAN §3): the page's side padding, the gap between sections and a card's padding. */
object PhoneSpacing {
    val page = 16.dp
    val section = 16.dp
    val panel = 14.dp

    /** Above the top bar, under the window's top edge. */
    val pageTop = 8.dp
}

/**
 * Touch targets in a phone frame, a phone or a short window (G4): every control is at least [min] across, never under [floor]; a button is [button]
 * tall, and an icon or small control draws at [visual] inside its [min] hit area.
 */
object TouchTarget {
    val min = 48.dp
    val floor = 44.dp
    val button = 44.dp
    val visual = 36.dp

    /** A text field's height, the date field's calendar icon and a secret field's eye. */
    val field = 48.dp
    val fieldIcon = 22.dp
}

/**
 * The phone frame: the bottom tab bar's tab height, the selected tab's pill and its icon, the count badge's least width
 * and its ring; the top bar's height and avatar; a sheet's corner, its handle, a row's height and its avatar and icon,
 * the sheet's widest and how much of the window it may cover; and the compact rail's width for a short window.
 */
object PhoneFrameSize {
    val tab = 56.dp
    val tabBarTop = 4.dp
    val pillWidth = 56.dp
    val pillHeight = 32.dp
    val tabIcon = 22.dp
    val badgeMin = 18.dp
    val badgeRing = 2.dp
    val topBar = 56.dp
    val topAvatar = 36.dp
    val sheetCorner = 24.dp
    val handleWidth = 40.dp
    val handleHeight = 4.dp
    val sheetRow = 52.dp
    val sheetAvatar = 36.dp
    val sheetIcon = 22.dp
    val sheetWidth = 640.dp
    const val SHEET_HEIGHT_FRACTION = 0.92f
    val rail = 64.dp
    val statusDot = 8.dp
}

/**
 * The phone Calendar's agenda (PLAN phase 4): the date column's width, today's date disc, a day row's least height (a
 * whole touch target), the stripe a span tints its days with, a workout card's padding, its done check, its zone dot and
 * the border of the one selected.
 */
object AgendaSize {
    val dateColumn = 44.dp
    val today = 30.dp
    val row = 44.dp
    val spanStripe = 3.dp
    val cardPadding = 12.dp
    val check = 18.dp
    val dot = 8.dp
    val selected = 2.dp
}
