package com.runningcoach.ui.components

import androidx.compose.material3.CalendarLocale
import androidx.compose.material3.DatePickerFormatter
import androidx.compose.material3.ExperimentalMaterial3Api

/** The date picker's locale: one whose weeks start on Monday, as training weeks do, whatever the system's locale. */
internal expect fun mondayFirstLocale(): CalendarLocale

/** The date picker's headline and month labels for its UTC-midnight dates, as each platform's picker needs them. */
@OptIn(ExperimentalMaterial3Api::class)
internal expect fun pickerFormatter(): DatePickerFormatter
