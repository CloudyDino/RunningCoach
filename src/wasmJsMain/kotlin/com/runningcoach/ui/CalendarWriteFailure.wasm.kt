package com.runningcoach.ui

import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.data.BrowserPendingWriteException

internal actual fun calendarWriteFailure(error: Throwable): String? = PENDING_CALENDAR_EDIT.takeIf { error is BrowserPendingWriteException }
