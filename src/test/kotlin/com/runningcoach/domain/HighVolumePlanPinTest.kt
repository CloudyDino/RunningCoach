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
                    "c271111e6b2bcae7445891dbdb7b897cadb82d241eaf427fd2f31cd58cba3185",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "c8d618f8918c76ff305fdd52227d7df35052f0cfa8b91bf9d7b773b256ff6e5d",
                "DANIELS runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "e16d9538fbe482820aabd16b78644b78aa149bbc0483012fba2a4032bb881d0e",
                "DANIELS runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "24bf49ce4cdc6e62e2eb1df631faee3b488edb1c4ae27b3ebbf0cba667241276",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "ef1b71e5ee9d4ec63f1a3f587bcd6e0f737ab6973a47203bfce388d62cd7a8f4",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "fb57ff574f08a24053dd3db0ff46a83905924b1c792fb3b4ecb5cd9edf57be48",
                "SINGLES runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "c57ce55bda053256e4bcc5ed2fa9641671c924223a68e807742cff2f132a8245",
                "SINGLES runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "1351fb3e27292cb4af444b040d52d4cdbffdc897aa7ea33bf981ed3e169d5552",
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=3" to
                    "68478a2cb1169204b40c67e3bd2b6ae9a731df9df8080a18c549e4e0e1f74e62",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=3" to
                    "1e8b7c69e3c901fc64e8a69059cb3ef8dd9447e29fb453b560e84752f2f0f1da",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=4" to
                    "6f66e8a29051cc2b833550e56738608789664358f879568e6c61b43dfdf3256e",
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
