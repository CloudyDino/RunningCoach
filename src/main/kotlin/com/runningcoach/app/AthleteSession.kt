package com.runningcoach.app

import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.DistanceUnit
import kotlinx.datetime.toKotlinTimeZone
import java.io.Closeable
import kotlin.time.toKotlinInstant

/**
 * The desktop's [AppSession]: [services]' clock, preferences file and log, folders listed without an owner taken as
 * the owner's ([SessionPolicy.ownerScopedFolders]), and calendar workout edits as [AppServices.calendarWorkoutEdits]
 * says. [athleteIds] is the owner followed by every coached athlete, none repeated (AC 76).
 */
class AthleteSession(
    client: IntervalsClient,
    ownerId: String,
    athleteIds: List<String>,
    val services: AppServices,
    /** The gate every intervals.icu write sequence runs under. */
    writes: WriteAccess = WriteCoordinator(),
    /** The unit distances are shown in; null until the app knows it ([AppSession.showDistancesIn]). */
    displayUnit: DistanceUnit? = DistanceUnit.MI,
    athleteName: (String) -> String = { it },
) : AppSession(
        client,
        AthleteReads(
            client,
            ownerId,
            athleteIds,
            { services.clock.instant().toKotlinInstant() },
            { services.clock.zone.toKotlinTimeZone() },
        ),
        writes,
        services,
        { services.clock.instant().toKotlinInstant() },
        { services.clock.zone.toKotlinTimeZone() },
        SessionPolicy(ownerScopedFolders = true, looseCalendarWorkoutEdits = services.calendarWorkoutEdits),
        services.logger,
        athleteName,
        displayUnit,
    ),
    Closeable {
    companion object {
        /** The session's athlete list: [ownerId] then [coachedIds], none repeated (AC 76). */
        fun athleteIds(
            ownerId: String,
            coachedIds: List<String>,
        ): List<String> = AthleteSelection.athleteIds(ownerId, coachedIds)
    }
}
