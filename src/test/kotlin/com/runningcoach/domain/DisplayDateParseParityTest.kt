package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/** The portable [parseDisplayDateText] reads every typed text exactly as the desktop's java.time [parseDisplayDate]. */
class DisplayDateParseParityTest {
    private fun assertSame(text: String) =
        assertEquals(parseDisplayDate(text)?.toKotlinLocalDate(), parseDisplayDateText(text), "parsing \"$text\"")

    @Test
    fun `fixed inputs parse alike`() {
        FIXED.forEach(::assertSame)
    }

    @Test
    fun `every day of every month, in each form and letter case, parses alike`() {
        val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        for (year in listOf("2024", "2026", "2100", "2000", "0001", "+10000")) {
            months.forEachIndexed { i, month ->
                for (day in 0..32) {
                    val iso = "$year-${(i + 1).toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
                    listOf(
                        iso,
                        "$day $month $year",
                        "Wed $day ${month.uppercase()} $year",
                        "$day ${month.lowercase()} $year",
                        "0$day $month $year",
                    ).forEach(::assertSame)
                }
            }
        }
    }

    @Test
    fun `random texts built from date pieces parse alike`() {
        val random = kotlin.random.Random(SEED)
        repeat(RANDOM_CASES) {
            val text = buildString { repeat(random.nextInt(1, 8)) { append(PIECES.random(random)) } }
            assertSame(text)
        }
    }

    private companion object {
        const val SEED = 20261207
        const val RANDOM_CASES = 200_000

        val PIECES =
            listOf(
                "0",
                "1",
                "2",
                "9",
                "12",
                "31",
                "29",
                "00",
                "2026",
                "+",
                "-",
                " ",
                "  ",
                "\t",
                "\u00A0",
                "\u2003",
                "Dec",
                "dEc",
                "Feb",
                "SEP",
                "Sept",
                "ſep",
                "Tue",
                "x",
                "-",
                "/",
                "10000",
                "+10000",
                "0000",
            )

        val FIXED =
            listOf(
                "",
                " ",
                "2026-12-01",
                " 2026-12-01 ",
                "2026-1-01",
                "2026-01-1",
                "2026-02-29",
                "2024-02-29",
                "2026-02-31",
                "2026-13-01",
                "2026-00-10",
                "2026-12-00",
                "0000-01-01",
                "-0001-06-15",
                "-0000-01-01",
                "+2026-12-01",
                "+12026-12-01",
                "12026-12-01",
                "+999999999-12-31",
                "+1000000000-01-01",
                "-999999999-01-01",
                "+0000000001-01-01",
                "20261201",
                "2026/12/01",
                "1 Dec 2026",
                "Tue 1 Dec 2026",
                "Mon 1 Dec 2026",
                "tue 1 dec 2026",
                "TUE 1 DEC 2026",
                "1 DEC 2026",
                "01 Dec 2026",
                "001 Dec 2026",
                "0000000000000000001 Dec 2026",
                "00000000000000000001 Dec 2026",
                "31 Feb 2026",
                "30 Feb 2024",
                "29 Feb 2023",
                "31 Apr 2026",
                "32 Jan 2026",
                "0 Jan 2026",
                "-1 Jan 2026",
                "+1 Jan 2026",
                "1 Jan 0000",
                "1 Jan 0001",
                "1 Jan -2026",
                "1 Jan +2026",
                "1 Jan 12026",
                "1 Jan +12026",
                "1 Jan +999999999",
                "1 Jan +1000000000",
                "1 Jan 26",
                "1 Sept 2026",
                "1 September 2026",
                "1 ſep 2026",
                "1 Dec 2026 extra",
                "Tue  1   Dec\t2026",
                "Tue\u00A01 Dec 2026",
                "1\u00A0Dec 2026",
                "Tue 1 Dec2026",
                "1Dec 2026",
                "Tuesday 1 Dec 2026",
                "x 1 Dec 2026 y",
                "garbage",
                "2026-12-01T00:00",
                "1 Dec 2026\n",
                "\u2003 1 Dec 2026",
                "1 Jan +99999999999999999999",
                "1 Jan 99999999999999999999",
                "1 Jan +1234567890123456789",
            )
    }
}
