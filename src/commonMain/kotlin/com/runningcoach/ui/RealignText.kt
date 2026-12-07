package com.runningcoach.ui

/**
 * What the Realign card does, under its title (SPEC §4), in one line (QA-26): a Race plan's [raceKept] keeps its race;
 * the options of a Base or Maintenance plan say the rest.
 */
internal fun realignText(raceKept: Boolean): String =
    "Rebuilds the plan from its next day to fit your current fitness" +
        if (raceKept) ", keeping its race and rebuilding its taper." else "."
