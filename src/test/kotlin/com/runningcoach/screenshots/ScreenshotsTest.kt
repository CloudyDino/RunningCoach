package com.runningcoach.screenshots

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.StepDto
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.ui.App
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.PlanPreview
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random

/**
 * Renders every screen offscreen to PNGs with synthetic athletes on [FakeIntervalsServer]; it never calls intervals.icu.
 * Runs only when `RC_SCREENSHOTS` names an output directory: `RC_SCREENSHOTS=/tmp/shots ./gradlew test --tests '*Screenshots*'`.
 * Fixtures are built from the app's DTOs, so a renamed field fails to compile instead of rendering empty screens.
 */
@EnabledIfEnvironmentVariable(named = "RC_SCREENSHOTS", matches = ".+")
class ScreenshotsTest {
    @TempDir
    lateinit var temp: Path

    private val out: Path = Path.of(System.getenv("RC_SCREENSHOTS")).also { Files.createDirectories(it) }
    private val clock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC)
    private val today: LocalDate = LocalDate.now(clock)

    @Test
    fun `render every screen`() {
        for (theme in listOf("DARK", "LIGHT")) {
            for ((width, height) in listOf(1440 to 960, 960 to 900, 720 to 900)) {
                for (tab in AppTab.entries) render("${theme.lowercase()}-$width-${tab.name.lowercase()}", width, height, theme, tab)
            }
        }
        render("dark-1440-connect", 1440, 960, "DARK", AppTab.DASHBOARD, connected = false)
        render("light-1440-connect", 1440, 960, "LIGHT", AppTab.DASHBOARD, connected = false)
        render("dark-1440-launch", 1440, 960, "DARK", AppTab.DASHBOARD, settle = false)
    }

    /**
     * Renders [tab] once everything has loaded: until the fake server has no request in flight, no new request arrived
     * and the scene has nothing left to draw, for [SETTLED_FRAMES] frames in a row. Without [settle], the first frame.
     */
    @Test
    fun `render the plan preview in both themes`() {
        val plan =
            PlanFixtures.plan(PlanFixtures.request(DanielsMethod(), weeks = 16, raceDistanceM = HALF_MARATHON_M), ceilingFactor = 1.5)
        for (theme in ThemeMode.entries.filter { it != ThemeMode.SYSTEM }) {
            val scene =
                ImageComposeScene(640, 900, Density(1f)) {
                    RunningCoachTheme(theme) {
                        Surface(color = MaterialTheme.colorScheme.background) {
                            Panel(Modifier.padding(Spacing.l)) { PlanPreview(plan) }
                        }
                    }
                }
            try {
                val png = scene.render().encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("${theme.name.lowercase()}-plan-preview.png"), png.bytes)
            } finally {
                scene.close()
            }
        }
    }

    private fun render(
        name: String,
        width: Int,
        height: Int,
        theme: String,
        tab: AppTab,
        connected: Boolean = true,
        settle: Boolean = true,
    ) {
        val dir = Files.createTempDirectory(temp, name)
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
        runBlocking {
            // Holder coroutines, preference I/O and rendering share this one thread, as they share the UI thread in the app.
            val services =
                AppServices(
                    { server.engine },
                    secrets,
                    prefs,
                    clock,
                    {},
                    {},
                    coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
                )
            val scene = ImageComposeScene(width, height, Density(1f), coroutineContext) { App(services, tab) }
            try {
                var image: Image = scene.render()
                var quiet = 0
                var frame = 0L
                var seen = server.requests.size
                while (settle && quiet < SETTLED_FRAMES && frame < MAX_FRAMES) {
                    delay(FRAME_MS)
                    frame++
                    image = scene.render(frame * FRAME_MS * 1_000_000)
                    val idle = server.inFlight == 0 && server.requests.size == seen && !scene.hasInvalidations()
                    quiet = if (idle) quiet + 1 else 0
                    seen = server.requests.size
                }
                check(!settle || quiet >= SETTLED_FRAMES) { "$name did not settle in $MAX_FRAMES frames" }
                val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("$name.png"), png.bytes)
            } finally {
                scene.close()
            }
        }
    }

    private inline fun <reified T> json(value: T): String = IntervalsJson.encodeToString(value)

    private fun syntheticServer(): FakeIntervalsServer {
        val server = FakeIntervalsServer()
        NAMES.forEach { (id, name) -> server.onJson(HttpMethod.Get, "/athlete/$id", body = json(AthleteDto(id, name))) }
        val plan =
            TrainingPlanDto(
                trainingPlanId = FOLDER,
                trainingPlanStartDate = PLAN_START.toString(),
                timezone = "UTC",
                trainingPlan = FolderDto(FOLDER, PLAN_NAME),
            )
        for (id in NAMES.keys) {
            server.onJson(HttpMethod.Get, "/athlete/$id/training-plan", body = json(plan))
            server.onJson(HttpMethod.Get, "/athlete/$id/events", body = json(events()))
            server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = json(activities()))
            server.onJson(HttpMethod.Get, "/athlete/$id/wellness", body = wellnessJson())
        }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = json(listOf(FolderDto(FOLDER, PLAN_NAME, "PLAN", "${PLAN_START}T00:00:00"))),
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = json(workoutDtos()))
        return server
    }

    /** One synthetic plan workout: week, day offset in the week, name, steps, description, distance in miles. */
    private data class W(
        val week: Int,
        val dayInWeek: Int,
        val name: String,
        val steps: List<StepDto>,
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
            W(w, 1, "Easy $easy mi + strides", listOf(easyStep(easy), strides()), "${easyText(easy)}\n- 6x 20s strides", easy),
            if (down) easyRun(w, 2, mi(4.0)) else W(w, 2, "2 × 15 min T", tempoSteps(), TEMPO_TEXT, mi(7.0)),
            easyRun(w, 3, easy),
            if (down) easyRun(w, 5, mi(5.0)) else W(w, 5, "5 × 1000 m I", intervalSteps(), INTERVAL_TEXT, mi(6.5)),
            W(w, 6, "Long run $long mi", listOf(easyStep(long, "long")), easyText(long, "long"), long),
        )
    }

    private fun easyRun(
        week: Int,
        day: Int,
        miles: Double,
    ) = W(week, day, "Easy $miles mi", listOf(easyStep(miles)), easyText(miles), miles)

    private fun easyText(
        miles: Double,
        label: String = "easy",
    ) = "- ${miles}mi 8:50-9:40/mi Pace $label"

    private fun pace(
        start: Double,
        end: Double,
    ) = PaceTargetDto(start, end, "secs/mi")

    private fun easyStep(
        miles: Double,
        label: String = "easy",
    ) = StepDto(text = label, distance = miles * METERS_PER_MILE, pace = pace(530.0, 580.0))

    private fun strides() =
        StepDto(
            reps = 6,
            steps = listOf(StepDto(text = "strides", duration = 20.0), StepDto(text = "walk back", duration = 60.0, intensity = "rest")),
        )

    private fun warmUpAndCoolDown(work: StepDto) =
        listOf(
            StepDto(text = "warm up", distance = 2 * METERS_PER_MILE, pace = pace(530.0, 580.0)),
            work,
            StepDto(text = "cool down", distance = 1.5 * METERS_PER_MILE, pace = pace(530.0, 580.0)),
        )

    private fun tempoSteps() =
        warmUpAndCoolDown(
            StepDto(
                reps = 2,
                steps =
                    listOf(
                        StepDto(text = "T", duration = 900.0, pace = pace(425.0, 435.0)),
                        StepDto(text = "jog", duration = 180.0, intensity = "rest"),
                    ),
            ),
        )

    private fun intervalSteps() =
        warmUpAndCoolDown(
            StepDto(
                reps = 5,
                steps =
                    listOf(
                        StepDto(text = "I", distance = 1000.0, pace = pace(388.0, 394.0)),
                        StepDto(text = "jog", duration = 180.0, intensity = "rest"),
                    ),
            ),
        )

    private fun workoutDtos() =
        workouts.map { w -> WorkoutDto(w.id, FOLDER, w.day, w.name, w.description, "Run", WorkoutDocDto(steps = w.steps)) }

    private fun dateOf(w: W) = PLAN_START.plusDays(w.day.toLong())

    /** The plan's workouts, and an injury from Saturday to Tuesday that crosses a week row and dims its workouts. */
    private fun events() =
        workouts.map { w -> EventDto(5000L + w.day, "WORKOUT", "${dateOf(w)}T00:00:00", w.name, FOLDER, w.id) } +
            EventDto(
                9001,
                "INJURED",
                "${INJURY_START}T00:00:00",
                "Calf strain",
                endDateLocal = "${INJURY_START.plusDays(INJURY_DAYS)}T00:00:00",
                description = "Tight left calf after the long run; physio on Monday.",
            )

    /** Twelve weeks of history before the plan, then the plan's completed workouts (one missed). */
    private fun activities(): List<ActivityDto> {
        val rnd = Random(7)
        val runs = mutableListOf<ActivityDto>()
        var date = today.minusWeeks(12)
        var n = 0
        while (date < PLAN_START) {
            if (date.dayOfWeek.value in listOf(2, 3, 4, 6, 7) && rnd.nextInt(10) < 8) {
                val sunday = date.dayOfWeek.value == 7
                val miles = if (sunday) 9.0 + rnd.nextDouble(3.0) else 4.0 + rnd.nextDouble(3.0)
                runs += run("h${n++}", date, if (sunday) "Long run" else "Easy run", miles, 535 + rnd.nextInt(40), null)
            }
            date = date.plusDays(1)
        }
        workouts.filter { dateOf(it) < today && dateOf(it) != PLAN_START.plusDays(3) }.forEach { w ->
            val pace = if (w.name.contains("T") || w.name.contains("I")) 465 else 540 + rnd.nextInt(30)
            runs += run("p${w.day}", dateOf(w), w.name, w.miles * (0.97 + rnd.nextDouble(0.06)), pace, 5000L + w.day)
        }
        return runs
    }

    private fun run(
        id: String,
        date: LocalDate,
        name: String,
        miles: Double,
        paceSecPerMi: Int,
        paired: Long?,
    ): ActivityDto {
        val seconds = (miles * paceSecPerMi).toInt()
        return ActivityDto(
            id = id,
            startDateLocal = "${date}T07:00:00",
            type = "Run",
            distance = miles * METERS_PER_MILE,
            movingTime = seconds,
            elapsedTime = seconds + 60,
            pairedEventId = paired,
            name = name,
            averageHeartrate = 130.0 + (600 - paceSecPerMi) / 3,
        )
    }

    /** Wellness records are free-form JSON keyed by field name, so they are built as JSON objects. */
    private fun wellnessJson(): String {
        val rnd = Random(3)
        val days = 12 * 7
        return JsonArray(
            (0 until days).map { i ->
                buildJsonObject {
                    put("id", today.minusDays((days - 1 - i).toLong()).toString())
                    put("hrv", Math.round(54.0 + rnd.nextDouble(10.0)))
                    put("restingHR", 46 + rnd.nextInt(5))
                    put("sleepSecs", 24_000 + rnd.nextInt(6000))
                }
            },
        ).toString()
    }

    private companion object {
        const val TEMPO_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\n2x\n- 15m 7:05-7:15/mi Pace T\n- 3m jog\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val INTERVAL_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\n5x\n- 1km 6:28-6:34/mi Pace I\n- 3m jog\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val OWNER = "i100001"
        const val COACHED_A = "i100002"
        const val COACHED_B = "i100003"
        val NAMES = mapOf(OWNER to "Alex Rivera", COACHED_A to "Jordan Kim", COACHED_B to "Priya Nair")
        const val FOLDER = 7L
        const val PLAN_NAME = "Spring Half"
        const val WEEKS = 16
        val PLAN_START: LocalDate = LocalDate.of(2026, 11, 30)
        val INJURY_START: LocalDate = LocalDate.of(2026, 12, 12)
        const val INJURY_DAYS = 4L

        /** A frame's length; also the real time each frame waits for intervals.icu fakes answering on other threads. */
        const val FRAME_MS = 16L

        /** Frames in a row with nothing loading or drawing before a screen counts as settled. */
        const val SETTLED_FRAMES = 6
        const val MAX_FRAMES = 600L
    }
}
