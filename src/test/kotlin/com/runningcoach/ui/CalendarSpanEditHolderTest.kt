package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import com.runningcoach.ui.MoveCalendar.Companion.COACHED
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calendar holder's span editor (availability SPEC AC 1–18, 26–33, 38–41, 44, 48–49, 53; SPEC-2, 3) on
 * [MoveCalendar], whose today is Wed 3 Mar 2027: a click or drag on empty day space, the editor's values and checks, a
 * save, an edit and a deletion of a span event, every write through [AvailabilityService].
 */
class CalendarSpanEditHolderTest {
    @TempDir
    lateinit var dir: Path

    private val calendar by lazy { MoveCalendar(dir) }

    private lateinit var session: AthleteSession

    /** How many times the holder said a span write may have changed the calendar. */
    private var changed = 0

    private fun mar(day: Int): LocalDate = LocalDate.of(2027, 3, day)

    private suspend fun TestScope.loaded(): CalendarHolder {
        session = calendar.session(COACHED)
        val holder = testCalendarHolder(session, backgroundScope, onSpansChanged = { changed++ })
        holder.refresh().join()
        return holder
    }

    private fun CalendarHolder.editor(): SpanEditor = assertNotNull(spans.state.value.editor)

    private fun CalendarState.spans(): List<SpanEntry> = weeks.flatMap { w -> w.days.flatMap { it.spans } }

    /** A span event of [category] on [first] through [last] on the athlete's calendar, as intervals.icu holds one made there. */
    private fun given(
        id: Long,
        category: String,
        first: LocalDate,
        last: LocalDate,
        name: String,
        availability: String = "UNAVAILABLE",
        cap: Int? = null,
        sports: List<String>? = null,
    ) {
        calendar.events +=
            MoveCalendar.Event(
                id,
                category,
                "${first}T00:00:00",
                name,
                null,
                null,
                null,
                "${last.plusDays(1)}T00:00:00",
                availability,
                cap,
                sports,
            )
    }

    /** [id]'s span on the grid. */
    private fun CalendarHolder.span(id: Long): CalendarSpan =
        state.value
            .spans()
            .first { it.span.eventId == id }
            .span

    private fun posts() = calendar.server.writes().filter { it.method == "POST" }

    private fun lastWrite() =
        Json
            .parseToJsonElement(
                calendar.server
                    .writes()
                    .last()
                    .body,
            ).jsonObject

