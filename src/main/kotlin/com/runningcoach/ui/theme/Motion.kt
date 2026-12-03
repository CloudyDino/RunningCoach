package com.runningcoach.ui.theme

import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween

/** The app's one motion: short and ease-out. */
object Motion {
    /** How long a hover tint or a turning chevron takes. */
    const val SHORT_MS = 150

    /** A [SHORT_MS] ease-out animation. */
    fun <T> short(): TweenSpec<T> = tween(SHORT_MS, easing = EaseOut)
}
