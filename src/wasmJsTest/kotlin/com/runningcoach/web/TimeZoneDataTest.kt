package com.runningcoach.web

import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.offsetAt
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

// The browser reads time zones from the bundled @js-joda/timezone data, not the platform, so each IANA change to
// future timestamps since the previously bundled 2025b release is checked here. Expected offsets follow the IANA NEWS.
class TimeZoneDataTest {
    @BeforeTest
    fun setUp() = initializeTimeZones()

    @Test
    fun bundledDataIsAtLeastTheVerifiedRelease() {
        val version = ZoneRulesProvider.getTzdbData().version
        assertTrue(version >= "2026f", "bundled tzdb $version is older than 2026f")
    }

    // 2026b: British Columbia stays on -07 after the (modelled) 2026-11-01 change.
    @Test
    fun vancouverKeepsPermanentMinusSeven() {
        assertOffset("America/Vancouver", "2026-10-31T12:00:00Z", -7)
        assertOffset("America/Vancouver", "2026-12-15T12:00:00Z", -7)
        assertOffset("America/Vancouver", "2027-07-15T12:00:00Z", -7)
    }

    // 2026c: Alberta stays on -06; 2026d: the Northwest Territories (America/Inuvik) follow.
    @Test
    fun albertaAndNorthwestTerritoriesKeepPermanentMinusSix() {
        for (zone in listOf("America/Edmonton", "America/Inuvik")) {
            assertOffset(zone, "2026-12-15T12:00:00Z", -6)
            assertOffset(zone, "2027-07-15T12:00:00Z", -6)
        }
    }

    // 2026e: Manitoba stays on -05.
    @Test
    fun manitobaKeepsPermanentMinusFive() {
        assertOffset("America/Winnipeg", "2026-12-15T12:00:00Z", -5)
        assertOffset("America/Winnipeg", "2027-07-15T12:00:00Z", -5)
    }

    // 2026c: Morocco moves to permanent +00 on 2026-09-20 at 02:00 local time (+01).
    @Test
    fun moroccoMovesToPermanentUtc() {
        assertOffset("Africa/Casablanca", "2026-09-20T00:59:59Z", 1)
        assertOffset("Africa/Casablanca", "2026-09-20T01:00:00Z", 0)
        assertOffset("Africa/Casablanca", "2027-07-15T12:00:00Z", 0)
    }

    // 2026f: Cuba does not fall back on 2026-11-01 and stays on -04 through 2027-11-07.
    @Test
    fun cubaStaysOnMinusFourThroughNextNovember() {
        assertOffset("America/Havana", "2026-12-15T12:00:00Z", -4)
        assertOffset("America/Havana", "2027-02-15T12:00:00Z", -4)
        assertOffset("America/Havana", "2027-12-15T12:00:00Z", -5)
    }

    // 2026a: Moldova has used EU transition times (01:00 UTC) since 2022.
    @Test
    fun moldovaUsesEuTransitionTimes() {
        assertOffset("Europe/Chisinau", "2026-03-29T00:59:59Z", 2)
        assertOffset("Europe/Chisinau", "2026-03-29T01:00:00Z", 3)
        assertOffset("Europe/Chisinau", "2026-10-25T00:59:59Z", 3)
        assertOffset("Europe/Chisinau", "2026-10-25T01:00:00Z", 2)
    }

    private fun assertOffset(
        zone: String,
        instant: String,
        hours: Int,
    ) {
        assertEquals(
            UtcOffset(hours = hours),
            TimeZone.of(zone).offsetAt(Instant.parse(instant)),
            "$zone at $instant",
        )
    }
}
