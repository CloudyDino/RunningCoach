package com.runningcoach.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.theme.ext

/** The glow's ellipse; its centre sits above the top edge by [GLOW_ABOVE] of the glowing area's height. */
private val GlowWidth = 1200.dp
private val GlowHeight = 500.dp
private const val GLOW_ABOVE = 0.1f
private const val GLOW_ALPHA = 0.14f

/** The launch and connect screens' violet glow from above the top edge (LA-2). */
@Composable
internal fun Modifier.topGlow(): Modifier {
    val color = ext.data2.copy(alpha = GLOW_ALPHA)
    return drawBehind {
        val centre = Offset(size.width / 2, -GLOW_ABOVE * size.height)
        val radius = GlowWidth.toPx() / 2
        // A circle squashed to the glow's ellipse about its centre.
        scale(1f, GlowHeight / GlowWidth, centre) {
            drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), centre, radius), radius, centre)
        }
    }
}
