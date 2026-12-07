package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.RealignProposal

/**
 * The Realign card (SPEC AC 133, 139–147, 226, 227): [enabled] while the selected athlete's applied plan can be
 * realigned; [open] while the card shows, its [proposal] once computed, while [loading] it; [writing] while a write for
 * the athlete is in flight; [replace] what Apply replaces, read as the card opened, which the card shows and Apply writes
 * with, and [replaced] what the write [result] was sent to replace; [result] the last write and [error] the last
 * failure. [chart] is what the card draws of the proposal ([realignChart]).
 */
data class RealignState(
    val enabled: Boolean = false,
    val open: Boolean = false,
    val proposal: RealignProposal? = null,
    val loading: Boolean = false,
    val writing: Boolean = false,
    val replace: ReplaceRead? = null,
    val result: CreateResult? = null,
    val error: String? = null,
    val chart: RealignChart? = null,
    val replaced: ReplaceInfo? = null,
)