    @Test
    fun `AC 1, 6 and 10 a click on any day opens a new entry on it, Holiday after today and Sick otherwise`() =
        runTest {
            val holder = loaded()

            holder.clickDay(mar(10).toKotlinLocalDate())
            assertEquals(
                listOf(SpanKind.HOLIDAY, mar(10).toKotlinLocalDate(), mar(10).toKotlinLocalDate(), Availability.UNAVAILABLE, "", "", null),
                holder.editor().let { listOf(it.kind, it.first, it.last, it.availability, it.minutes, it.note, it.shown) },
            )
            // A past day, today and a trailing day of April on March's grid.
            for ((day, kind) in listOf(mar(2) to SpanKind.SICK, mar(3) to SpanKind.SICK, LocalDate.of(2027, 4, 2) to SpanKind.HOLIDAY)) {
                holder.clickDay(day.toKotlinLocalDate())
                assertEquals(
                    Triple(kind, day.toKotlinLocalDate(), day.toKotlinLocalDate()),
                    holder.editor().let { Triple(it.kind, it.first, it.last) },
                )
            }
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 2 to 5 a drag marks the days between press and pointer, opens the editor on them, and none outside or after Esc`() =
        runTest {
            val holder = loaded()

            holder.startRange(mar(12).toKotlinLocalDate())
            holder.rangeTo(mar(9).toKotlinLocalDate())
            assertEquals(
                mar(9).toKotlinLocalDate()..mar(12).toKotlinLocalDate(),
                holder.state.value.range
                    ?.days,
            )
            holder.endRange()
            assertEquals(mar(9).toKotlinLocalDate() to mar(12).toKotlinLocalDate(), holder.editor().let { it.first to it.last })
            assertNull(holder.state.value.range)
            holder.spans.cancel()

            // Let go outside every day: no editor, nothing marked.
            holder.startRange(mar(12).toKotlinLocalDate())
            holder.rangeTo(null)
            assertNull(
                holder.state.value.range
                    ?.days,
            )
            holder.endRange()
            assertNull(holder.spans.state.value.editor)
            assertNull(holder.state.value.range)

            // Esc during the drag: no editor, nothing marked, and the release after it opens none.
            holder.startRange(mar(12).toKotlinLocalDate())
            holder.rangeTo(mar(15).toKotlinLocalDate())
            holder.escape()
            assertNull(holder.state.value.range)
            holder.rangeTo(mar(16).toKotlinLocalDate())
            holder.endRange()
            assertNull(holder.spans.state.value.editor)
        }

    @Test
    fun `AC 9 while a move is open no click or drag opens the editor`() =
        runTest {
            val holder = loaded()
            holder.drop(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 82L },
                mar(8).toKotlinLocalDate(),
            )
            holder.state.first { it.move?.preview != null }

            holder.clickDay(mar(20).toKotlinLocalDate())
            holder.startRange(mar(20).toKotlinLocalDate())

            assertNull(holder.spans.state.value.editor)
            assertNull(holder.state.value.range)
        }

    @Test
    fun `AC 11 to 16 the editor's choices and checks, and a Save that fails a check sends nothing`() =
        runTest {
            val holder = loaded()
            holder.clickDay(mar(10).toKotlinLocalDate())

            assertTrue(!holder.editor().maxMinutesEnabled)
            holder.spans.setAvailability(Availability.LIMITED)
            assertTrue(holder.editor().maxMinutesEnabled)
            holder.spans.setLast(mar(9).toKotlinLocalDate())
            holder.spans.save()
            assertEquals(AwayPeriodsHolder.DATES_ORDER_MESSAGE, holder.editor().fieldErrors[AwayPeriodsHolder.FIELD_DATES])
            holder.spans.setLast(mar(10).plusDays(366).toKotlinLocalDate())
            holder.spans.save()
            assertEquals(TOO_MANY_DAYS, holder.editor().fieldErrors[AwayPeriodsHolder.FIELD_DATES])
            for (minutes in listOf("0", "601", "45.5", "lots")) {
                holder.spans.setLast(mar(12).toKotlinLocalDate())
                holder.spans.setMinutes(minutes)
                holder.spans.save()
                assertEquals(
                    AwayPeriodsHolder.MAX_MINUTES_MESSAGE,
                    holder.editor().fieldErrors[AwayPeriodsHolder.FIELD_MAX_MINUTES],
                    minutes,
                )
            }
            assertTrue(calendar.server.writes().isEmpty())

            // Exactly 366 days, and 1 and 600 minutes, save; changed dates are the ones saved (AC 13).
            holder.spans.setFirst(mar(5).toKotlinLocalDate())
            holder.spans.setLast(mar(5).plusDays(365).toKotlinLocalDate())
            holder.spans.setMinutes("1")
            holder.spans.save()!!.join()
            holder.clickDay(mar(20).toKotlinLocalDate())
            holder.spans.setAvailability(Availability.LIMITED)
            holder.spans.setMinutes("600")
            holder.spans.save()!!.join()

            assertEquals(
                listOf(
                    Triple("2027-03-05T00:00:00", "2028-03-05T00:00:00", 60),
                    Triple("2027-03-20T00:00:00", "2027-03-21T00:00:00", 36000),
                ),
                posts().map { post ->
                    val body = Json.parseToJsonElement(post.body).jsonObject
                    Triple(
                        (body["start_date_local"] as JsonPrimitive).content,
                        (body["end_date_local"] as JsonPrimitive).content,
                        (body["max_training_time"] as JsonPrimitive).content.toInt(),
                    )
                },
            )
        }

    @Test
    fun `AC 17 the editor names each span event or away period over its days, and no line when none is`() =
        runTest {
            calendar.store.updateAthlete(
                OWNER,
            ) { it.copy(awayPeriods = listOf(AwayPeriodRecord("2027-03-12", "2027-03-14", note = "Trip"))) }
            given(900, "SICK", mar(10), mar(12), "Flu")
            val holder = loaded()

            holder.clickDay(mar(12).toKotlinLocalDate())
            assertEquals("Overlaps: Sick · Flu, Wed 10 Mar – Fri 12 Mar; Away · Trip, Fri 12 Mar – Sun 14 Mar", holder.editor().overlaps)
            holder.spans.setFirst(mar(20).toKotlinLocalDate())
            holder.spans.setLast(mar(21).toKotlinLocalDate())
            assertNull(holder.editor().overlaps)
            // The span edited is not its own overlap.
            holder.editSpan(holder.span(900))
            assertEquals("Overlaps: Away · Trip, Fri 12 Mar – Sun 14 Mar", holder.editor().overlaps)
        }

    @Test
    fun `COR-5 the Overlaps line names a span past the month on the grid, read over the editor's own days`() =
        runTest {
            given(950, "HOLIDAY", LocalDate.of(2027, 4, 20), LocalDate.of(2027, 4, 22), "Lisbon")
            val holder = loaded()
            assertTrue(
                holder.state.value
                    .spans()
                    .none { it.span.eventId == 950L },
            )

            holder.clickDay(mar(30).toKotlinLocalDate())
            holder.spans.setLast(LocalDate.of(2027, 4, 25).toKotlinLocalDate())

            holder.spans.state.first { it.editor?.overlaps != null }
            assertEquals("Overlaps: Holiday · Lisbon, Tue 20 Apr – Thu 22 Apr", holder.editor().overlaps)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 18 Cancel or Esc closes the editor and sends nothing`() =
        runTest {
            val holder = loaded()

            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.cancel()
            assertNull(holder.spans.state.value.editor)
            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.escape()
            assertNull(holder.spans.state.value.editor)
            assertTrue(calendar.server.requests.none { it.path.endsWith("/events") && it.method != "GET" })
        }

    @Test
    fun `AC 26, 27 and 53 a saved entry closes the editor, shows as saved and on the grid, and an identical one is not sent`() =
        runTest {
            val holder = loaded()

            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.setNote("Lisbon")
            holder.spans.save()!!.join()

            assertNull(holder.spans.state.value.editor)
            assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)
            val saved = assertNotNull(holder.state.value.selection as? CalendarSelection.Span).entry.span
            assertEquals(Triple(SpanKind.HOLIDAY, mar(10), "Lisbon"), Triple(saved.kind, saved.first.toJavaLocalDate(), saved.note))
            assertEquals(1, changed)
            // The write refreshes the grid.
            holder.state.first { s -> s.spans().any { it.span.eventId == saved.eventId } }

            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.setNote("Lisbon")
            holder.spans.save()!!.join()
            assertEquals(ALREADY_THERE, holder.editor().notice)
            assertEquals(1, posts().size)
        }

    @Test
    fun `SPEC-2 a save intervals icu reads back on other days keeps the editor open and names the days it shows`() =
        runTest {
            calendar.storedEndShift = 1
            val holder = loaded()

            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.save()!!.join()

            val editor = holder.editor()
            assertEquals("Saved, but intervals.icu shows it differently: dates. intervals.icu shows Wed 10 Mar – Thu 11 Mar.", editor.error)
            // A second Save changes the event written rather than adding another.
            assertEquals(800L, editor.shown?.eventId)
            assertNull(holder.state.value.spanReceipt)
        }

    @Test
    fun `AC 31, 33 and 38 Edit opens the event's values, and an untouched Limited cap is sent as it was`() =
        runTest {
            given(900, "INJURED", mar(10), mar(12), "Calf", "LIMITED", cap = 40020)
            val holder = loaded()

            holder.editSpan(holder.span(900))

            assertEquals(
                listOf(SpanKind.INJURED, mar(10).toKotlinLocalDate(), mar(12).toKotlinLocalDate(), Availability.LIMITED, "667"),
                holder.editor().let { listOf(it.kind, it.first, it.last, it.availability, it.minutes) },
            )
            holder.spans.setNote("Physio says rest")
            holder.spans.save()!!.join()
            assertEquals(
                "PUT",
                calendar.server
                    .writes()
                    .single()
                    .method,
            )
            assertEquals(JsonPrimitive(40020), lastWrite()["max_training_time"])
            assertEquals(JsonPrimitive("Calf"), lastWrite()["name"])
        }

    @Test
    fun `AC 33 a missing availability edits as Unavailable and a cap rounds to the nearest minute`() =
        runTest {
            given(900, "SICK", mar(10), mar(12), "Sick", availability = "SOMETIMES", cap = 2730)
            val holder = loaded()

            holder.editSpan(holder.span(900))

            assertEquals(Availability.UNAVAILABLE to "46", holder.editor().let { it.availability to it.minutes })
        }

    @Test
    fun `AC 39 a type change renames an event named after its old type, and keeps any other name`() =
        runTest {
            given(900, "SICK", mar(10), mar(12), " sick ")
            given(901, "SICK", mar(20), mar(21), "Flu")
            val holder = loaded()

            for (id in listOf(900L, 901L)) {
                holder.editSpan(holder.span(id))
                holder.spans.setKind(SpanKind.INJURED)
                holder.spans.save()!!.join()
            }

            assertEquals(
                listOf("Injured", "Flu"),
                calendar.server.writes().map { (Json.parseToJsonElement(it.body).jsonObject["name"] as JsonPrimitive).content },
            )
        }

    @Test
    fun `AC 40 and 41 an event changed in intervals icu reloads the editor, and one gone closes it and says so`() =
        runTest {
            given(900, "SICK", mar(10), mar(12), "Flu")
            val holder = loaded()
            holder.editSpan(holder.span(900))
            holder.spans.setNote("Worse")

            calendar.events.single { it.id == 900L }.availability = "LIMITED"
            holder.spans.save()!!.join()

            assertEquals(SPAN_CHANGED, holder.editor().notice)
            assertEquals(Availability.LIMITED to "", holder.editor().let { it.availability to it.note })

            calendar.events.removeIf { it.id == 900L }
            holder.spans.save()!!.join()

            assertNull(holder.spans.state.value.editor)
            assertEquals(SPAN_GONE, holder.state.value.spanNotice)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `SPEC-3 an event with sport limits is not changed by its editor`() =
        runTest {
            given(900, "SICK", mar(10), mar(12), "Flu", "LIMITED", sports = listOf("Ride"))
            val holder = loaded()

            holder.editSpan(holder.span(900))
            holder.spans.save()!!.join()

            assertEquals(AvailabilityService.SPORT_LIMITS, holder.editor().error)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 44 and 48 Delete asks first, Cancel sends nothing, and a confirmed one closes the drawer and leaves the grid`() =
        runTest {
            given(900, "HOLIDAY", mar(10), mar(12), "Lisbon")
            val holder = loaded()
            val span = holder.span(900)
            holder.select(CalendarSelection.Span(SpanEntry(span, span.first.toJavaLocalDate().toKotlinLocalDate())))

            holder.deleteSpan(span)
            assertEquals(
                "Delete Holiday · Lisbon, Wed 10 Mar – Fri 12 Mar? This can't be undone.",
                removalQuestion(SpanEntry(span, span.first.toJavaLocalDate().toKotlinLocalDate()).label, spanDates(span)),
            )
            holder.spans.cancel()
            assertTrue(calendar.server.writes().isEmpty())
            holder.deleteSpan(span)
            holder.spans.confirmRemoval()!!.join()

            assertEquals(listOf("DELETE /athlete/$OWNER/events/900"), calendar.server.writes().map { "${it.method} ${it.path}" })
            assertNull(holder.state.value.selection)
            assertEquals(1, changed)
            holder.state.first { s -> s.weeks.isNotEmpty() && s.spans().none { it.span.eventId == 900L } }
        }

    @Test
    fun `TEST-2 SPEC-1 a failed fresh read keeps the editor and the confirmation open with the error, and a retry then writes`() =
        runTest {
            given(900, "SICK", mar(10), mar(12), "Flu")
            val holder = loaded()
            holder.editSpan(holder.span(900))
            holder.spans.setNote("Worse")

            calendar.failEventReads = true
            holder.spans.save()!!.join()
            assertTrue(
                holder
                    .editor()
                    .error
                    .orEmpty()
                    .startsWith(AvailabilityService.COULD_NOT_READ),
                holder.editor().error,
            )
            assertEquals("Worse", holder.editor().note)
            calendar.failEventReads = false
            holder.spans.save()!!.join()
            assertNull(holder.spans.state.value.editor)

            holder.state.first { s -> s.spans().any { it.span.eventId == 900L && it.span.note == "Worse" } }
            holder.deleteSpan(holder.span(900))
            calendar.failEventReads = true
            holder.spans.confirmRemoval()!!.join()
            val removal = assertNotNull(holder.spans.state.value.removal)
            assertTrue(removal.error.orEmpty().startsWith(AvailabilityService.COULD_NOT_READ), removal.error)
            calendar.failEventReads = false
            holder.spans.confirmRemoval()!!.join()
            assertNull(holder.spans.state.value.removal)

            assertEquals(
                listOf("PUT /athlete/$OWNER/events/900", "DELETE /athlete/$OWNER/events/900"),
                calendar.server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `TEST-3 AC 30 a failed POST keeps the editor open with its values and says why`() =
        runTest {
            calendar.refuseSpanPost = true
            val holder = loaded()
            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.setAvailability(Availability.LIMITED)
            holder.spans.setMinutes("45")
            holder.spans.setNote("Lisbon")

            holder.spans.save()!!.join()

            val editor = holder.editor()
            assertEquals("Couldn't save: POST /athlete/$OWNER/events failed: HTTP 400", editor.error)
            assertEquals(
                listOf(
                    SpanKind.HOLIDAY,
                    mar(10).toKotlinLocalDate(),
                    mar(10).toKotlinLocalDate(),
                    Availability.LIMITED,
                    "45",
                    "Lisbon",
                    null,
                ),
                listOf(editor.kind, editor.first, editor.last, editor.availability, editor.minutes, editor.note, editor.shown),
            )
            assertNull(holder.state.value.spanReceipt)
        }

    @Test
    fun `SEC-1 a create not confirmed with no event known stays new, blocks Save until Check again reads, and never re-posts unread`() =
        runTest {
            calendar.spanPostLost = true
            val holder = loaded()
            holder.clickDay(mar(10).toKotlinLocalDate())
            holder.spans.save()!!.join()

            assertEquals(AvailabilityService.NOT_FOUND_BACK, holder.editor().error)
            assertNull(holder.editor().shown)
            assertNotNull(holder.editor().unconfirmed)
            // Save is blocked: no second POST.
            assertNull(holder.spans.save())
            assertEquals(1, posts().size)

            // Read again and not there as sent: Save may send it.
            holder.spans.checkAgain()!!.join()
            assertEquals(SPAN_NOT_THERE, holder.editor().notice)
            assertNull(holder.editor().unconfirmed)
            calendar.spanPostLost = false
            holder.spans.save()!!.join()
            assertEquals(2, posts().size)
            assertNull(holder.spans.state.value.editor)

            // Read again and there exactly as sent: the editor closes as saved.
            calendar.spanPostLost = true
            holder.clickDay(mar(20).toKotlinLocalDate())
            holder.spans.save()!!.join()
            given(950, "HOLIDAY", mar(20), mar(20), "Holiday")
            holder.spans.checkAgain()!!.join()
            assertNull(holder.spans.state.value.editor)
            assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)
            assertEquals(3, posts().size)
        }

    @Test
    fun `AC 49 selecting another athlete closes the editor and the delete confirmation, sending nothing`() =
        runTest {
            given(900, "HOLIDAY", mar(10), mar(12), "Lisbon")
            val holder = loaded()

            holder.clickDay(mar(20).toKotlinLocalDate())
            session.select(COACHED)
            holder.spans.state.first { !it.open }
            session.select(OWNER)
            holder.state.first { s -> s.spans().any { it.span.eventId == 900L } }
            holder.deleteSpan(holder.span(900))
            session.select(COACHED)
            holder.spans.state.first { !it.open }

            assertTrue(calendar.server.writes().isEmpty())
        }
}
