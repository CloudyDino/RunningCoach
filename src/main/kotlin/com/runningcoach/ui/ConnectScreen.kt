package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext

/** The width of the glow's ellipse, and its height as a share of that; its centre sits above the top by [GLOW_ABOVE] of the height. */
private val GlowWidth = 1200.dp
private const val GLOW_ASPECT = 500f / 1200f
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
        scale(1f, GLOW_ASPECT, centre) {
            drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), centre, radius), radius, centre)
        }
    }
}

/** The width of the connect form's content. */
private val FormWidth = 440.dp

/** The connect form: masked API key and own athlete id. Coached athletes are added in Settings once connected. */
@Composable
fun ConnectScreen(holder: ConnectHolder) {
    val state by holder.state.collectAsState()
    Box(Modifier.fillMaxSize().topGlow().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(horizontal = Spacing.pane, vertical = Spacing.pageEnd + Spacing.m).widthIn(max = FormWidth).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxl),
        ) {
            Brand()
            Text("Connect intervals.icu", style = MaterialTheme.typography.headlineMedium)
            Muted(
                "RunningCoach reads your runs, wellness and calendar, and writes plans back to your intervals.icu account.",
                small = false,
            )
            Field(
                "API key",
                state.apiKeyInput.value,
                holder::onApiKey,
                secret = true,
                help = "intervals.icu → Settings → Developer settings. Stored in your OS keychain, never in a file.",
                onSubmit = { holder.save() },
            )
            Field(
                "Your athlete id",
                state.ownIdInput,
                holder::onOwnId,
                placeholder = "i123456",
                help = "Shown on the same intervals.icu page.",
                onSubmit = { holder.save() },
            )
            AppButton(
                if (state.saving) "Connecting…" else "Connect",
                { holder.save() },
                Modifier.fillMaxWidth().height(42.dp),
                kind = ButtonKind.PRIMARY,
                busy = state.saving,
            )
            Notice(
                buildAnnotatedString {
                    append("Coach other athletes? Add them by id in ")
                    withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append("Settings → Athletes") }
                    append(" once you're connected.")
                },
            )
            state.error?.let { ErrorText(it) }
        }
    }
}
