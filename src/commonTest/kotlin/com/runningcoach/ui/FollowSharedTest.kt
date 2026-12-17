package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.CreateResult
import com.runningcoach.domain.VerificationReport
import kotlin.test.Test
import kotlin.test.assertEquals

class FollowSharedTest {
    @Test
    fun aPlanRecoveryResultEmitsOneSharedRecoveryEvent() {
        val events = AppEvents()
        var recoveries = 0
        events.subscribe { if (it == AppEvent.RecoverySettled) recoveries++ }

        events.planRecoveryResult(null)
        events.planRecoveryResult(
            CreateResult.Success(
                7,
                emptyList(),
                applied = false,
                report = VerificationReport(emptyList()),
                folderName = "A plan",
            ),
        )

        assertEquals(1, recoveries)
    }

    @Test
    fun eachChangeIsFollowedAsTheDesktopFollowsIt() {
        val events = AppEvents()
        val seen = mutableListOf<String>()
        events.followShared(
            { athleteId, folderId -> seen += "follow $athleteId $folderId" },
            { seen += "stale" },
            { seen += "builder" },
            { seen += "away" },
            { seen += "calendar" },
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
                "calendar",
                "reload true",
                "follow a 7",
                "calendar",
                "reload false",
                "stale",
                "calendar",
                "reload false",
                "stale",
                "builder",
                "away",
                "calendar",
                "reload true",
                "stale",
                "builder",
                "reload true",
                "stale",
                "reload true",
                "builder",
                "calendar",
                "reload true",
                "stale",
                "calendar",
                "reload false",
                "stale",
                "builder",
                "calendar",
                "reload true",
            ),
            seen,
        )
    }
}
