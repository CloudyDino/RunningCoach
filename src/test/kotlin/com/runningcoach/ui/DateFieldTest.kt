package com.runningcoach.ui

import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatShortDate
import com.runningcoach.ui.components.DateCommit
import com.runningcoach.ui.components.DateInputState
import com.runningcoach.ui.components.INVALID_DATE_MESSAGE
import com.runningcoach.ui.components.UNAVAILABLE_DATE_MESSAGE
import com.runningcoach.ui.components.commitDateInput
import com.runningcoach.ui.components.pickerDate
import com.runningcoach.ui.components.pickerMillis
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DateFieldTest {
    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @MethodSource("commits")
    fun `§0e AC 94 typed text changes the state only to a selectable date other than the current one`(
        text: String,
        expected: Any,
    ) {
        assertEquals(expected, commitDateInput(text, VALUE, ::onOrAfterToday))
    }

    @Test
    fun `§0e AC 94 a current date that is no longer selectable, shown or typed, keeps the state with no error`() {
        assertEquals(DateCommit.Keep, commitDateInput(formatDisplayDate(TODAY.minusDays(3)), TODAY.minusDays(3), ::onOrAfterToday))
    }

    @Test
    fun `§0e AC 94 each keystroke that makes a selectable date passes it on at once, and the typed text stays as typed`() {
        val input = DateInputState(VALUE)
        val passedOn = mutableListOf<LocalDate>()

        for (prefix in "2026-12-09".indices.map { "2026-12-09".substring(0, it + 1) }) {
            input.type(prefix, ::onOrAfterToday)?.let(passedOn::add)
        }

        assertEquals(listOf(LocalDate(2026, 12, 9)), passedOn)
        assertEquals("2026-12-09", input.text)
        assertNull(input.error)
        input.sync(LocalDate(2026, 12, 9))
        assertEquals("2026-12-09", input.text)
        input.settle()
        assertEquals("Wed 9 Dec 2026", input.text)
    }

    @Test
    fun `§0e AC 94 text that is no date shows the format error, keeps it on blur, and never reaches the state`() {
        val input = DateInputState(VALUE)

        assertNull(input.type("next Tuesday", ::onOrAfterToday))
        assertEquals(INVALID_DATE_MESSAGE, input.error)
        input.settle()
        assertEquals("next Tuesday", input.text)
        assertEquals(INVALID_DATE_MESSAGE, input.error)
    }

    @Test
    fun `QA-21 a typed date Move to refuses says it is past, as a drag does, or names the plan's dates`() {
        val move = MoveState(1, 2, TODAY.plusDays(3), TODAY, TODAY.plusWeeks(4))
        val input = DateInputState(null)

        assertNull(input.type(TODAY.minusDays(2).toString(), move::selectable) { move.refusal(it, TODAY) })
        assertEquals(MoveCheck.PAST, input.error)
        assertNull(input.type(TODAY.plusWeeks(6).toString(), move::selectable) { move.refusal(it, TODAY) })
        assertEquals(
            "Choose a date from ${formatShortDate(TODAY)} to ${formatShortDate(TODAY.plusWeeks(4))}.",
            input.error,
        )
    }

    @Test
    fun `§0e AC 96 a typed date the field refuses shows why and never reaches the state`() {
        val input = DateInputState(VALUE)

        assertNull(input.type(TODAY.minusDays(1).toString(), ::onOrAfterToday))
        assertEquals(UNAVAILABLE_DATE_MESSAGE, input.error)
        assertNull(input.type(VALUE.toString(), ::onOrAfterToday))
        assertNull(input.error)
    }

    @Test
    fun `§0e blank text changes nothing, shows no error, and the shown date comes back on blur`() {
        val input = DateInputState(VALUE)

        assertNull(input.type("", ::onOrAfterToday))
        assertNull(input.error)
        input.settle()
        assertEquals(formatDisplayDate(VALUE), input.text)
    }

    @Test
    fun `§0e AC 93 a picked date is passed on unless it is already the state, and the field shows it`() {
        val input = DateInputState(VALUE)
        input.type("nonsense", ::onOrAfterToday)

        assertEquals(TODAY, input.pick(TODAY))
        assertEquals(formatDisplayDate(TODAY), input.text)
        assertNull(input.error)
        assertNull(input.pick(TODAY))
    }

    @Test
    fun `a date set elsewhere replaces the typed text and its error`() {
        val input = DateInputState(null)
        input.type("nonsense", ::onOrAfterToday)

        input.sync(VALUE)

        assertEquals(formatDisplayDate(VALUE), input.text)
        assertNull(input.error)
        input.sync(null)
        assertEquals("", input.text)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["America/Chicago", "Pacific/Kiritimati", "Pacific/Pago_Pago"])
    fun `§0e AC 93 AC 96 AC 97 picker millis are the date's UTC midnight in any system zone`(zone: String) {
        val saved = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        try {
            // Leap day, year start, and the 2026 US daylight-saving changes.
            for (date in listOf("2026-12-01", "2026-01-01", "2024-02-29", "2026-03-08", "2026-11-01").map(LocalDate::parse)) {
                val midnight = pickerMillis(date)
                assertEquals(
                    date
                        .toJavaLocalDate()
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant()
                        .toEpochMilli(),
                    midnight,
                    "$date in $zone",
                )
                assertEquals(date, pickerDate(midnight), "$date in $zone")
                assertEquals(date, pickerDate(midnight + MILLIS_PER_DAY - 1), "$date in $zone")
                assertEquals(date.minusDays(1), pickerDate(midnight - 1), "$date in $zone")
            }
        } finally {
            TimeZone.setDefault(saved)
        }
    }

    private companion object {
        val TODAY: LocalDate = LocalDate(2026, 12, 3)
        val VALUE: LocalDate = LocalDate(2026, 12, 7)
        const val MILLIS_PER_DAY = 86_400_000L

        fun onOrAfterToday(date: LocalDate) = date >= TODAY

        @JvmStatic
        fun commits(): List<Arguments> =
            listOf(
                Arguments.of("", DateCommit.Keep),
                Arguments.of("   ", DateCommit.Keep),
                Arguments.of(formatDisplayDate(VALUE), DateCommit.Keep),
                Arguments.of(VALUE.toString(), DateCommit.Keep),
                Arguments.of("next Tuesday", DateCommit.Error(INVALID_DATE_MESSAGE)),
                Arguments.of("2026-12-1", DateCommit.Error(INVALID_DATE_MESSAGE)),
                Arguments.of(TODAY.minusDays(1).toString(), DateCommit.Error(UNAVAILABLE_DATE_MESSAGE)),
                Arguments.of("Fri 1 Jan 2027", DateCommit.Change(LocalDate(2027, 1, 1))),
                Arguments.of(TODAY.toString(), DateCommit.Change(TODAY)),
            )
    }
}
