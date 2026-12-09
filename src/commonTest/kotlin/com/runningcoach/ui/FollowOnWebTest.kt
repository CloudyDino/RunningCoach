package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import kotlin.test.Test
import kotlin.test.assertEquals

class FollowOnWebTest {
    @Test
    fun eachChangeIsFollowedAsTheDesktopFollowsIt() {
        val events = AppEvents()
        val seen = mutableListOf<String>()
        events.followOnWeb({ seen += "follow $it" }, { seen += "analyse" }, { seen += "builder" }) { stale -> seen += "reload $stale" }

        // A plan written but not applied leaves the plan Suggestions follows as it was (5.1 #4).
        events.emit(AppEvent.PlanWritten)
        events.emit(AppEvent.PlanApplied("a", 7))
        events.emit(AppEvent.RealignChanged)
        events.emit(AppEvent.TimeOffChanged)
        events.emit(AppEvent.SpansChanged)
        events.emit(AppEvent.CalendarEdited)

        assertEquals(
            listOf(
                "reload true",
                "follow a",
                "reload false",
                "analyse",
                "reload false",
                "builder",
                "reload true",
                "builder",
                "reload true",
                "reload true",
            ),
            seen,
        )
    }
}
