package com.runningcoach.ui

/** The VDOT qualifier for paces set from an easy-running estimate or projected future training. */
internal fun fitnessVdotQualifier(
    projected: Boolean,
    estimated: Boolean,
): String? =
    when {
        projected -> "projected"
        estimated -> "estimated"
        else -> null
    }
