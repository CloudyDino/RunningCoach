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
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.theme.Spacing

/** The connect form: masked API key and own athlete id. Coached athletes are added in Settings once connected. */
@Composable
fun ConnectScreen(holder: ConnectHolder) {
    val state by holder.state.collectAsState()
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(horizontal = Spacing.pane, vertical = Spacing.pageEnd + Spacing.m),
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
                state.apiKeyInput,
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
            Notice("Coach other athletes? Add them by id in Settings → Athletes once you're connected.")
            state.error?.let { ErrorText(it) }
        }
    }
}
