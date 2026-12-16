package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import kotlin.test.Test
import kotlin.test.assertEquals

class FollowSharedTest {
    @Test
    fun eachChangeIsFollowedAsTheDesktopFollowsIt() {
        val events = AppEvents()
        val seen = mutableListOf<String>()
        events.followShared(
            { athleteId, folderId -> seen += "follow $athleteId $folderId" },
            { seen += "stale" },
            { seen += "builder" },
            { seen += "away" },
        ) { stale ->
            seen += "reload $stale"
        }

        // A plan written but not applied leaves the plan Suggestions follows as it was (5.1 #4).
        events.emit(AppEvent.PlanWritten)
        events.emit(AppEvent.PlanApplied("a", 7))
        events.emit(AppEvent.RealignChanged)
        events.emit(AppEvent.TimeOffChanged)
        events.emit(AppEvent.SpansChanged)
        events.emit(AppEvent.CalendarEdited)
        // An Away revision accepted on Suggestions applies a plan the builder reads again.
        events.emit(AppEvent.SuggestionWritten)
        // A Realign change marks the analysis out of date whatever tab is shown; the page reads itself again.
        events.emit(AppEvent.RealignChanged)
        events.emit(AppEvent.RecoverySettled)

        assertEquals(
            listOf(
                "stale",
                "reload true",
                "follow a 7",
                "reload false",
                "stale",
                "reload false",
                "stale",
                "builder",
                "away",
                "reload true",
                "stale",
                "builder",
                "reload true",
                "stale",
                "reload true",
                "builder",
                "reload true",
                "stale",
                "reload false",
                "stale",
                "builder",
                "away",
                "reload true",
            ),
            seen,
        )
    }
}
