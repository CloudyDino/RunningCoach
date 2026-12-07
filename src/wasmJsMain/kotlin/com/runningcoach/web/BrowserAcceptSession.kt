package com.runningcoach.web

import com.runningcoach.app.AcceptSession
import com.runningcoach.app.CalendarEditSession

internal class BrowserAcceptSession(
    session: BrowserCalendarSession,
) : AcceptSession,
    CalendarEditSession by session {
    override fun acceptLog(message: String) = Unit
}
