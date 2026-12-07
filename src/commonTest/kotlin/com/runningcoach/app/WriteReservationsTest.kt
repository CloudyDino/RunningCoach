package com.runningcoach.app

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WriteReservationsTest {
    @Test
    fun folderPlanWorkoutAndLinkedEventOverlapOnlyWithinTheirSharedScope() {
        val folder = WriteReservations.libraryFolder("owner", 7)
        val plan = WriteReservations.plan("owner", 7)
        val workout = WriteReservations.libraryWorkout("owner", 7, 42)
        val otherWorkout = WriteReservations.libraryWorkout("owner", 7, 43)
        val event = WriteReservations.linkedCalendarEvent("runner", 99, "owner", 7, 42)
        val otherEvent = WriteReservations.linkedCalendarEvent("runner", 100, "owner", 7, 43)
        val otherFolder = WriteReservations.libraryFolder("owner", 8)
        val otherOwner = WriteReservations.libraryFolder("other", 7)

        listOf(folder to workout, plan to workout, folder to event, plan to event, workout to event).forEach {
            assertOverlap(it.first, it.second)
        }
        listOf(
            workout to otherWorkout,
            workout to otherEvent,
            event to otherEvent,
            plan to otherFolder,
            plan to otherOwner,
        ).forEach { assertSeparate(it.first, it.second) }
        assertOverlap(WriteReservations.calendarEvent("runner", 99), event)
        assertSeparate(WriteReservations.calendarEvent("other", 99), event)
    }

    @Test
    fun availabilityRangesAndOtherTargetsHaveScopedOverlap() {
        val first = LocalDate(2027, 1, 1)
        val last = LocalDate(2027, 1, 3)
        val span = WriteReservations.availabilitySpan("runner", first, last)
        assertOverlap(span, WriteReservations.availabilitySpan("runner", last, LocalDate(2027, 1, 5)))
        assertSeparate(span, WriteReservations.availabilitySpan("runner", LocalDate(2027, 1, 4), LocalDate(2027, 1, 5)))
        assertSeparate(span, WriteReservations.availabilitySpan("other", first, last))
        val intent = WriteReservations.eventIntent("runner", "create")
        assertOverlap(intent, WriteReservations.eventIntent("runner", "create"))
        assertSeparate(intent, WriteReservations.eventIntent("runner", "other"))
        assertSeparate(intent, WriteReservations.eventIntent("other", "create"))
        val threshold = WriteReservations.threshold("runner", 12)
        assertOverlap(threshold, WriteReservations.threshold("runner", 12))
        assertSeparate(threshold, WriteReservations.threshold("runner", 13))
        assertSeparate(threshold, WriteReservations.threshold("other", 12))
        assertOverlap("*", threshold)
        assertSeparate("preferences:plan:7", "preferences:plan:8")
    }

    private fun assertOverlap(
        first: String,
        second: String,
    ) {
        assertTrue(WriteReservations.conflicts(first, second))
        assertTrue(WriteReservations.conflicts(second, first))
    }

    private fun assertSeparate(
        first: String,
        second: String,
    ) {
        assertFalse(WriteReservations.conflicts(first, second))
        assertFalse(WriteReservations.conflicts(second, first))
    }
}
