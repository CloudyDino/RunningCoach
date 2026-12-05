package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.security.MessageDigest
import java.time.DayOfWeek
import java.util.Locale
import kotlin.test.assertEquals

/**
 * Characterization: representative plans of the marathon-capable athlete, both methods, from every start weekday, are
 * pinned byte for byte, so reshaping how a week picks its runs cannot move a plan whose weeks keep every run.
 *
 * Each pin is the SHA-256 of [render] over the seven plans of [forEachStartWeekday][PlanFixtures.forEachStartWeekday].
 * A deliberate change to high-volume plans updates the pins: run the test and copy each `actual` hash into [PINS].
 */
class HighVolumePlanPinTest {
    /**
     * [ceilingFactor] is a factor of the athlete's current weekly volume, capped at the generous ceiling; [downWeekEvery]
     * is null for down weeks Off, which leaves the key as it was before down weeks (SPEC AC 102).
     */
    data class Pinned(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val raceDistanceM: Double,
        val ceilingFactor: Double,
        val unavailableDays: Set<DayOfWeek> = emptySet(),
        val raceDay: DayOfWeek = DayOfWeek.SATURDAY,
        val downWeekEvery: Int? = null,
    ) {
        val key: String
            get() =
                "${method.id} runs=$runsPerWeek weeks=$weeks $raceDistanceM m ×$ceilingFactor off=$unavailableDays $raceDay" +
                    downWeekEvery?.let { " down=$it" }.orEmpty()

        override fun toString() = key
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pinned")
    fun `a high-volume plan is unchanged from every start weekday`(case: Pinned) {
        val method = case.method
        val request =
            PlanFixtures.request(
                method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                unavailableDays = case.unavailableDays,
                raceDistanceM = case.raceDistanceM,
                raceDay = case.raceDay,
                currentVolume = PlanFixtures.athleteVolume(method),
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
                downWeekEvery = case.downWeekEvery,
            )
        val ceiling = minOf(case.ceilingFactor * PlanFixtures.athleteVolume(method), PlanFixtures.GENEROUS_CEILING)
        val base = PlanFixtures.planAt(request, ceiling).spec
        val text = StringBuilder()
        PlanFixtures.forEachStartWeekday(base) { text.append(render(PlanGenerator.generate(it))) }

        assertEquals(PINS[case.key], sha256(text.toString()), case.key)
    }

    private fun render(plan: GeneratedPlan): String =
        buildString {
            appendLine("start ${plan.spec.startDate}")
            // An unflagged week's line is as it was before down weeks (SPEC AC 103).
            plan.weeks.forEach {
                appendLine(
                    "week ${it.index} ${it.fullWeek} ${it.phase} ${fixed(it.volume)}" + if (it.downWeek) " down" else "",
                )
            }
            plan.workouts.forEach { appendLine("${it.day} ${it.kind} ${it.name} ${fixed(it.volume)} ${it.description}") }
        }

    private fun fixed(volume: Double) = String.format(Locale.ROOT, "%.6f", volume)

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private val PINS =
            mapOf(
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "b6fb706bd8b785d1df220c4dc2a28aaa6ea49c017cde9d4c77e45377bf2a85c8",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "78fc2052f1163832e15e8f3f5d49666365c1aa253ef830598f2aa7b5a1fcfff4",
                "DANIELS runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "11cc2da7bde2f9e1c1992e8f96e1d589795bd5ebe1a93a3de1af404f019cc4d0",
                "DANIELS runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "24bf49ce4cdc6e62e2eb1df631faee3b488edb1c4ae27b3ebbf0cba667241276",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "b456a12a46174334188f95cfbe6c2a1851d6c0e0e4773d2d3ebda1c3a16da1cf",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "fb57ff574f08a24053dd3db0ff46a83905924b1c792fb3b4ecb5cd9edf57be48",
                "SINGLES runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "2163e1a6b4f8e4f5ebb14661824fab7343b29c7531f1f95039dca4df5fb4e78b",
                "SINGLES runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "1351fb3e27292cb4af444b040d52d4cdbffdc897aa7ea33bf981ed3e169d5552",
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=3" to
                    "f58c3f308bae427c9c3b7273c962c369ffb5a7a8f29e96528c145bbb2fb78089",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=3" to
                    "9ea9b3ef9bfe25ae64fe94217aad09b38d268eeb936ffd830af53f23236d4fae",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=4" to
                    "7f661a78f224f314fb4a012d252ddb34c0cec4ac1387342c20365a2b3ef0be92",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=4" to
                    "b3711952f77c4e4b9a3a4371344e6568ea6a78a55e99d878fe4e3d45e26de709",
            )

        @JvmStatic
        fun pinned(): List<Pinned> =
            listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                listOf(
                    Pinned(method, 5, 12, TEN_K_M, 1e6),
                    Pinned(method, 3, 18, MARATHON_M, 1.0),
                    Pinned(method, 7, 7, TEN_K_M, 3.0),
                    Pinned(method, 5, 18, MARATHON_M, 1.0, setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY), DayOfWeek.MONDAY),
                    // The plan builder's defaults (SPEC AC 103).
                    Pinned(method, 5, 12, TEN_K_M, 1e6, downWeekEvery = method.defaultDownWeekEvery),
                    Pinned(method, 3, 18, MARATHON_M, 1.0, downWeekEvery = method.defaultDownWeekEvery),
                )
            }
    }
}
