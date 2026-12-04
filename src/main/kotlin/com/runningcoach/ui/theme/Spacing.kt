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
}

/** The app's icon sizes. */
object IconSize {
    /** An icon set in a line of text or a button: check marks, chevrons, arrows, button icons. */
    val inline = 16.dp
}
