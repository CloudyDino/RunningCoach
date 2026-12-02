package com.runningcoach.screenshots

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.ui.App
import com.runningcoach.ui.AppTab
import io.ktor.http.HttpMethod
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import kotlin.random.Random

/**
 * Renders every screen offscreen to PNGs with synthetic athletes on [FakeIntervalsServer]; it never calls intervals.icu.
 * Runs only when `RC_SCREENSHOTS` names an output directory: `RC_SCREENSHOTS=/tmp/shots ./gradlew test --tests '*Screenshots*'`.
 */
@EnabledIfEnvironmentVariable(named = "RC_SCREENSHOTS", matches = ".+")
class ScreenshotsTest {
    private val out: Path = Path.of(System.getenv("RC_SCREENSHOTS")).also { Files.createDirectories(it) }
    private val today = LocalDate.of(2026, 12, 9)
    private val clock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `render every screen`() {
        for (theme in listOf("DARK", "LIGHT")) {
            for ((width, height) in listOf(1440 to 960, 960 to 900, 720 to 900)) {
                for (tab in AppTab.entries) render("${theme.lowercase()}-$width-${tab.name.lowercase()}", width, height, theme, tab)
            }
        }
        render("dark-1440-connect", 1440, 960, "DARK", AppTab.DASHBOARD, connected = false)
        render("light-1440-connect", 1440, 960, "LIGHT", AppTab.DASHBOARD, connected = false)
        render("dark-1440-launch", 1440, 960, "DARK", AppTab.DASHBOARD, frames = 1)
    }

