package com.runningcoach.ui

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isSelected

/** A day's date control that a drag across days has marked, as assistive technology is told (availability SPEC AC 3). */
internal val markedDay: SemanticsMatcher = isSelected() and hasContentDescription(MARK_TIME_OFF, substring = true)
