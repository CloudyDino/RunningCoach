package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.Availability
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AwayPeriodsHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(PlanFixtures.TODAY.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val file by lazy { dir.resolve("preferences.json") }
    private val store by lazy { PreferencesStore(file) }

    private val trip = AwayPeriodRecord("2027-03-10", "2027-03-12", "UNAVAILABLE", note = "Trip")
    private val course = AwayPeriodRecord("2027-04-05", "2027-04-09", "LIMITED", maxMinutes = 30)

    private fun mar(day: Int) = LocalDate.of(2027, 3, day)

    /** A holder for the owner, with [periods] stored for each athlete and [onChanged], loaded on the test scheduler. */
    private suspend fun TestScope.holder(
        periods: Map<String, List<AwayPeriodRecord>> = emptyMap(),
        onChanged: () -> Unit = {},
    ): Pair<AthleteSession, AwayPeriodsHolder> {
        if (periods.isNotEmpty()) store.save(AppPreferences(athletes = periods.mapValues { AthleteSettings(awayPeriods = it.value) }))
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        val holder = testAwayPeriodsHolder(session, backgroundScope, onChanged)
        testScheduler.runCurrent()
        holder.load().join()
        return session to holder
    }

    /** [athleteId]'s stored away periods, without the stable ids the store gives them (see the stable-id test). */
    private fun stored(athleteId: String) = storedWithIds(athleteId).map { it.copy(id = null) }

    private fun storedWithIds(athleteId: String) =
        store
            .load()
            .athletes[athleteId]
            ?.awayPeriods
            .orEmpty()

    @Test
    fun `every period keeps its stored id through edits and other periods' adds and deletes, and an added one gets a new id`() =
        runTest {
            val (session, holder) = holder(mapOf(OWNER to listOf(trip, course)))
            val (tripId, courseId) = storedWithIds(OWNER).map { assertNotNull(it.id) }

            fun spanIds() =
                holder.state.value.rows
                    .associate { it.span.note to it.span.eventId }
            val courseSpanId =
                holder.state.value.rows
                    .single { it.index == 1 }
                    .span.eventId

            holder.startAdd()
            holder.fill(mar(20), mar(20), note = "Added")
            holder.save().join()
            val addedId = assertNotNull(storedWithIds(OWNER)[2].id)
            assertEquals(3, setOf(tripId, courseId, addedId).size)

            holder.startEdit(
                holder.state.value.rows
                    .single { it.index == 1 },
            )
            holder.setMaxMinutes("40")
            holder.save().join()
            assertEquals(listOf(tripId, courseId, addedId), storedWithIds(OWNER).map { it.id })

            val before = spanIds()
            holder
                .delete(
                    holder.state.value.rows
                        .single { it.index == 0 },
                ).join()
            assertEquals(listOf(courseId, addedId), storedWithIds(OWNER).map { it.id })
            assertEquals(before - "Trip", spanIds())
            assertEquals(
                courseSpanId,
                holder.state.value.rows
                    .single { it.index == 0 }
                    .span.eventId,
            )
            session.close()
        }

    /** [athleteId]'s stored away periods as the file holds them. */
    private fun storedJson(athleteId: String): List<JsonElement> =
        Json
            .parseToJsonElement(file.readText())
            .jsonObject
            .getValue("athletes")
            .jsonObject
            .getValue(athleteId)
            .jsonObject
            .getValue("awayPeriods")
            .jsonArray

    private fun AwayPeriodsHolder.fill(
        first: LocalDate,
        last: LocalDate,
        availability: Availability = Availability.UNAVAILABLE,
        minutes: String = "",
        note: String = "",
    ) {
        setFirst(first.toKotlinLocalDate())
        setLast(last.toKotlinLocalDate())
        setAvailability(availability)
        setMaxMinutes(minutes)
        setNote(note)
    }

    @Test
    fun `adding a period stores its five values in the selected athlete's settings only (AC 1)`() =
        runTest {
            val (session, holder) = holder(mapOf(COACHED to listOf(trip)))
            val coachedBefore = storedJson(COACHED)

            holder.startAdd()
            holder.fill(mar(15), mar(18), Availability.LIMITED, "45", "Work trip")
            holder.save().join()

            assertEquals(listOf(AwayPeriodRecord("2027-03-15", "2027-03-18", "LIMITED", 45, "Work trip")), stored(OWNER))
            assertEquals(coachedBefore, storedJson(COACHED))
            assertNull(holder.state.value.draft)
            assertEquals(
                listOf("Limited · ≤ 45 min"),
                holder.state.value.rows
                    .map { it.label },
            )
            session.close()
        }

    @Test
    fun `editing a period replaces it in place and leaves the others byte-identical (AC 2)`() =
        runTest {
            val (session, holder) = holder(mapOf(OWNER to listOf(course, trip)))
            val tripBefore = storedJson(OWNER)[1]

            holder.startEdit(
                holder.state.value.rows
                    .single { it.index == 0 },
            )
            // The form opens on the stored period as it was entered.
            assertEquals(
                AwayPeriodDraft(
                    0,
                    LocalDate.of(2027, 4, 5).toKotlinLocalDate(),
                    LocalDate.of(2027, 4, 9).toKotlinLocalDate(),
                    Availability.LIMITED,
                    "30",
                ),
                holder.state.value.draft,
            )
            holder.fill(mar(20), mar(22), Availability.NORMAL, note = "Moved")
            holder.save().join()

            assertEquals(listOf(AwayPeriodRecord("2027-03-20", "2027-03-22", "NORMAL", note = "Moved"), trip), stored(OWNER))
            assertEquals(tripBefore, storedJson(OWNER)[1])
            session.close()
        }

    @Test
    fun `editing or deleting one of two identical periods touches only that one`() =
        runTest {
            val (session, holder) = holder(mapOf(OWNER to listOf(trip, trip)))

            holder.startEdit(
                holder.state.value.rows
                    .single { it.index == 1 },
            )
            holder.setNote("Second")
            holder.save().join()
            assertEquals(listOf(trip, trip.copy(note = "Second")), stored(OWNER))

            holder
                .delete(
                    holder.state.value.rows
                        .single { it.index == 0 },
                ).join()
            assertEquals(listOf(trip.copy(note = "Second")), stored(OWNER))
            session.close()
        }

    @Test
    fun `deleting removes exactly that period, and deleting the only one leaves none (AC 3)`() =
        runTest {
            val (session, holder) = holder(mapOf(OWNER to listOf(trip, course)))

            holder
                .delete(
                    holder.state.value.rows
                        .single { it.index == 0 },
                ).join()
            assertEquals(listOf(course), stored(OWNER))

            holder
                .delete(
                    holder.state.value.rows
                        .single(),
                ).join()
            assertEquals(emptyList(), stored(OWNER))
            assertEquals(emptyList(), holder.state.value.rows)
            session.close()
        }

    @Test
    fun `a last day before the first is a dates error and writes nothing (AC 4)`() =
        runTest {
            val (session, holder) = holder()

            holder.startAdd()
            holder.fill(mar(12), mar(10))
            holder.save().join()

            assertEquals(AwayPeriodsHolder.DATES_ORDER_MESSAGE, holder.state.value.fieldErrors[AwayPeriodsHolder.FIELD_DATES])
            assertNotNull(holder.state.value.draft)
            assertTrue(Files.notExists(file))
            // A one-day period is valid.
            holder.setLast(mar(12).toKotlinLocalDate())
            holder.save().join()
            assertEquals(listOf(AwayPeriodRecord("2027-03-12", "2027-03-12")), stored(OWNER))
            session.close()
        }

    @Test
    fun `saving without both dates is a dates error and writes nothing, and cancel closes the form and clears it (AC 4)`() =
        runTest {
            val (session, holder) = holder()

            holder.startAdd()
            holder.save().join()
            assertEquals(AwayPeriodsHolder.DATES_MISSING_MESSAGE, holder.state.value.fieldErrors[AwayPeriodsHolder.FIELD_DATES])
            holder.setFirst(mar(10).toKotlinLocalDate())
            holder.save().join()
            assertEquals(AwayPeriodsHolder.DATES_MISSING_MESSAGE, holder.state.value.fieldErrors[AwayPeriodsHolder.FIELD_DATES])
            assertTrue(Files.notExists(file))

            holder.cancel()

            assertNull(holder.state.value.draft)
            assertTrue(
                holder.state.value.fieldErrors
                    .isEmpty(),
            )
            assertTrue(Files.notExists(file))
            session.close()
        }

    @Test
    fun `a new period starts Unavailable, Limited minutes must be blank or 1 to 600, and a blank note is none (AC 5)`() =
        runTest {
            val (session, holder) = holder()

            holder.startAdd()
            assertEquals(
                Availability.UNAVAILABLE,
                holder.state.value.draft
                    ?.availability,
            )
            // The max minutes field applies only while the period is Limited.
            assertEquals(
                mapOf(Availability.UNAVAILABLE to false, Availability.LIMITED to true, Availability.NORMAL to false),
                Availability.entries.associateWith { a ->
                    holder.setAvailability(a)
                    assertNotNull(holder.state.value.draft).maxMinutesEnabled
                },
            )
            for (bad in listOf("0", "601", "abc", "4.5")) {
                holder.fill(mar(10), mar(12), Availability.LIMITED, bad)
                holder.save().join()

                assertEquals(
                    AwayPeriodsHolder.MAX_MINUTES_MESSAGE,
                    holder.state.value.fieldErrors[AwayPeriodsHolder.FIELD_MAX_MINUTES],
                    bad,
                )
                assertTrue(Files.notExists(file), bad)
            }
            // Minutes typed while Unavailable are never read or stored; a whitespace note is no note.
            holder.fill(mar(10), mar(12), Availability.UNAVAILABLE, "abc", "   ")
            holder.save().join()
            assertEquals(listOf(AwayPeriodRecord("2027-03-10", "2027-03-12", "UNAVAILABLE")), stored(OWNER))

            holder.startAdd()
            holder.fill(mar(20), mar(20), Availability.LIMITED, "")
            holder.save().join()
            holder.startAdd()
            holder.fill(mar(21), mar(21), Availability.LIMITED, "600")
            holder.save().join()
            assertEquals(listOf(null, null, 600), stored(OWNER).map { it.maxMinutes })
            session.close()
        }

    @Test
    fun `rows are sorted by first then last day with their dates, labels and notes, and follow the selected athlete (AC 6)`() =
        runTest {
            val sameStart = AwayPeriodRecord("2027-03-10", "2027-03-11", "NORMAL")
            val (session, holder) =
                holder(mapOf(OWNER to listOf(course, trip, sameStart, course.copy(maxMinutes = null)), COACHED to listOf(trip)))

            val rows = holder.state.value.rows

            assertEquals(
                listOf(
                    Triple("Wed 10 Mar 2027 – Thu 11 Mar 2027", "Available", null),
                    Triple("Wed 10 Mar 2027 – Fri 12 Mar 2027", "Unavailable", "Trip"),
                    Triple("Mon 5 Apr 2027 – Fri 9 Apr 2027", "Limited · ≤ 30 min", null),
                    Triple("Mon 5 Apr 2027 – Fri 9 Apr 2027", "Limited", null),
                ),
                rows.map { Triple(it.dates, it.label, it.span.note) },
            )
            assertEquals(listOf(2, 1, 0, 3), rows.map { it.index })

            holder.startAdd()
            session.select(COACHED)
            testScheduler.runCurrent()
            testScheduler.advanceUntilIdle()
            assertEquals(
                listOf("Wed 10 Mar 2027 – Fri 12 Mar 2027" to "Trip"),
                holder.state.value.rows
                    .map { it.dates to it.span.note },
            )
            assertNull(holder.state.value.draft)
            session.close()
        }

    @Test
    fun `each stored save or delete tells the other consumers, and nothing that writes nothing does`() =
        runTest {
            var changes = 0
            val (session, holder) = holder(onChanged = { changes++ })

            holder.startAdd()
            holder.fill(mar(12), mar(10))
            holder.save().join()
            holder.cancel()
            assertEquals(0, changes)

            holder.startAdd()
            holder.fill(mar(10), mar(12))
            holder.save().join()
            assertEquals(1, changes)
            holder
                .delete(
                    holder.state.value.rows
                        .single(),
                ).join()
            assertEquals(2, changes)
            // A write that fails changes nothing the others read.
            Files.delete(file)
            Files.createDirectories(file)
            holder.startAdd()
            holder.fill(mar(10), mar(12))
            holder.save().join()
            assertEquals(2, changes)
            session.close()
        }

    @Test
    fun `a failed write shows why and keeps the form open`() =
        runTest {
            val (session, holder) = holder()
            // A directory where the preferences file should be can be neither read nor replaced.
            Files.createDirectories(file)

            holder.startAdd()
            holder.fill(mar(10), mar(12), note = "Trip")
            holder.save().join()

            assertNotNull(holder.state.value.error)
            assertEquals(
                "Trip",
                holder.state.value.draft
                    ?.note,
            )
            session.close()
        }

    private companion object {
        const val OWNER = "i900031"
        const val COACHED = "i900032"
    }
}