    private fun render(
        name: String,
        width: Int,
        height: Int,
        theme: String,
        tab: AppTab,
        connected: Boolean = true,
        frames: Int = 40,
    ) {
        val dir = Files.createTempDirectory("rc-shots")
        val prefs = PreferencesStore(dir.resolve("preferences.json"))
        prefs.save(
            if (connected) {
                AppPreferences(
                    ownerAthleteId = OWNER,
                    coachedAthleteIds = listOf(COACHED_A, COACHED_B),
                    athleteNames = NAMES,
                    display = DisplayPrefs(theme = theme),
                )
            } else {
                AppPreferences(display = DisplayPrefs(theme = theme))
            },
        )
        val secrets = InMemorySecretStore().apply { if (connected) entries[API_KEY_ACCOUNT] = TEST_API_KEY }
        val server = syntheticServer()
        val services = AppServices({ server.engine }, secrets, prefs, clock, {}, {})
        // Holder coroutines and rendering share one thread, as they share the UI thread in the app.
        runBlocking {
            val scene = ImageComposeScene(width, height, Density(1f), coroutineContext) { App(services, tab) }
            try {
                var image = scene.render()
                repeat(frames - 1) {
                    delay(40)
                    image = scene.render((it + 1) * 16_000_000L)
                }
                val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("$name.png"), png.bytes)
            } finally {
                scene.close()
            }
        }
    }

    private fun syntheticServer(): FakeIntervalsServer {
        val server = FakeIntervalsServer()
        NAMES.forEach { (id, name) -> server.onJson(HttpMethod.Get, "/athlete/$id", body = """{"id":"$id","name":"$name"}""") }
        for (id in NAMES.keys) {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$id/training-plan",
                body =
                    """{"training_plan_id":$FOLDER,"timezone":"UTC","training_plan_start_date":"$PLAN_START",""" +
                        """"training_plan":{"id":$FOLDER,"name":"Spring Half"}}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$id/events", body = eventsJson())
            server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = activitiesJson())
            server.onJson(HttpMethod.Get, "/athlete/$id/wellness", body = wellnessJson())
        }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":$FOLDER,"name":"Spring Half","type":"PLAN","start_date_local":"${PLAN_START}T00:00:00"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = workoutsJson())
        return server
    }

    /** One synthetic plan workout: week, day offset in the week, name, steps JSON, description, distance in miles. */
    private data class W(
        val week: Int,
        val dayInWeek: Int,
        val name: String,
        val steps: String,
        val description: String,
        val miles: Double,
    ) {
        val day get() = week * 7 + dayInWeek
        val id get() = 1000L + day
    }

    private val workouts: List<W> by lazy { (0 until WEEKS).flatMap(::week) }

    /** Week [w]'s five runs; every fourth week is a down week with no quality sessions. */
    private fun week(w: Int): List<W> {
        val down = w % 4 == 3
        val scale = if (down) 0.7 else 1.0 + w * 0.03

        fun mi(x: Double) = Math.round(x * scale * 2) / 2.0
        val easy = mi(4.0)
        val long = mi(10.0 + w * 0.3)
        return listOf(
            W(w, 1, "Easy $easy mi + strides", "${easyStep(easy)},${strides()}", "${easyText(easy)}\\n- 6x 20s strides", easy),
            if (down) easyRun(w, 2, mi(4.0)) else W(w, 2, "2 × 15 min T", tempoSteps(), TEMPO_TEXT, mi(7.0)),
            easyRun(w, 3, easy),
            if (down) easyRun(w, 5, mi(5.0)) else W(w, 5, "5 × 1000 m I", intervalSteps(), INTERVAL_TEXT, mi(6.5)),
            W(w, 6, "Long run $long mi", easyStep(long, "long"), easyText(long, "long"), long),
        )
    }

    private fun easyRun(
        week: Int,
        day: Int,
        miles: Double,
    ) = W(week, day, "Easy $miles mi", easyStep(miles), easyText(miles), miles)

    private fun easyText(
        miles: Double,
        label: String = "easy",
    ) = "- ${miles}mi 8:50-9:40/mi Pace $label"

    private fun easyStep(
        miles: Double,
        label: String = "easy",
    ) = """{"text":"$label","distance":${miles * MILE},"pace":{"start":530,"end":580,"units":"secs/mi"}}"""

    private fun strides() =
        """{"reps":6,"steps":[{"text":"strides","duration":20},{"text":"walk back","duration":60,"intensity":"rest"}]}"""

    private fun tempoSteps() =
        """{"text":"warm up","distance":${2 * MILE},"pace":{"start":530,"end":580,"units":"secs/mi"}},""" +
            """{"reps":2,"steps":[{"text":"T","duration":900,"pace":{"start":425,"end":435,"units":"secs/mi"}},""" +
            """{"text":"jog","duration":180,"intensity":"rest"}]},""" +
            """{"text":"cool down","distance":${1.5 * MILE},"pace":{"start":530,"end":580,"units":"secs/mi"}}"""

    private fun intervalSteps() =
        """{"text":"warm up","distance":${2 * MILE},"pace":{"start":530,"end":580,"units":"secs/mi"}},""" +
            """{"reps":5,"steps":[{"text":"I","distance":1000,"pace":{"start":388,"end":394,"units":"secs/mi"}},""" +
            """{"text":"jog","duration":180,"intensity":"rest"}]},""" +
            """{"text":"cool down","distance":${1.5 * MILE},"pace":{"start":530,"end":580,"units":"secs/mi"}}"""

    private fun workoutsJson() =
        workouts.joinToString(",", "[", "]") { w ->
            val desc = w.description
            """{"id":${w.id},"folder_id":$FOLDER,"day":${w.day},"name":"${w.name}","description":"$desc","type":"Run",""" +
                """"workout_doc":{"steps":[${w.steps}]}}"""
        }

    private fun dateOf(w: W) = PLAN_START_DATE.plusDays(w.day.toLong())

    private fun eventsJson() =
        workouts.joinToString(",", "[", "]") { w ->
            """{"id":${5000 + w.day},"category":"WORKOUT","start_date_local":"${dateOf(w)}T00:00:00","name":"${w.name}",""" +
                """"plan_folder_id":$FOLDER,"plan_workout_id":${w.id}}"""
        }

    private fun activitiesJson(): String {
        val rnd = Random(7)
        val runs = mutableListOf<String>()
        // Twelve weeks of history before the plan, then the plan's completed workouts (one missed).
        var date = today.minusWeeks(12)
        var n = 0
        while (date < PLAN_START_DATE) {
            if (date.dayOfWeek.value in listOf(2, 3, 4, 6, 7) && rnd.nextInt(10) < 8) {
                val miles = if (date.dayOfWeek.value == 7) 9.0 + rnd.nextDouble(3.0) else 4.0 + rnd.nextDouble(3.0)
                runs += run("h${n++}", date, if (date.dayOfWeek.value == 7) "Long run" else "Easy run", miles, 535 + rnd.nextInt(40), null)
            }
            date = date.plusDays(1)
        }
        workouts.filter { dateOf(it) < today && dateOf(it) != PLAN_START_DATE.plusDays(3) }.forEach { w ->
            val pace = if (w.name.contains("T") || w.name.contains("I")) 465 else 540 + rnd.nextInt(30)
            runs += run("p${w.day}", dateOf(w), w.name, w.miles * (0.97 + rnd.nextDouble(0.06)), pace, 5000L + w.day)
        }
        return runs.joinToString(",", "[", "]")
    }

    private fun run(
        id: String,
        date: LocalDate,
        name: String,
        miles: Double,
        paceSecPerMi: Int,
        paired: Long?,
    ): String {
        val metres = miles * MILE
        val seconds = (miles * paceSecPerMi).toInt()
        val hr = 130 + (600 - paceSecPerMi) / 3
        val pairedJson = paired?.let { ""","paired_event_id":$it""" }.orEmpty()
        return """{"id":"$id","start_date_local":"${date}T07:00:00","type":"Run","name":"$name","distance":$metres,""" +
            """"moving_time":$seconds,"elapsed_time":${seconds + 60},"average_heartrate":$hr$pairedJson}"""
    }

    private fun wellnessJson(): String {
        val rnd = Random(3)
        return (0 until 12 * 7).joinToString(",", "[", "]") { i ->
            val d = today.minusDays((12 * 7 - 1 - i).toLong())
            String.format(
                Locale.ROOT,
                """{"id":"%s","hrv":%.0f,"restingHR":%d,"sleepSecs":%d}""",
                d,
                54.0 + rnd.nextDouble(10.0),
                46 + rnd.nextInt(5),
                24_000 + rnd.nextInt(6000),
            )
        }
    }

    private companion object {
        const val TEMPO_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\\n2x\\n- 15m 7:05-7:15/mi Pace T\\n- 3m jog\\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val INTERVAL_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\\n5x\\n- 1km 6:28-6:34/mi Pace I\\n- 3m jog\\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val OWNER = "i100001"
        const val COACHED_A = "i100002"
        const val COACHED_B = "i100003"
        val NAMES = mapOf(OWNER to "Alex Rivera", COACHED_A to "Jordan Kim", COACHED_B to "Priya Nair")
        const val FOLDER = 7L
        const val WEEKS = 16
        const val MILE = 1609.344
        const val PLAN_START = "2026-11-30"
        val PLAN_START_DATE: LocalDate = LocalDate.parse(PLAN_START)
    }
}
