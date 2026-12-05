package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.CalendarEvent

/**
 * The one way a plan record's moved-event map is read against an athlete's calendar (move SPEC AC 101, 129–134, 155): by
 * the move, the replace that deletes a plan's workouts, the analysis, the calendar and the dashboard alike.
 */
internal object MovedEvents {
    /**
     * [record]'s moved events among [events], [athleteId]'s own event read: event id to workout id. Only a record kept for
     * owner [ownerId]'s folder maps anything, and only an event with no plan link of its own: one naming no folder, or the
     * record's own folder with no workout. An event linked to another folder is that folder's, and one linked to a
     * workout is that workout's, so a stale or edited map never moves, pairs, counts or deletes it.
     */
    fun of(
        record: PlanRecord?,
        ownerId: String,
        athleteId: String,
        events: Collection<CalendarEvent>,
    ): Map<Long, Long> {
        val own = record?.takeIf { it.ownerId == ownerId } ?: return emptyMap()
        val unlinked =
            events.filter { it.planFolderId == null || (it.planFolderId == own.folderId && it.planWorkoutId == null) }
        return own.movedEventsOf(athleteId, unlinked.map { it.id })
    }
}
