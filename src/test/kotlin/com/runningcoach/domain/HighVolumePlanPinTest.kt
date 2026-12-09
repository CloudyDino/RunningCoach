package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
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
            appendLine("start ${plan.spec.startDate.toJavaLocalDate()}")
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
        // The Daniels pins are of plans in Daniels' Upper band (40+ mi a week), whose runs keep its 25% and 150-minute
        // caps ([DanielsBands]); the Singles pins are main's.
        private val PINS =
            mapOf(
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "093df708361005816c3b5830ae7c866ba379df73b922662fd717092ee35b8dad",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "6971946e79c6d1976ea89afe995ff6ff5d46ac72fe8f08e0bae0a9799951a2b6",
                "DANIELS runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "faec19ebf81662cf5af607d20738a3595a6592cfa4b31ea817631417ef941cc2",
                "DANIELS runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "602711a5dd553aa3447aee15f05a154f9eb3e0dfe83b17790232dd10c938296d",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY" to
                    "b456a12a46174334188f95cfbe6c2a1851d6c0e0e4773d2d3ebda1c3a16da1cf",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY" to
                    "90c8159e8a16c33c114bd71874a23c27d85ab9e985952689897aa6ccc88d9c27",
                "SINGLES runs=7 weeks=7 10000.0 m ×3.0 off=[] SATURDAY" to
                    "b747a708eab8bfb21e8c29f95a3fc148e5d4587a0a325fa0a78b63fd46d53266",
                "SINGLES runs=5 weeks=18 42195.0 m ×1.0 off=[WEDNESDAY, SATURDAY] MONDAY" to
                    "1351fb3e27292cb4af444b040d52d4cdbffdc897aa7ea33bf981ed3e169d5552",
                "DANIELS runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=3" to
                    "e7cbe5f03ec65f3b5610458554b3cdaea94f19af265af735a67099c40dfcc1cb",
                "DANIELS runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=3" to
                    "c8163074a5ab4ce2d8b9c5bff37c2c6871b385e14a95e139332c110801597989",
                "SINGLES runs=5 weeks=12 10000.0 m ×1000000.0 off=[] SATURDAY down=4" to
                    "7f661a78f224f314fb4a012d252ddb34c0cec4ac1387342c20365a2b3ef0be92",
                "SINGLES runs=3 weeks=18 42195.0 m ×1.0 off=[] SATURDAY down=4" to
                    "f6e78c7d5dd01d1086cd6da7489b6b3d6a01addd9716a58a1e0ed0e531a5768a",
            )

        @JvmStatic
        fun pinned(): List<Pinned> =
            listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                val explicitInterval = if (method is DanielsMethod) 3 else 4
                listOf(
                    Pinned(method, 5, 12, TEN_K_M, 1e6),
                    Pinned(method, 3, 18, MARATHON_M, 1.0),
                    Pinned(method, 7, 7, TEN_K_M, 3.0),
                    Pinned(method, 5, 18, MARATHON_M, 1.0, setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY), DayOfWeek.MONDAY),
                    // Explicit intervals preserve down-week plan pins independently of the builder's Off default.
                    Pinned(method, 5, 12, TEN_K_M, 1e6, downWeekEvery = explicitInterval),
                    Pinned(method, 3, 18, MARATHON_M, 1.0, downWeekEvery = explicitInterval),
                )
            }
    }
}
