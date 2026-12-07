package com.runningcoach.ui.theme

import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween

/** The app's motions, each ease-out: short, and the calendar's swap. */
object Motion {
    /** How long a hover tint or a turning chevron takes. */
    const val SHORT_MS = 150

    /** How long a lifted workout chip takes to fly to its place on the calendar: a swap's two, or a moved one to its new day. */
    const val SWAP_MS = 280

    /** A [SHORT_MS] ease-out animation. */
    fun <T> short(): TweenSpec<T> = tween(SHORT_MS, easing = EaseOut)

    /** A [SWAP_MS] ease-out animation. */
    fun <T> swap(): TweenSpec<T> = tween(SWAP_MS, easing = EaseOut)
}
