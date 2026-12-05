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
                    "799701f13f32a374aa6bb5a850273973266d749cb020b9ac32e3b76450580d58",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "8dfbcbcd5d05e990ca9d92ef017dbdb6dc40a56f5a0774add5fff9b16957192f",
                "DANIELS runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "b117814df85689ce24874ba955228339c3a56aebc94f8b4038d31419d33ca53c",
                "DANIELS runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "24bf49ce4cdc6e62e2eb1df631faee3b488edb1c4ae27b3ebbf0cba667241276",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "b456a12a46174334188f95cfbe6c2a1851d6c0e0e4773d2d3ebda1c3a16da1cf",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "90c8159e8a16c33c114bd71874a23c27d85ab9e985952689897aa6ccc88d9c27",
                "SINGLES runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "b747a708eab8bfb21e8c29f95a3fc148e5d4587a0a325fa0a78b63fd46d53266",
                "SINGLES runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "1351fb3e27292cb4af444b040d52d4cdbffdc897aa7ea33bf981ed3e169d5552",
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=3" to
                    "5d00b644e5c1da76954a2683469787e8e4e3e1cae937adacaded53a91f5635e7",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=3" to
                    "88cd5179db066785279d4f43e30f69932fcce78dac9a32a3b482128322fcc705",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=4" to
                    "7f661a78f224f314fb4a012d252ddb34c0cec4ac1387342c20365a2b3ef0be92",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=4" to
                    "f6e78c7d5dd01d1086cd6da7489b6b3d6a01addd9716a58a1e0ed0e531a5768a",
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
