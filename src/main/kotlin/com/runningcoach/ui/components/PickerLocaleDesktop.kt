package com.runningcoach.ui.components

import androidx.compose.material3.CalendarLocale
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerFormatter
import androidx.compose.material3.ExperimentalMaterial3Api
import java.util.Locale

internal actual fun mondayFirstLocale(): CalendarLocale = Locale.UK

@OptIn(ExperimentalMaterial3Api::class)
internal actual fun pickerFormatter(): DatePickerFormatter = DatePickerDefaults.dateFormatter()
