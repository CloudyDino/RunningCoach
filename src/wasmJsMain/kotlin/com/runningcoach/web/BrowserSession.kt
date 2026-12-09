package com.runningcoach.web

import com.runningcoach.app.AppSession
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.PreferencesServices
import com.runningcoach.app.SessionPolicy
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.DistanceUnit
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Instant

/** How the browser's session differs: edits need the athlete's own zone, and loose calendar edits need recovery. */
internal val BrowserSessionPolicy =
    SessionPolicy(
        athleteZoneRequired = true,
        ownerScopedFolders = false,
        looseCalendarWorkoutEdits = true,
        looseCalendarWorkoutRecoveryRequired = true,
    )

/** The browser's preferences database for [ownerId]: its record, write journal and reservations. */
internal fun browserDatabase(ownerId: String): String = "runningcoach.preferences.$ownerId"

/**
 * A connected browser session: [reads] of the selected athlete, the durable preferences in [store], and the one write
 * gate every browser write of the session runs under ([writes]), so a key replace or a log out is refused while a write
 * runs, as on the desktop, and none starts while either is under way. [openBrowserSession] gives a signed-in account its
 * own gate.
 */
internal class BrowserSession(
    client: IntervalsClient,
    reads: AthleteReads,
    val store: BrowserPreferencesStore,
    now: () -> Instant = { Clock.System.now() },
    writes: BrowserWriteCoordinator = BrowserWriteCoordinator(reads.ownerId),
    displayUnit: DistanceUnit? = DistanceUnit.MI,
) : AppSession(
        client,
        reads,
        writes,
        object : PreferencesServices {
            override val preferences = BrowserPreferencesAccess(store, reads.ownerId)
        },
        now,
        { TimeZone.currentSystemDefault() },
        BrowserSessionPolicy,
        displayUnit = displayUnit,
    )

/** The session a browser sign-in opens on [client]: this device's clock and zone, the owner's database and its own gate. */
internal fun openBrowserSession(
    client: IntervalsClient,
    ownerId: String,
    athleteIds: List<String>,
): BrowserSession =
    BrowserSession(
        client,
        AthleteReads(client, ownerId, athleteIds, { Clock.System.now() }, { TimeZone.currentSystemDefault() }),
        BrowserPreferencesStore(browserDatabase(ownerId)),
        writes = BrowserWriteCoordinator(ownerId),
        // Until the app knows the owner's units, or those chosen here (AppSession.showDistancesIn).
        displayUnit = null,
    )
