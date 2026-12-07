package com.runningcoach.domain

import kotlinx.datetime.LocalDate

private val ENGLISH_MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** The characters java.util.regex's `\s` matches; JavaScript's `\s` also takes Unicode spaces, so it is spelled out. */
private val JAVA_WHITESPACE = Regex("[ \t\n\u000B\u000C\r]+")

/** Words in the shown form: weekday, day, month and year. */
private const val DISPLAY_WORDS = 4

private const val YEAR_PAD = 4
private const val ISO_YEAR_MAX_DIGITS = 10
private const val FIELD_MAX_DIGITS = 19
private const val MAX_YEAR = 999_999_999L
private const val MAX_DAY = 31

/**
 * Typed [text] as a date, the inverse of [formatDisplayDate]: ISO `2026-12-01`, or `Tue 1 Dec 2026` with any weekday
 * or none, in any letter case; null when it is neither. It accepts and resolves exactly what the desktop's java.time
 * `parseDisplayDate` does: the ISO form strictly, and `d MMM yyyy` as java.time's smart resolver does, which moves a
 * day past the month's end to its last day (`31 Feb 2026` is 28 Feb). Named apart from that function, which it
 * replaces, because the two would otherwise conflict in this package.
 */
fun parseDisplayDateText(text: String): LocalDate? {
    val trimmed = text.trim()
    parseIsoDate(trimmed)?.let { return it }
    // The weekday is dropped, so editing the shown day never needs the weekday corrected as well.
    val words = trimmed.split(JAVA_WHITESPACE)
    val dayMonthYear = if (words.size == DISPLAY_WORDS) words.drop(1) else words
    return parseDayMonthYear(dayMonthYear.joinToString(" "))
}

/** java.time's `ISO_LOCAL_DATE`: a padded or signed year, two-digit month and day, resolved strictly. */
private fun parseIsoDate(text: String): LocalDate? {
    val cursor = Cursor(text)
    val year = cursor.paddedYear(ISO_YEAR_MAX_DIGITS) ?: return null
    if (!cursor.take('-')) return null
    val month = cursor.digits(2, 2)?.toIntOrNull() ?: return null
    if (!cursor.take('-')) return null
    val day = cursor.digits(2, 2)?.toIntOrNull() ?: return null
    if (!cursor.atEnd || year !in -MAX_YEAR..MAX_YEAR) return null
    return dateOrNull(year.toInt(), month, day)
}

/** java.time's case-insensitive English `d MMM yyyy`, resolved smartly. */
private fun parseDayMonthYear(text: String): LocalDate? {
    val cursor = Cursor(text)
    // `d` reads up to 19 digits; a minus sign is read but no negative day is valid, and a plus sign is refused.
    if (cursor.peek() == '-') return null
    val day = cursor.digits(1, FIELD_MAX_DIGITS)?.let(::smallValue) ?: return null
    if (!cursor.take(' ')) return null
    val month = cursor.monthName() ?: return null
    if (!cursor.take(' ')) return null
    // `yyyy` is the year of the era, which has no negative or zero value.
    val year = cursor.paddedYear(FIELD_MAX_DIGITS) ?: return null
    if (!cursor.atEnd || day !in 1..MAX_DAY || year !in 1..MAX_YEAR) return null
    val lastDay = monthLength(year.toInt(), month)
    return dateOrNull(year.toInt(), month, minOf(day, lastDay))
}

/** [digits] as an Int when it is at most 31 or so; any larger value, however written, is out of range. */
private fun smallValue(digits: String): Int {
    val significant = digits.trimStart('0')
    return if (significant.length > 2) Int.MAX_VALUE else significant.ifEmpty { "0" }.toInt()
}

private fun monthLength(
    year: Int,
    month: Int,
): Int =
    when (month) {
        2 -> if (isLeap(year)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

private fun isLeap(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

private fun dateOrNull(
    year: Int,
    month: Int,
    day: Int,
): LocalDate? =
    try {
        LocalDate(year, month, day)
    } catch (e: IllegalArgumentException) {
        null
    }

/** Reads [text] left to right as java.time's strict parser does. */
private class Cursor(
    private val text: String,
) {
    private var at = 0

    val atEnd: Boolean get() = at == text.length

    fun peek(): Char? = text.getOrNull(at)

    fun take(char: Char): Boolean = (peek() == char).also { if (it) at++ }

    /** Between [min] and [max] ASCII digits, as many as there are; null when fewer than [min]. */
    fun digits(
        min: Int,
        max: Int,
    ): String? {
        val start = at
        while (at < text.length && at - start < max && text[at] in '0'..'9') at++
        return if (at - start >= min) text.substring(start, at) else null.also { at = start }
    }

    /**
     * A year as java.time's `EXCEEDS_PAD` sign style reads it strictly: exactly four digits unsigned, a plus sign before
     * more than four, a minus sign before at least four and not zero; null otherwise, or when its value cannot be a year.
     */
    fun paddedYear(max: Int): Long? {
        val sign = peek()?.takeIf { it == '+' || it == '-' }
        if (sign != null) at++
        val digits = digits(YEAR_PAD, max) ?: return null
        val significant = digits.trimStart('0')
        // More than ten significant digits is beyond any year, and would also overflow a Long here.
        val value = if (significant.length > ISO_YEAR_MAX_DIGITS) Long.MAX_VALUE else significant.ifEmpty { "0" }.toLong()
        return when (sign) {
            null -> value.takeIf { digits.length == YEAR_PAD }
            '+' -> value.takeIf { digits.length > YEAR_PAD }
            else -> if (value == 0L) null else -value
        }
    }

    /** An English three-letter month name in any letter case, as java.time compares text: its month number. */
    fun monthName(): Int? {
        val index =
            ENGLISH_MONTHS.indexOfFirst { name ->
                at + name.length <= text.length && name.indices.all { i -> sameLetter(text[at + i], name[i]) }
            }
        if (index < 0) return null
        at += ENGLISH_MONTHS[index].length
        return index + 1
    }

    private fun sameLetter(
        a: Char,
        b: Char,
    ): Boolean = a == b || a.uppercaseChar() == b.uppercaseChar() || a.lowercaseChar() == b.lowercaseChar()
}
