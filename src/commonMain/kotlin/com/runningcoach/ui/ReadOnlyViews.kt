package com.runningcoach.ui

internal fun preferredUnits(preference: String?): Units = if (preference == "meters") Units.KILOMETRES else Units.MILES
