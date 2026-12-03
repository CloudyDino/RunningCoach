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
                    "abf311bd5fe4486ba48f5504a358ddcf34c57fa878a7b93560013db66f80271a",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "c8d618f8918c76ff305fdd52227d7df35052f0cfa8b91bf9d7b773b256ff6e5d",
                "DANIELS runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "92102ac381ddb4279080bf0a152e71dfb3b009c9e6de564d5257fbf45b4899f7",
                "DANIELS runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "24bf49ce4cdc6e62e2eb1df631faee3b488edb1c4ae27b3ebbf0cba667241276",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "e6d1d43e1955624a382786b7269efeead8cc543dbd4b9aaf716056f3ab7bf10d",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "9c6e81f17143dc81978cc92507f9a454f861102d133a58527a1aa3b8d178920d",
                "SINGLES runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "51d4b5ab30370efe4bbb16afa5c947b6b9c8f18e05a8a4fe10179b51cf53ed84",
                "SINGLES runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "6b22f213ea7f1ead6a464c07a318802284394bd77d33e27acb91fb9a2739d3d3",
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=3" to
                    "39ed9008d0c03c26d69531a6e0e8916f112fb6728bb7f1a8d0e382579a54356e",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=3" to
                    "1e8b7c69e3c901fc64e8a69059cb3ef8dd9447e29fb453b560e84752f2f0f1da",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=4" to
                    "4770bb14a74126fd9a83aefbd9693d03e3b9dfa6cffc2395c775dc62f17eec1e",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=4" to
                    "151149c525d46251471047801a79f08fe766d38c2839d985f8362191b352ed3e",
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
