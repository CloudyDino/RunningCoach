package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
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
import com.runningcoach.ui.components.topGlow
import com.runningcoach.ui.components.watchPointerKind
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget

/** The width of the connect form's content. */
private val FormWidth = 440.dp
private val FormButtonHeight = 42.dp

/**
 * The connect form: OAuth sign-in, or a masked API key and own athlete id. Coached athletes are added in Settings once
 * connected. [brand] heads it; [keyHelp] says where the key is kept and [connectingHelp] what to do while OAuth sign-in
 * waits. Where the platform offers it, an opt-in "remember" choice follows the key; it covers OAuth sign-in too.
 * [footer] ends the form, inside its scroll ([SignInFrame] puts its links there on a phone).
 */
@Composable
fun ConnectScreen(
    holder: SignInHolder<*>,
    brand: @Composable () -> Unit,
    keyHelp: String,
    connectingHelp: String,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val state by holder.state.collectAsState()
    Box(Modifier.fillMaxSize().topGlow().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(horizontal = Spacing.pane, vertical = Spacing.pageEnd + Spacing.m).widthIn(max = FormWidth).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxl),
        ) {
            brand()
            Text("Connect intervals.icu", style = MaterialTheme.typography.headlineMedium)
            Muted(
                "RunningCoach reads your runs, wellness and calendar, and writes plans back to your intervals.icu account.",
                small = false,
            )
            AppButton(
                if (state.saving || state.oauthConnecting) "Connecting…" else "Sign in with intervals.icu",
                { holder.signInOAuth() },
                Modifier.fillMaxWidth().height(FormButtonHeight),
                kind = ButtonKind.PRIMARY,
                busy = state.saving || state.oauthConnecting,
            )
            if (state.oauthConnecting) {
                Muted(connectingHelp)
                AppButton("Cancel sign-in", holder::cancelOAuth, kind = ButtonKind.GHOST)
            }
            Muted("Or connect with an API key:", small = false)
            Field(
                "API key",
                state.apiKeyInput.value,
                holder::onApiKey,
                secret = true,
                help = keyHelp,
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
                Modifier.fillMaxWidth().height(FormButtonHeight),
                kind = ButtonKind.PRIMARY,
                busy = state.saving,
            )
            if (holder.offersRemember) {
                RememberChoice(state.rememberCredentials, enabled = !state.saving && !state.oauthConnecting) {
                    holder.setRememberCredentials(it)
                }
            }
            Notice(
                buildAnnotatedString {
                    append("Coach other athletes? Add them by id in ")
                    withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append("Settings → Athletes") }
                    append(" once you're connected.")
                },
            )
            state.error?.let { ErrorText(it) }
            footer?.invoke(this)
        }
    }
}

/** A link a sign-in page offers beside its form, such as Privacy: its [label] and what it opens. */
data class SignInLink(
    val label: String,
    val onClick: () -> Unit,
)

/**
 * The sign-in page on every platform, around [form] (a [ConnectScreen], given the footer to end with), clear of the
 * window's safe area and the on-screen keyboard. At desktop sizes [note] and [links] are pinned under the form; in a phone
 * frame ([WindowClass.compact]) nothing is pinned, so nothing covers Connect (S1, S2): they end the form's own scroll,
 * small, as its footer.
 */
@Composable
fun SignInFrame(
    note: String?,
    links: List<SignInLink>,
    form: @Composable (footer: (@Composable ColumnScope.() -> Unit)?) -> Unit,
) {
    val insets = LocalScreenInsets.current
    val extras = note != null || links.isNotEmpty()
    Column(
        Modifier
            .fillMaxSize()
            .watchPointerKind()
            .padding(start = insets.start, top = insets.top, end = insets.end, bottom = maxOf(insets.bottom, insets.keyboard)),
    ) {
        if (windowClass.compact) {
            Box(Modifier.weight(1f)) {
                form(
                    if (extras) {
                        {
                            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                                note?.let { Muted(it) }
                                SignInLinks(links, Modifier)
                            }
                        }
                    } else {
                        null
                    },
                )
            }
            return@Column
        }
        Box(Modifier.weight(1f)) { form(null) }
        note?.let { Muted(it, Modifier.padding(horizontal = Spacing.l)) }
        if (links.isNotEmpty()) SignInLinks(links, Modifier.fillMaxWidth().padding(Spacing.xs))
    }
}

@Composable
private fun SignInLinks(
    links: List<SignInLink>,
    modifier: Modifier,
) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        links.forEach { AppButton(it.label, it.onClick, kind = ButtonKind.GHOST) }
    }
}

/** Off by default: credentials then last only until the tab closes. */
@Composable
internal fun RememberChoice(
    remember: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (windowClass.compact) Modifier.heightIn(min = TouchTarget.min) else Modifier)
            .toggleable(remember, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Checkbox(
            checked = remember,
            onCheckedChange = null,
            enabled = enabled,
            colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
        )
        Text("Remember me on this device", style = MaterialTheme.typography.bodyMedium)
    }
}
