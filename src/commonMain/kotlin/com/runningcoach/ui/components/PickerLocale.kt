package com.runningcoach.ui.components

import androidx.compose.material3.CalendarLocale

/** The date picker's locale: one whose weeks start on Monday, as training weeks do, whatever the system's locale. */
internal expect fun mondayFirstLocale(): CalendarLocale
