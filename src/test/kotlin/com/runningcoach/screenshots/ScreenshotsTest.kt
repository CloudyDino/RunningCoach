package com.runningcoach.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CalendarWorkoutEditService
import com.runningcoach.app.CreateResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.WrittenObject
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.ActivityDetailDto
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.StepDto
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.Rule
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TrainingLoad
import com.runningcoach.domain.TrainingLoadCalibration
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.Zone
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.wireText
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.AcceptResultView
import com.runningcoach.ui.AddedWorkouts
import com.runningcoach.ui.App
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.CalendarHolder
import com.runningcoach.ui.CalendarScreen
import com.runningcoach.ui.ChipWorkout
import com.runningcoach.ui.ConnectionFooter
import com.runningcoach.ui.CreateResultView
import com.runningcoach.ui.DayChange
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.FitnessProjectionView
import com.runningcoach.ui.FormDisplay
import com.runningcoach.ui.KeyPress
import com.runningcoach.ui.LocalFormAsPercent
import com.runningcoach.ui.LocalWindowWidth
import com.runningcoach.ui.NEW_PLAN_REPLACES
import com.runningcoach.ui.PlanPreview
import com.runningcoach.ui.ReplaceReview
import com.runningcoach.ui.ReplaceReviewSheet
import com.runningcoach.ui.STALE_DELETE
import com.runningcoach.ui.ShortcutRouter
import com.runningcoach.ui.TimeOffHolder
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.fitnessFigure
import com.runningcoach.ui.formFigure
import com.runningcoach.ui.testCalendarHolder
import com.runningcoach.ui.theme.DarkScheme
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.ext
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaDayOfWeek
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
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
import java.time.temporal.ChronoUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
        // The athlete switcher open, each athlete with this week's line and flag (SPEC AC 101, 102).
        var menuOpen = false
        render(
            "dark-1440-switcher",
            1440,
            960,
            "DARK",
            AppTab.DASHBOARD,
            steps = listOf { it.click(it.bounds(NAMES.getValue(OWNER)).center) },
            // A coached athlete's name shows only in the open menu.
            inspect = { menuOpen = it.has("Manage athletes…") && it.has(NAMES.getValue(COACHED_A)) },
        )
        assertTrue(menuOpen)
        val launch = render("dark-1440-launch", 1440, 960, "DARK", AppTab.DASHBOARD, settle = false)
        // The scene's system theme is light, so a dark ground on the first frame is the saved theme's (SPEC AC 103).
        assertEquals(DarkScheme.background.toArgb(), Bitmap.makeFromImage(launch).getColor(1, 1))
    }

    @Test
    fun `render percent form on the dashboard`() {
        render(
            "percent-dashboard",
            1440,
            960,
            "DARK",
            AppTab.DASHBOARD,
            formDisplay = FormDisplay.PERCENT_OF_FITNESS,
            inspect = { scene ->
                assertTrue(scene.has("−14%"))
                assertTrue(scene.has("Optimal"))
            },
        )
    }

    /** The shared menu with its header, tint and divider (AC 100), Inset rows (AC 124) and the footer per status (AC 125). */
    @Test
    fun `render the shared components in both themes`() {
        for (theme in ThemeMode.entries.filter { it != ThemeMode.SYSTEM }) {
            renderComponent("${theme.name.lowercase()}-components", 720, 640, theme) {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.pane)) {
                    Column(Modifier.width(236.dp).background(ext.sidebar).padding(Spacing.ml)) {
                        ConnectionStatus.entries.forEach { ConnectionFooter(it, rail = false) }
                    }
                    Column(Modifier.width(64.dp).background(ext.sidebar), horizontalAlignment = Alignment.CenterHorizontally) {
                        ConnectionStatus.entries.forEach { ConnectionFooter(it, rail = true) }
                    }
                    Column(Modifier.width(360.dp), verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
                        Inset { Text("4 mi @ E 8:50-9:40 /mi · 6 × 20 s strides, walk back", style = DataStyles.text) }
                        Inset(onClick = {}) {
                            Text("Ease Thursday's tempo to 2 × 12 min", style = MaterialTheme.typography.bodyMedium)
                            Muted("Quality volume 22% over plan · actionable")
                        }
                        Box {
                            Muted("Athlete switcher menu")
                            AppMenu(expanded = true, onDismiss = {}, header = "Athletes") {
                                NAMES.forEach { (id, name) -> MenuRow(name, {}, selected = id == OWNER, subtitle = "Coached") }
                                MenuDivider()
                                MenuAction("Manage athletes…", {})
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The calendar header puts ‹, › and Today right after the title and the plan picker at the far right (SPEC AC 111).
     * Docked, the drawer opens on today's workout; overlaid, a chip opens it with its profile and steps (SPEC AC 109).
     * CalendarDrawerKeyTest checks that Esc closes the overlaid drawer (SPEC AC 112).
     */
    @Test
    fun `render the calendar drawer and check the header order`() {
        render("dark-1440-calendar-drawer", 1440, 960, "DARK", AppTab.CALENDAR) { scene ->
            val x = listOf("December 2026", "Previous month", "Next month", "Today", "Refresh", PLAN_NAME).map { scene.bounds(it).left }
            assertEquals(x.sorted(), x)
            // Today sits by the title; the picker is pinned to the page's right edge, past the stretch.
            assertTrue(scene.bounds("Today").right < scene.bounds("Refresh").left - CALENDAR_HEADER_GAP)
            assertTrue(scene.bounds("Show workout text").width > 0)
        }
        var open = false
        render(
            "dark-960-calendar-overlay",
            960,
            900,
            "DARK",
            AppTab.CALENDAR,
            steps = listOf({ it.click(it.bounds(TEMPO).center) }),
            inspect = { open = it.has("Close") },
        )
        assertTrue(open)
        // The done threshold session ran its reps fast: its chip and drawer say so with a warning triangle.
        var offTarget = false
        render(
            "light-1440-calendar-offtarget",
            1440,
            960,
            "LIGHT",
            AppTab.CALENDAR,
            steps = listOf({ it.click(it.bounds(TEMPO).center) }),
            inspect = { offTarget = it.has("12 s/mi fast") && it.has("Off target: 12 s/mi fast") },
        )
        assertTrue(offTarget)
    }

    @Test
    fun `render a planned non-run workout with its duration in place of distance`() {
        val text = "- Strength 35m"
        val strength =
            EventDto(
                id = 8504,
                category = "WORKOUT",
                startDateLocal = "${today}T00:00:00",
                name = "Strength",
                description = text,
                type = "WeightTraining",
                distance = 0.0,
                workoutDoc = IcuText.docDto(text),
            )
        renderCalendar("dark-1440-calendar-strength-duration", emptyMap(), listOf(strength)) { holder ->
            val entry =
                holder.state.value.weeks
                    .flatMap { week -> week.days.flatMap { it.entries } }
                    .single { it.event?.id == strength.id }
            holder.select(entry)
        }
    }

    /**
     * The plan form once its auto preview has run (SPEC AC 114): with no Preview button and nothing touched yet, no field
     * shows an error; the preview card's checklist says the race date is still needed, and so does the line by its
     * disabled Create buttons. The other captures settle before that preview's delay is up; this one settles until the
     * preview has said so.
     */
    @Test
    fun `render the plan form after its auto preview`() {
        val told = { scene: ImageComposeScene -> scene.has("Add a race date to create the plan.") }
        var shown = false
        var quiet = false
        for (theme in listOf("DARK", "LIGHT")) {
            render(
                "${theme.lowercase()}-1440-generate-auto-preview",
                1440,
                960,
                theme,
                AppTab.GENERATE,
                until = told,
                inspect = {
                    shown = told(it)
                    quiet = !it.has(PlanRequestValidator.RACE_DATE_MISSING) && !it.has("Enter a plan name.")
                },
            )
            assertTrue(shown)
            assertTrue(quiet)
        }
    }

    /** ⌘/ opens the keyboard shortcut list over the page, and the header shows its hint (DESIGN "Keyboard shortcuts"). */
    @Test
    fun `render the keyboard shortcut list`() {
        for (theme in listOf("DARK", "LIGHT")) {
            val router = ShortcutRouter()
            var open = false
            render(
                "${theme.lowercase()}-1440-shortcuts",
                1440,
                960,
                theme,
                AppTab.GENERATE,
                shortcuts = router,
                steps = listOf { router.press(KeyPress(Key.Slash, command = true)) },
                inspect = { open = it.has("Keyboard shortcuts") && it.has("Refresh this page") },
            )
            assertTrue(open)
        }
    }

    /**
     * The plan form with Base building picked on the plan-type selector (SPEC AC 104, 106): its own fields, the ceiling
     * labelled "Target weekly volume", and the preview its auto preview builds without a race date, from a 10K entered
     * by hand as the anchor.
     */
    @Test
    fun `render the plan form with Base building selected and its preview`() {
        var shown = false
        render(
            "dark-1440-generate-base",
            1440,
            960,
            "DARK",
            AppTab.GENERATE,
            ownerSettings =
                AthleteSettings(
                    manualRaceResults = listOf(ManualRaceRecord("${today.minusWeeks(3)}", TEN_K_M, MANUAL_TEN_K_SEC)),
                ),
            steps = listOf { it.click(it.bounds("Base building").center) },
            // The auto preview builds after its delay, on the scene's thread: settle until it is on screen.
            until = { !it.has(PREVIEW_PLACEHOLDER) },
            inspect = { shown = it.has("Target weekly volume") && it.has("Weeks") && !it.has(PREVIEW_PLACEHOLDER) },
        )
        assertTrue(shown)
    }

    /**
     * An actionable Away card on a plan built here (SPEC AC 62, 69, 214): a week's away period, its diff, the goal line,
     * the one line of what Apply rewrites in intervals.icu, read as the card was built, and Apply, below the advisory card
     * of the calendar's family trip.
     * Wide, the diff has a Date, Now and Proposed column; below the Medium width each row stacks Now above Proposed.
     */
    @Test
    fun `render an actionable Away card`() {
        val record =
            PlanRecord(
                FOLDER,
                OWNER,
                OWNER,
                "DANIELS",
                raceDate = "${PLAN_START.plusWeeks(WEEKS.toLong()).minusDays(1)}",
                raceDistanceMeters = HALF_MARATHON_M,
                requestedStartDate = "$PLAN_START",
                runsPerWeek = 5,
                goalTimeSec = HALF_GOAL_SEC,
            )
        for ((width, stacked) in listOf(1440 to false, 720 to true)) {
            var shown = false
            var columns = false
            render(
                "dark-$width-suggestions-away",
                width,
                AWAY_CARD_HEIGHT,
                "DARK",
                AppTab.SUGGESTIONS,
                ownerSettings = AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("$AWAY_FIRST", "${AWAY_FIRST.plusDays(6)}"))),
                plans = mapOf("$FOLDER" to record),
                // The trip's row opens to its Away card, then the away period's, each its first row still closed.
                steps = listOf({ it.click(it.bounds("Review").center) }, { it.click(it.bounds("Review").center) }),
                inspect = { scene ->
                    shown = scene.has("21–27 Dec") && scene.has("Apply") && scene.nodes().any { n -> n.labels().any { REWRITES in it } }
                    columns = scene.has("Date")
                },
            )
            assertTrue(shown, "$width")
            // The Date column's header, or none with each row stacked.
            assertEquals(!stacked, columns, "$width")
        }
    }

    /**
     * The Away card's Apply sends the write at once, with no review sheet in between (SPEC AC 69): the first write is the
     * new folder's POST. The synthetic server answers no write, so the card's receipt shows the refusal.
     */
    @Test
    fun `render the Away card after Apply, which writes with no review sheet`() {
        val record =
            PlanRecord(
                FOLDER,
                OWNER,
                OWNER,
                "DANIELS",
                raceDate = "${PLAN_START.plusWeeks(WEEKS.toLong()).minusDays(1)}",
                raceDistanceMeters = HALF_MARATHON_M,
                requestedStartDate = "$PLAN_START",
                runsPerWeek = 5,
                goalTimeSec = HALF_GOAL_SEC,
            )
        var sheet = true
        var posted = false
        render(
            "dark-1440-suggestions-away-applied",
            1440,
            AWAY_CARD_HEIGHT,
            "DARK",
            AppTab.SUGGESTIONS,
            ownerSettings = AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("$AWAY_FIRST", "${AWAY_FIRST.plusDays(6)}"))),
            plans = mapOf("$FOLDER" to record),
            steps =
                listOf(
                    { it.click(it.bounds("Review").center) },
                    { it.click(it.bounds("Review").center) },
                    { it.click(it.bounds("Apply").center) },
                ),
            until = { it.mentions("Nothing was created.") },
            normalize = { scene, settleScene ->
                repeat(2) {
                    if (scene.has("Hide")) {
                        scene.click(scene.bounds("Hide").center)
                        settleScene()
                    }
                }
            },
            inspect = { scene ->
                sheet = scene.nodes().any { n -> n.labels().any { "review before applying" in it } }
                assertFalse(scene.has("Hide"))
            },
            after = { server, _ -> posted = server.writes().firstOrNull()?.path == "/athlete/$OWNER/folders" },
        )
        assertFalse(sheet)
        assertTrue(posted)
    }

    /**
     * The Dashboard with the applied half's record, so the season strip counts down to its race, wide and compressed, in
     * both themes; the check is the race date the strip names, its dimmed down weeks being DashboardFiguresTest's.
     */
    @Test
    fun `render the dashboard's season strip`() {
        val record = realignable.copy(downWeekIndexes = listOf(3, 7, 11))
        for (theme in listOf("DARK", "LIGHT")) {
            for ((width, height) in listOf(1440 to 1400, 720 to 2400)) {
                var shown = false
                render(
                    "${theme.lowercase()}-$width-dashboard-season",
                    width,
                    height,
                    theme,
                    AppTab.DASHBOARD,
                    plans = mapOf("$FOLDER" to record),
                    until = { it.has("READINESS · LAST 7 DAYS") },
                    inspect = { shown = it.has(if (width == 1440) "Sun 21 Mar 2027" else "Sun 21 Mar") },
                )
                assertTrue(shown, "$theme $width")
            }
        }
    }

    /**
     * The Dashboard's Fitness card with the fixture athlete's synthetic fitness and fatigue and two weeks intervals.icu
     * projects, at each width in both themes: the day, today's form, fitness and fatigue, and the chart's last projected
     * figures, which its end labels show.
     */
    @Test
    fun `render the dashboard's Fitness card`() {
        val (ctl, atl) = syntheticFitness().getValue(today)
        val (endCtl, endAtl) = syntheticFitness().getValue(today.plusDays(PROJECTED_DAYS))
        for (theme in listOf("DARK", "LIGHT")) {
            for ((width, height) in listOf(1440 to FITNESS_HEIGHT_WIDE, 960 to FITNESS_HEIGHT_NARROW, 720 to FITNESS_HEIGHT_NARROW)) {
                var shown = false
                render(
                    "${theme.lowercase()}-$width-dashboard-fitness",
                    width,
                    height,
                    theme,
                    AppTab.DASHBOARD,
                    until = { it.has("Today · Wed 9 Dec") },
                    inspect = {
                        shown = it.has(formFigure(ctl - atl)) &&
                            it.has("Fitness ${fitnessFigure(ctl)} · Fatigue ${fitnessFigure(atl)}") &&
                            it.mentions("projected: Fitness ${fitnessFigure(endCtl)} · Fatigue ${fitnessFigure(endAtl)}")
                    },
                )
                assertTrue(shown, "$theme $width")
            }
        }
    }

    /** The applied half-marathon plan's record as the plan builder writes it, so it can be realigned (SPEC AC 226). */
    private val realignable =
        PlanRecord(
            FOLDER,
            OWNER,
            OWNER,
            "DANIELS",
            raceDate = "${PLAN_START.plusWeeks(WEEKS.toLong()).minusDays(1)}",
            raceDistanceMeters = HALF_MARATHON_M,
            requestedStartDate = "$PLAN_START",
            runsPerWeek = 5,
            peakCeiling = REALIGN_CEILING_MILES * METERS_PER_MILE,
            goalTimeSec = HALF_GOAL_SEC,
            runDays = listOf("TUESDAY", "WEDNESDAY", "THURSDAY", "SATURDAY", "SUNDAY"),
            longRunDay = "SUNDAY",
        )

    /** The anchor a realigned plan is paced from: a 10K entered by hand. */
    private val anchored =
        AthleteSettings(manualRaceResults = listOf(ManualRaceRecord("${today.minusWeeks(3)}", TEN_K_M, MANUAL_TEN_K_SEC)))

    /**
     * The Plan screen's Realign action and the Realign card it opens (SPEC AC 134, 144, 146, 226): the race date to edit,
     * the week-by-week diff, the notes, the one line of what Apply rewrites in intervals.icu, and Apply.
     */
    @Test
    fun `render the Plan screen's Realign action and its card`() {
        var shown = false
        render(
            "dark-1440-generate-realign",
            1440,
            REALIGN_HEIGHT,
            "DARK",
            AppTab.GENERATE,
            ownerSettings = anchored,
            plans = mapOf("$FOLDER" to realignable),
            steps =
                listOf(
                    { it.click(it.bounds("Realign").center) },
                    { it.sendPointerEvent(PointerEventType.Move, Offset.Zero) },
                ),
            until = { it.has("Race date") && it.nodes().any { n -> n.labels().any { REWRITES in it } } },
            inspect = { shown = it.has("Race date") && it.has("BIGGEST CHANGES") && it.has("Apply") },
        )
        assertTrue(shown)
    }

    /**
     * The Realign card in Suggestions, opened from an Away card whose return runs into the taper (SPEC AC 77): the Away
     * card's later-race note and Realign action, then the card.
     */
    @Test
    fun `render the Realign card opened from an Away card`() {
        var shown = false
        render(
            "dark-1440-suggestions-realign",
            1440,
            REALIGN_HEIGHT,
            "DARK",
            AppTab.SUGGESTIONS,
            ownerSettings =
                anchored.copy(awayPeriods = listOf(AwayPeriodRecord("$TAPER_AWAY_FIRST", "${TAPER_AWAY_FIRST.plusDays(9)}"))),
            plans = mapOf("$FOLDER" to realignable),
            // The trip's and the away period's rows open to their cards; the away period's Realign action opens the card.
            steps =
                listOf(
                    { it.click(it.bounds("Review").center) },
                    { it.click(it.bounds("Review").center) },
                    { it.click(it.bounds("Realign").center) },
                ),
            until = { it.has("Race date") },
            inspect = { shown = it.has("Race date") && it.nodes().any { n -> n.labels().any { "consider a later race" in it } } },
        )
        assertTrue(shown)
    }

    /**
     * The Suggestions triage list on a plan built here (DESIGN "Suggestions"): the write rule, the filter row, the Away and
     * Volume groups with several trims as one row, and the advisory rest under "For information"; wide and narrow, in
     * both themes. The Realign card's chart is captured light and narrow too.
     */
    @Test
    fun `render the grouped suggestions and the Realign chart`() {
        for (theme in listOf("DARK", "LIGHT")) {
            for ((width, height) in listOf(1440 to AWAY_CARD_HEIGHT, 720 to AWAY_CARD_HEIGHT)) {
                var grouped = false
                render(
                    "${theme.lowercase()}-$width-suggestions-grouped",
                    width,
                    height,
                    theme,
                    AppTab.SUGGESTIONS,
                    ownerSettings = anchored.copy(awayPeriods = listOf(AwayPeriodRecord("$AWAY_FIRST", "${AWAY_FIRST.plusDays(6)}"))),
                    plans = mapOf("$FOLDER" to realignable),
                    inspect = { grouped = it.has("To review") && it.has("Away periods") },
                )
                assertTrue(grouped, "$theme $width")
            }
        }
        // J twice focuses the second row, and A opens that row's card, and only it, to review; nothing is written.
        val router = ShortcutRouter()
        var reviewing = false
        var written = true
        render(
            "dark-1440-suggestions-keys",
            1440,
            AWAY_CARD_HEIGHT,
            "DARK",
            AppTab.SUGGESTIONS,
            ownerSettings = anchored.copy(awayPeriods = listOf(AwayPeriodRecord("$AWAY_FIRST", "${AWAY_FIRST.plusDays(6)}"))),
            plans = mapOf("$FOLDER" to realignable),
            shortcuts = router,
            steps =
                listOf(
                    { router.press(KeyPress(Key.J)) },
                    { router.press(KeyPress(Key.J)) },
                    { router.press(KeyPress(Key.A)) },
                ),
            inspect = { scene ->
                val focused = scene.focusedRow()
                reviewing = scene.nodes().count { "Copy for AI" in it.labels() } == 1 &&
                    focused != null &&
                    descendants(focused).any { "Copy for AI" in it.labels() }
            },
            after = { server, _ -> written = server.writes().isNotEmpty() },
        )
        assertTrue(reviewing)
        assertFalse(written)
        for ((name, width, theme) in listOf(Triple("light-1440", 1440, "LIGHT"), Triple("dark-720", 720, "DARK"))) {
            var charted = false
            render(
                "$name-generate-realign",
                width,
                REALIGN_HEIGHT,
                theme,
                AppTab.GENERATE,
                ownerSettings = anchored,
                plans = mapOf("$FOLDER" to realignable),
                steps =
                    listOf(
                        { it.click(it.bounds("Realign").center) },
                        { it.sendPointerEvent(PointerEventType.Move, Offset.Zero) },
                    ),
                until = { it.has("Race date") && it.nodes().any { n -> n.labels().any { REWRITES in it } } },
                inspect = { charted = it.has("BIGGEST CHANGES") },
            )
            assertTrue(charted, name)
        }
    }

    /**
     * An athlete with no plan applied and a week an outside AI tool put on the calendar (DOMAIN "Calendar workouts"): the
     * Suggestions page's note that method-specific checks don't apply, the workout it couldn't read, the fixes under
     * Calendar workouts with one card open, and the Dashboard's summary of them.
     */
    @Test
    fun `render the suggestions for calendar workouts with no plan applied`() {
        for ((name, width, theme) in listOf(
            Triple("dark-1440", 1440, "DARK"),
            Triple("light-1440", 1440, "LIGHT"),
            Triple("dark-720", 720, "DARK"),
        )) {
            var shown = false
            render(
                "$name-suggestions-calendar",
                width,
                AWAY_CARD_HEIGHT,
                theme,
                AppTab.SUGGESTIONS,
                ownerSettings = anchored,
                events = aiWeek(),
                applied = false,
                steps = listOf { it.click(it.bounds("Review").center) },
                inspect = {
                    shown = it.has("Calendar workouts") &&
                        it.has("Accept") &&
                        it.mentions("Not part of a plan") &&
                        it.mentions("Couldn't read 1 calendar workout")
                },
            )
            assertTrue(shown, name)
        }
        var summarised = false
        render(
            "dark-1440-dashboard-calendar",
            1440,
            960,
            "DARK",
            AppTab.DASHBOARD,
            ownerSettings = anchored,
            events = aiWeek(),
            applied = false,
            inspect = { summarised = it.mentions("calendar workout") },
        )
        assertTrue(summarised)
    }

    /**
     * The same AI week, every run read, with two more easy runs, so it is over the athlete's weekly limit (DOMAIN "§6 rule 1"): its one
     * week card, opened, lists each workout it shortens with its cut and the week total, and Accept writes them all.
     */
    @Test
    fun `render a calendar week over its limit with its week card open`() {
        val e = DanielsMethod().bands(Vdot.vdot(TEN_K_M, MANUAL_TEN_K_SEC)).e.wireText()
        val monday = today.plusWeeks(1).with(DayOfWeek.MONDAY.toJavaDayOfWeek())
        val extra =
            listOf(0 to 8010L, 2 to 8012L).map { (day, id) ->
                val text = "- Easy 7mi $e Pace"
                EventDto(
                    id,
                    "WORKOUT",
                    "${monday.plusDays(day.toLong())}T00:00:00",
                    "Easy Run",
                    description = text,
                    type = "Run",
                    workoutDoc = IcuText.docDto(text, bothAmounts = true),
                )
            }
        for ((name, width, theme) in listOf(Triple("dark-1440", 1440, "DARK"), Triple("light-720", 720, "LIGHT"))) {
            var shown = false
            render(
                "$name-suggestions-calendar-week",
                width,
                AWAY_CARD_HEIGHT,
                theme,
                AppTab.SUGGESTIONS,
                ownerSettings = anchored,
                // Without its unreadable recovery run, as a week is judged for volume only once every run in it is read.
                events = aiWeek().filterNot { it.name == "Recovery Run" } + extra,
                applied = false,
                steps = listOf { it.click(it.bounds("Review").center) },
                inspect = { shown = it.mentions("scheduled,") && it.has("Accept") && it.mentions("Week total") },
            )
            assertTrue(shown, name)
        }
    }

    /**
     * Next week's runs from an outside AI tool, as their own calendar events with no plan link: an easy run on the family
     * trip, a tempo then an interval session on consecutive days, a recovery run with no steps to read, an easy run paced
     * well beyond the athlete's 48:30 10K, and a long run past their recent longest.
     */
    private fun aiWeek(): List<EventDto> {
        val bands = DanielsMethod().bands(Vdot.vdot(TEN_K_M, MANUAL_TEN_K_SEC))
        val e = bands.e.wireText()
        val t = checkNotNull(bands.t).wireText()
        val i = checkNotNull(bands.i).wireText()
        val monday = today.plusWeeks(1).with(DayOfWeek.MONDAY.toJavaDayOfWeek())
        val week =
            listOf(
                Triple(1, "Easy Run", "Keep it conversational.\n\n- Easy 5mi $e Pace"),
                Triple(2, "Tempo Run", "- Warm up 2mi $e Pace\n- Tempo 4mi $t Pace\n- Cool down 1.5mi $e Pace"),
                Triple(
                    3,
                    "Intervals",
                    "- Warm up 2mi $e Pace\n\n5x\n- Interval 1km $i Pace\n- Jog 3m 15:00/mi-20:00/mi Pace intensity=rest\n\n- Cool down 1.5mi $e Pace",
                ),
                Triple(4, "Recovery Run", "Easy 30 minutes by feel."),
                Triple(5, "Easy Run", "- Easy 6mi 7:20/mi-7:40/mi Pace"),
                Triple(6, "Long Run", "- Long 16mi $e Pace"),
            )
        return week.map { (day, name, text) ->
            val doc = IcuText.docDto(text, bothAmounts = true).takeIf { it.steps.isNotEmpty() }
            EventDto(
                8000L + day,
                "WORKOUT",
                "${monday.plusDays(day.toLong())}T00:00:00",
                name,
                description = text,
                type = "Run",
                workoutDoc = doc,
            )
        }
    }

    /**
     * The review sheet the plan builder's replace raises before anything is written (DESIGN "Review before writing"), and
     * the receipts after a plan write and an Accept, in both themes, wide and narrow.
     */
    @Test
    fun `render the review sheet and the receipts`() {
        val info = ReplaceInfo(PLAN_NAME, REPLACED_COUNT, today.plusDays(1).toKotlinLocalDate())
        val chip = { title: String, zone: Zone -> ChipWorkout(title, zone) }
        val days =
            listOf(
                DayChange("Thu 10 Dec", listOf(chip("Easy 4.0 mi", Zone.E)), listOf(chip("Easy 4.6 mi + 6 Strides", Zone.E))),
                DayChange("Sat 12 Dec", listOf(chip("5 × 1 km I", Zone.I)), emptyList()),
                DayChange("Tue 15 Dec", listOf(chip("Easy 4.0 mi + strides", Zone.E)), listOf(chip("Easy 5.2 mi", Zone.E))),
                DayChange("Wed 16 Dec", listOf(chip("2 × 15 min T", Zone.T)), listOf(chip("Easy 5.2 mi", Zone.E))),
                DayChange("Sat 19 Dec", listOf(chip("5 × 1 km I", Zone.I)), listOf(chip("5 × 400 m R", Zone.R))),
            )
        val review =
            ReplaceReview(
                athleteName = NAMES.getValue(OWNER),
                adds = AddedWorkouts(ADDED_COUNT, today.plusDays(1).toKotlinLocalDate(), LocalDate.of(2027, 3, 21).toKotlinLocalDate()),
                goal = HALF_GOAL_SEC to HALF_GOAL_SEC + GOAL_MOVE_SEC,
                days = days,
            )
        val report = VerificationReport(listOf(CheckResult("Weekly volume within the ceiling", CheckStatus.PASS, "")))
        val created =
            CreateResult.Success(FOLDER + 1, List(ADDED_COUNT) { it.toLong() }, applied = true, report = report, folderName = PLAN_NAME)
        val accepted =
            AcceptResult.Success(
                listOf(WrittenObject(WrittenObject.WORKOUT, "1001"), WrittenObject(WrittenObject.EVENT, "9001")),
                report,
            )
        // The sheet lists the first four replaced days, then every one on Show all, before anything is written.
        var firstFour = false
        var allFive = false
        renderComponent(
            "dark-1000-review-sheet-all-days",
            1000,
            900,
            ThemeMode.DARK,
            steps = listOf { it.click(it.bounds("Show all").center) },
            before = { scene ->
                firstFour =
                    scene.has("Showing 4 of 5 replaced days") &&
                    days.take(4).all { scene.has(it.label) } &&
                    !scene.has("Sat 19 Dec")
            },
            inspect = { scene -> allFive = scene.has("Showing 5 of 5 replaced days") && days.all { scene.has(it.label) } },
        ) {
            ReplaceReviewSheet(info, NEW_PLAN_REPLACES, review, {}, {})
        }
        assertTrue(firstFour)
        assertTrue(allFive)
        for (theme in ThemeMode.entries.filter { it != ThemeMode.SYSTEM }) {
            for ((width, height) in listOf(1000 to 760, 420 to 1000)) {
                renderComponent("${theme.name.lowercase()}-$width-review-sheet", width, height, theme) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                        ReplaceReviewSheet(info, NEW_PLAN_REPLACES, review, {}, {})
                    }
                }
                renderComponent("${theme.name.lowercase()}-$width-receipts", width, height / 2, theme) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                        CreateResultView(created, NAMES.getValue(OWNER), info) {}
                        AcceptResultView(accepted, NAMES.getValue(OWNER)) {}
                    }
                }
            }
        }
    }

    /**
     * A Race plan prefilled from a marathon on the calendar seven weeks out, with the readiness note that the weeks are
     * too few to be ready to finish it and when the race could be instead (SPEC AC 159, 160, 204).
     */
    @Test
    fun `render a race plan with its readiness note`() {
        val noted = { scene: ImageComposeScene -> scene.nodes().any { n -> n.labels().any { READINESS_TEXT in it } } }
        var shown = false
        render(
            "dark-1440-generate-readiness",
            1440,
            960,
            "DARK",
            AppTab.GENERATE,
            events = listOf(EventDto(9100, "RACE_A", "${READINESS_RACE}T00:00:00", "City Marathon", type = "Run", distance = MARATHON_M)),
            until = noted,
            inspect = { shown = noted(it) },
        )
        assertTrue(shown)
    }

    /**
     * Settings → Time off and injuries listing the calendar's holiday from intervals.icu, an Unavailable and a Limited
     * away period with their notes and a resolved injury report, each with Edit and Delete (SPEC AC 5, 6, 204; availability
     * SPEC AC 59–63).
     */
    @Test
    fun `render time off and injuries in Settings`() {
        var shown = false
        render(
            "dark-1440-settings-time-off",
            1440,
            960,
            "DARK",
            AppTab.SETTINGS,
            ownerSettings =
                AthleteSettings(
                    awayPeriods = AWAY_PERIODS,
                    injuryReports = listOf(InjuryReportRecord("2026-11-02", "Sore heel", resolvedOn = "2026-11-06")),
                ),
            inspect = { scene ->
                shown =
                    listOf(
                        "Time off and injuries",
                        TimeOffHolder.ADD_FROM_CALENDAR,
                        "Holiday · Sat 12 Dec 2026 – Tue 15 Dec 2026",
                        "Visiting family; no running",
                        "Limited · ≤ 45 min · This app",
                        "Unavailable · This app",
                        "Unavailable · intervals.icu",
                        "Resolved Fri 6 Nov 2026 · This app",
                    ).all { scene.has(it) }
            },
        )
        assertTrue(shown)
    }

    /**
     * Settings → Time off and injuries with entries that ended more than 90 days ago: current and upcoming first, then the
     * past 90 days, each under its heading, and the older ones behind "Show older (2)"; then the same list with them shown.
     */
    @Test
    fun `render time off with older entries collapsed and shown`() {
        val settings =
            AthleteSettings(
                awayPeriods = AWAY_PERIODS.take(1),
                injuryReports =
                    listOf(
                        InjuryReportRecord("2026-11-02", "Sore heel", resolvedOn = "2026-11-06"),
                        InjuryReportRecord("2026-06-01", "Shin splints", resolvedOn = "2026-06-20"),
                        InjuryReportRecord("2025-10-05", "Tight calf", resolvedOn = "2025-10-18"),
                    ),
            )
        for (shownOlder in listOf(false, true)) {
            var shown = false
            render(
                if (shownOlder) "dark-1440-settings-time-off-older-shown" else "dark-1440-settings-time-off-older",
                1440,
                960,
                "DARK",
                AppTab.SETTINGS,
                ownerSettings = settings,
                steps = if (shownOlder) listOf { it.click(it.bounds(TimeOffHolder.olderToggle(2, false)).center) } else emptyList(),
                inspect = { scene ->
                    shown =
                        listOf(
                            TimeOffHolder.CURRENT_HEADING.uppercase(),
                            TimeOffHolder.RECENT_HEADING.uppercase(),
                            TimeOffHolder.olderToggle(2, shownOlder),
                            "Resolved Fri 6 Nov 2026 · This app",
                        ).all { scene.has(it) } &&
                        scene.has("Resolved Sat 20 Jun 2026 · This app") == shownOlder
                },
            )
            assertTrue(shown, "older shown: $shownOlder")
        }
    }

    /**
     * A December grid shading an away period from the preferences hatched, a LIMITED sick event with its cap and a NORMAL
     * holiday in the lighter tint, beside the UNAVAILABLE family trip (SPEC AC 20–22, 204).
     */
    @Test
    fun `render the calendar with an away period and LIMITED and NORMAL spans`() {
        val events =
            listOf(
                EventDto(
                    9101,
                    "SICK",
                    "2026-12-02T00:00:00",
                    "Head cold",
                    endDateLocal = "2026-12-05T00:00:00",
                    trainingAvailability = "LIMITED",
                    maxTrainingTime = LIMITED_CAP_SEC,
                ),
                EventDto(
                    9102,
                    "HOLIDAY",
                    "2026-12-18T00:00:00",
                    "Work trip",
                    endDateLocal = "2026-12-21T00:00:00",
                    trainingAvailability = "NORMAL",
                ),
            )
        for (theme in listOf("DARK", "LIGHT")) {
            var shown = false
            render(
                "${theme.lowercase()}-1440-calendar-availability",
                1440,
                960,
                theme,
                AppTab.CALENDAR,
                ownerSettings = AthleteSettings(awayPeriods = AWAY_PERIODS.take(1)),
                events = events,
                inspect = { scene ->
                    shown =
                        listOf(
                            "Away · Family visit",
                            "Sick · Head cold · Limited ≤ 30 min",
                            "Holiday · Family trip",
                            "Holiday · Work trip",
                        ).all { scene.has(it) }
                },
            )
            assertTrue(shown, theme)
        }
    }

    /**
     * The drawer's move of a workout (move SPEC AC 22–29, 65, 114): a move with no rule conflict; Sunday's long run moved
     * onto the family trip with its Unavailable day violation; the same with
     * "Accept deviation" checked and a reason; the next Sunday's long run moved into this week, whose long volume rule
     * label wraps (user feedback 2026-12-05); and a moved workout's accepted deviation line.
     */
    @Test
    fun `render the calendar's move preview, its violations, the accepted deviation and its line`() {
        val thursday = workouts.single { dateOf(it) == today.plusDays(1) }
        val sunday = workouts.single { dateOf(it) == today.plusDays(4) }
        val nextSunday = workouts.single { dateOf(it) == today.plusDays(11) }
        val record = PlanRecord(FOLDER, OWNER, OWNER, "DANIELS", requestedStartDate = PLAN_START.toString())
        val shots =
            listOf<Pair<String, suspend (CalendarHolder) -> Unit>>(
                "dark-1440-calendar-move-preview" to { holder ->
                    holder.select(holder.entryOf(thursday.id))
                    holder.chooseMoveDate(today.plusDays(2).toKotlinLocalDate())?.join()
                },
                "dark-1440-calendar-move-violation" to { holder ->
                    holder.select(holder.entryOf(sunday.id))
                    holder.chooseMoveDate(FAMILY_TRIP_START.plusDays(2).toKotlinLocalDate())?.join()
                },
                "dark-1440-calendar-move-deviation" to { holder ->
                    holder.select(holder.entryOf(sunday.id))
                    holder.chooseMoveDate(FAMILY_TRIP_START.plusDays(2).toKotlinLocalDate())?.join()
                    holder.setDeviationAccepted(true)
                    holder.setDeviationReason("Long run during the family trip; Thursday is my only free morning")
                },
            )
        for ((name, steps) in shots) {
            renderCalendar(name, mapOf("$FOLDER" to record)) { holder ->
                steps(holder)
                assertTrue(
                    holder.state.value.move
                        ?.preview != null,
                    name,
                )
                if (name != "dark-1440-calendar-move-preview") {
                    assertTrue(
                        holder.state.value.move
                            ?.preview
                            ?.check
                            ?.violations
                            ?.any { it.label == "Unavailable day" } == true,
                        name,
                    )
                }
            }
        }
        // Built under a 40 mi ceiling and 35 mi levels, both of which this week passes once the next Sunday's long run joins
        // it: the warning names both limits, too long for one line.
        val levels = WeekLevelsRecord(35 * METERS_PER_MILE, List(WEEKS) { 35 * METERS_PER_MILE })
        renderCalendar(
            "dark-1440-calendar-move-wrapped-tag",
            mapOf("$FOLDER" to record.copy(peakCeiling = 40 * METERS_PER_MILE, levels = levels)),
        ) { holder ->
            holder.select(holder.entryOf(nextSunday.id))
            holder.chooseMoveDate(today.plusDays(2).toKotlinLocalDate())?.join()
            val violations =
                holder.state.value.move
                    ?.preview
                    ?.check
                    ?.violations
                    .orEmpty()
            assertEquals(
                listOf("Weekly volume above the ceiling and the safe build rate"),
                violations.filter { it.label == Rule.R1.checkName }.map { it.problem },
                "${violations.map { it.problem }}",
            )
        }
        val accepted = AcceptedDeviationRecord(thursday.id, "${dateOf(thursday)}", "Back-to-back hard days", null, "Club run moved")
        renderCalendar("dark-1440-calendar-move-deviation-line", mapOf("$FOLDER" to record.copy(acceptedDeviations = listOf(accepted)))) {
            it.select(it.entryOf(thursday.id))
            assertEquals(
                MoveEntryStatus.Enabled,
                it.state
                    .first { s -> s.move?.status != null }
                    .move
                    ?.status,
            )
        }
    }

    private fun CalendarHolder.entryOf(workoutId: Long): DayEntry =
        state.value.weeks
            .flatMap { w -> w.days.flatMap { it.entries } }
            .single { it.workout?.id == workoutId }

    /**
     * A drag across empty day space with its days marked, and the span editor it opens with Limited 45 minutes and a note
     * (availability SPEC AC 2, 3, 10–12, 17).
     */
    @Test
    fun `render a range drag across the calendar and the span editor it opens`() {
        val first = today.plusDays(5)
        val last = today.plusDays(8)
        renderCalendar("dark-1440-calendar-range-drag", emptyMap()) { holder ->
            holder.startRange(first.toKotlinLocalDate())
            holder.rangeTo(last.toKotlinLocalDate())
            assertEquals(
                first.toKotlinLocalDate()..last.toKotlinLocalDate(),
                holder.state.value.range
                    ?.days,
            )
        }
        renderCalendar("dark-1440-calendar-span-editor", emptyMap()) { holder ->
            holder.startRange(first.toKotlinLocalDate())
            holder.rangeTo(last.toKotlinLocalDate())
            holder.endRange()
            holder.spans.setAvailability(Availability.LIMITED)
            holder.spans.setMinutes("45")
            holder.spans.setNote("Ski trip")
            assertEquals(
                first.toKotlinLocalDate() to last.toKotlinLocalDate(),
                holder.spans.state.value.editor
                    ?.let { it.first to it.last },
            )
        }
    }

    /**
     * The drawer's move and deletion of a calendar workout that is not part of a plan (DOMAIN "Moving and deleting calendar
     * workouts"), beside the applied plan: its actions; a move onto the family trip, which warns; a swap with another
     * calendar workout; its deletion; a move onto a plan workout's day, which is blocked; and the browser's coming-soon
     * line.
     */
    @Test
    fun `render the calendar drawer's move and deletion of a calendar workout`() {
        val friday = today.plusDays(2)
        val monday = today.plusDays(12)
        val events = { mutableListOf(looseRun(8501, friday, "Easy 5 mi", 5.0), looseRun(8502, monday, "Hill repeats", 6.0, hills = true)) }
        val shots =
            listOf<Triple<String, Boolean, suspend (CalendarHolder) -> Unit>>(
                Triple("dark-1440-calendar-loose", true) { it.selectLoose(8501) },
                Triple("dark-1440-calendar-loose-move", true) { holder ->
                    holder.selectLoose(8501)
                    holder.chooseLooseDate(FAMILY_TRIP_START.plusDays(2).toKotlinLocalDate())?.join()
                    assertTrue(
                        holder.state.value.loose
                            ?.preview
                            ?.warnings
                            ?.any { it.problem == "Unavailable day" } == true,
                    )
                },
                Triple("dark-1440-calendar-loose-swap", true) { holder ->
                    holder.selectLoose(8501)
                    holder.chooseLooseDate(monday.toKotlinLocalDate())?.join()
                    assertEquals(
                        2,
                        holder.state.value.loose
                            ?.preview
                            ?.changes
                            ?.size,
                    )
                },
                Triple("dark-1440-calendar-loose-delete", true) { holder ->
                    holder.selectLoose(8501)
                    holder.openLooseDelete()?.join()
                    assertTrue(
                        holder.state.value.loose
                            ?.preview
                            ?.delete == true,
                    )
                },
                Triple("dark-1440-calendar-loose-blocked", true) { holder ->
                    holder.selectLoose(8501)
                    holder.chooseLooseDate(today.plusDays(1).toKotlinLocalDate())?.join()
                    assertEquals(
                        listOf(LooseEdits.PLAN_SWAP),
                        holder.state.value.loose
                            ?.preview
                            ?.check
                            ?.hardBlocks,
                    )
                },
                Triple("dark-1440-calendar-loose-browser", false) { holder ->
                    holder.selectLoose(8501)
                    assertEquals(
                        MoveEntryStatus.Disabled(CalendarWorkoutEditService.COMING_SOON),
                        holder.state
                            .first { it.loose?.status != null }
                            .loose
                            ?.status,
                    )
                },
            )
        for ((name, edits, steps) in shots) renderCalendar(name, emptyMap(), events(), edits, steps)
        renderCalendar("dark-1440-calendar-loose-picker", emptyMap(), events()) { holder ->
            holder.selectLoose(8501)
            holder.openLoosePicker()
            assertTrue(
                holder.state.value.loose
                    ?.picking == true,
            )
        }
        renderCalendar("dark-1440-calendar-loose-checking", emptyMap(), events()) { holder ->
            holder.selectLoose(8501)
            eventsGate = CompletableDeferred()
            holder.chooseLooseDate(friday.plusDays(7).toKotlinLocalDate())
            holder.state.first { it.loose?.checking == true }
        }
        for ((name, delete) in listOf("dark-1440-calendar-loose-moved" to false, "dark-1440-calendar-loose-deleted" to true)) {
            renderCalendar(name, emptyMap(), events()) { holder ->
                holder.selectLoose(8501)
                if (delete) holder.openLooseDelete()?.join() else holder.chooseLooseDate(friday.plusDays(7).toKotlinLocalDate())?.join()
                holder.saveLoose()?.join()
                val loose = holder.state.value.loose
                assertTrue(loose?.verified == true, "$loose")
            }
        }
        // The preview read again at Save: renamed since, it is shown checked again with its note; a race added since refuses it.
        val held = events()
        renderCalendar("dark-1440-calendar-loose-stale", emptyMap(), held) { holder ->
            holder.selectLoose(8501)
            holder.chooseLooseDate(friday.plusDays(7).toKotlinLocalDate())?.join()
            synchronized(held) { held[0] = held[0].copy(name = "Easy 5 mi (edited)") }
            holder.saveLoose()?.join()
            assertEquals(
                STALE_DELETE,
                holder.state.value.loose
                    ?.notice,
            )
        }
        val raced = events()
        renderCalendar("dark-1440-calendar-loose-error", emptyMap(), raced) { holder ->
            holder.selectLoose(8501)
            holder.chooseLooseDate(friday.plusDays(7).toKotlinLocalDate())?.join()
            synchronized(raced) { raced += EventDto(8503, "RACE_C", "${friday.plusDays(7)}T00:00:00", "Club 5K", type = "Run") }
            holder.saveLoose()?.join()
            assertEquals(
                "Race day (Club 5K)",
                holder.state.value.loose
                    ?.error,
            )
        }
    }

    /** Opens the drawer of the calendar workout [eventId] and waits until its actions are checked. */
    private suspend fun CalendarHolder.selectLoose(eventId: Long) {
        select(
            state.value.weeks
                .flatMap { w -> w.days.flatMap { it.entries } }
                .single { it.event?.id == eventId },
        )
        state.first { it.loose?.status != null }
    }

    /** A run an outside tool put on the calendar on [date], with no plan link: easy, or with [hills] a hill session. */
    private fun looseRun(
        id: Long,
        date: LocalDate,
        name: String,
        miles: Double,
        hills: Boolean = false,
    ): EventDto {
        val e = DanielsMethod().bands(Vdot.vdot(TEN_K_M, MANUAL_TEN_K_SEC)).e.wireText()
        val text =
            if (hills) {
                "- Warm up 2mi $e Pace\n\n8x\n- Hill 60s\n- Jog 90s 15:00/mi-20:00/mi Pace intensity=rest\n\n- Cool down 2mi $e Pace"
            } else {
                "- Easy ${miles}mi $e Pace"
            }
        return EventDto(
            id,
            "WORKOUT",
            "${date}T00:00:00",
            name,
            description = text,
            type = "Run",
            distance = miles * METERS_PER_MILE,
            workoutDoc = IcuText.docDto(text, bothAmounts = true),
        )
    }

    /** While set, the synthetic athletes' event reads wait for it, so a drawer can be rendered while it checks. */
    @Volatile
    private var eventsGate: CompletableDeferred<Unit>? = null

    /**
     * Renders the owner's calendar alone, 1440 wide with the drawer docked, its [plans] stored and [events] added to it,
     * once [steps] have run on its loaded holder and every request they sent has been answered; [edits] is whether this
     * platform moves and deletes calendar workouts, off as in the browser.
     */
    private fun renderCalendar(
        name: String,
        plans: Map<String, PlanRecord>,
        events: List<EventDto> = emptyList(),
        edits: Boolean = true,
        steps: suspend (CalendarHolder) -> Unit,
    ) {
        val prefs = PreferencesStore(Files.createTempDirectory(temp, name).resolve("preferences.json"))
        prefs.save(AppPreferences(ownerAthleteId = OWNER, athleteNames = NAMES, plans = plans))
        val server = syntheticServer(events)
        // A date PUT or a removal of one of [events] changes it, as intervals.icu would; the plan's own events stay.
        (events as? MutableList<EventDto>)?.let { held ->
            server.on(HttpMethod.Put, "/athlete/$OWNER/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                val start = Regex(""""start_date_local":"([^"]+)"""").find(request.bodyText())?.groupValues?.get(1)
                synchronized(held) {
                    val i = held.indexOfFirst { it.id == id }
                    if (i < 0) return@on respondJson("{}", HttpStatusCode.NotFound)
                    start?.let { held[i] = held[i].copy(startDateLocal = it) }
                    respondJson(json(held[i]))
                }
            }
            server.on(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                synchronized(held) { held.removeAll { it.id == id } }
                respondJson("{}")
            }
        }
        runBlocking {
            val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val services = AppServices({ server.engine }, InMemorySecretStore(), prefs, clock, {}, {}, dispatcher, edits)
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val holder = testCalendarHolder(session, scope)
            val scene =
                ImageComposeScene(CALENDAR_WIDTH, CALENDAR_HEIGHT, Density(1f), coroutineContext) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        CompositionLocalProvider(LocalWindowWidth provides CALENDAR_WIDTH.dp) {
                            Surface(
                                Modifier.fillMaxSize(),
                                color = MaterialTheme.colorScheme.background,
                            ) { CalendarScreen(holder, NAMES[OWNER]) }
                        }
                    }
                }
            try {
                holder.state.first { s -> !s.loading && s.weeks.any { w -> w.days.any { it.entries.isNotEmpty() } } }
                steps(holder)
                var image = scene.render()
                for (frame in 1..COMPONENT_FRAMES) {
                    delay(FRAME_MS)
                    image = scene.render(frame * FRAME_MS * 1_000_000)
                }
                check(eventsGate != null || server.inFlight == 0) { "$name still waits for intervals.icu" }
                val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("$name.png"), png.bytes)
            } finally {
                eventsGate?.complete(Unit)
                eventsGate = null
                scene.close()
                scope.cancel()
                session.close()
            }
        }
    }

    /** The log-out confirmation below the account row (SPEC AC 122); SettingsLayoutTest checks its placement on every run. */
    @Test
    fun `render the settings log-out confirmation below the account row`() {
        render(
            "dark-1440-settings-logout",
            1440,
            960,
            "DARK",
            AppTab.SETTINGS,
            steps = listOf { it.click(it.bounds("Log out").center) },
        )
    }

    private fun ImageComposeScene.click(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point)
        sendPointerEvent(PointerEventType.Release, point)
    }

    private fun ImageComposeScene.nodes(): List<SemanticsNode> = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun SemanticsNode.labels(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun ImageComposeScene.has(label: String): Boolean = nodes().any { label in it.labels() }

    /** Whether any node's text or content description holds [text]. */
    private fun ImageComposeScene.mentions(text: String): Boolean = nodes().any { node -> node.labels().any { text in it } }

    /** The Suggestions row J and K focused: the one selected node that is no filter pill or tab. */
    private fun ImageComposeScene.focusedRow(): SemanticsNode? =
        nodes().singleOrNull {
            it.config.getOrNull(SemanticsProperties.Selected) == true && it.config.getOrNull(SemanticsProperties.Role) != Role.Tab
        }

    /** The bounds of the first node labelled [label], by its text or content description. */
    private fun ImageComposeScene.bounds(label: String): Rect = nodes().first { label in it.labels() }.boundsInRoot

    /** The rail footer's dot with the pointer resting on it shows the status as a tooltip (SPEC AC 126). */
    @Test
    fun `render the rail status tooltip`() {
        val rail: @Composable () -> Unit = {
            Column(Modifier.width(64.dp).background(ext.sidebar), horizontalAlignment = Alignment.CenterHorizontally) {
                ConnectionFooter(ConnectionStatus.RECONNECTING, rail = true)
            }
        }
        val resting = renderComponent("dark-rail-status", 320, 120, ThemeMode.DARK, content = rail)
        val hovered = renderComponent("dark-rail-status-tooltip", 320, 120, ThemeMode.DARK, hover = Offset(44f, 32f), content = rail)

        // Right of the rail is bare ground until the pointer rests on the dot and the tooltip draws there.
        assertFalse(drawsRightOfRail(resting))
        assertTrue(drawsRightOfRail(hovered))
    }

    private fun drawsRightOfRail(image: Image): Boolean {
        val bitmap = Bitmap.makeFromImage(image)
        val ground = DarkScheme.background.toArgb()
        return (RAIL_RIGHT_PX until image.width).any { x -> (0 until image.height).any { y -> bitmap.getColor(x, y) != ground } }
    }

    /**
     * Renders [content] on [theme]'s ground once it has settled, after the pointer rests on [hover] when given; [before]
     * sees it settled, then each of [steps] runs and it settles again, and [inspect] sees the last frame.
     */
    private fun renderComponent(
        name: String,
        width: Int,
        height: Int,
        theme: ThemeMode,
        hover: Offset? = null,
        steps: List<(ImageComposeScene) -> Unit> = emptyList(),
        before: (ImageComposeScene) -> Unit = {},
        inspect: (ImageComposeScene) -> Unit = {},
        content: @Composable () -> Unit,
    ): Image =
        runBlocking {
            val scene =
                ImageComposeScene(width, height, Density(1f), coroutineContext) {
                    RunningCoachTheme(theme) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Box(Modifier.padding(Spacing.l)) { content() }
                        }
                    }
                }
            try {
                scene.render()
                hover?.let { scene.sendPointerEvent(PointerEventType.Move, it) }
                var frame = 0L
                var image = scene.render()

                suspend fun settle() {
                    val last = frame + COMPONENT_FRAMES
                    while (frame < last) {
                        delay(FRAME_MS)
                        frame++
                        image = scene.render(frame * FRAME_MS * 1_000_000)
                    }
                }
                settle()
                before(scene)
                steps.forEach { step ->
                    step(scene)
                    settle()
                }
                inspect(scene)
                val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("$name.png"), png.bytes)
                image
            } finally {
                scene.close()
            }
        }

    /**
     * Renders [tab] once everything has loaded: until the fake server has no request in flight, no new request arrived
     * and the scene has nothing left to draw, for [SETTLED_FRAMES] frames in a row. Without [settle], the first frame.
     */
    @Test
    fun `render the plan preview with an away week in both themes`() {
        val initial =
            PlanFixtures.plan(PlanFixtures.request(DanielsMethod(), weeks = 16, raceDistanceM = HALF_MARATHON_M), ceilingFactor = 1.5)
        val awayWeek =
            initial.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(TIME_OFF_WEEK_INDEX.toLong())
        val awayFirst = awayWeek.with(java.time.DayOfWeek.THURSDAY)
        val awayLast = awayWeek.with(java.time.DayOfWeek.SUNDAY)
        val awayDays = awayFirst.datesUntil(awayLast.plusDays(1)).toList()
        val plan =
            PlanGenerator.generate(
                initial.spec.copy(
                    availability =
                        PlanAvailability(
                            days = awayDays.associate { it.toKotlinLocalDate() to DayAvailability(Availability.UNAVAILABLE) },
                        ),
                ),
            )
        val thresholdPace = Vdot.zones(plan.spec.anchorVdot).t.midSecPerMi
        val workoutLoads = plan.workouts.associateWith { workout -> TrainingLoad.estimate(workout.steps, thresholdPace) }
        for (theme in ThemeMode.entries.filter { it != ThemeMode.SYSTEM }) {
            val scene =
                ImageComposeScene(640, 900, Density(1f)) {
                    RunningCoachTheme(theme) {
                        Surface(color = MaterialTheme.colorScheme.background) {
                            Panel(Modifier.padding(Spacing.l)) {
                                PlanPreview(plan, selectedWeek = TIME_OFF_WEEK_INDEX, onSelectWeek = {}, workoutLoads = workoutLoads)
                            }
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

    @Test
    fun `render the plan fitness projection in both themes`() {
        val anchor = today.toKotlinLocalDate()
        val start = anchor.plus(1, DateTimeUnit.DAY)
        val projection =
            FitnessProjection.project(
                startDate = start,
                endDate = start.plus(21, DateTimeUnit.DAY),
                anchorDate = anchor,
                startingFitness = 54.0,
                startingFatigue = 66.0,
                dailyLoads =
                    mapOf(
                        start to 20.0,
                        start.plus(2, DateTimeUnit.DAY) to 18.0,
                        start.plus(4, DateTimeUnit.DAY) to 22.0,
                        start.plus(6, DateTimeUnit.DAY) to 24.0,
                        start.plus(8, DateTimeUnit.DAY) to 54.0,
                        start.plus(10, DateTimeUnit.DAY) to 30.0,
                        start.plus(12, DateTimeUnit.DAY) to 72.0,
                        start.plus(14, DateTimeUnit.DAY) to 28.0,
                        start.plus(16, DateTimeUnit.DAY) to 62.0,
                        start.plus(18, DateTimeUnit.DAY) to 34.0,
                        start.plus(20, DateTimeUnit.DAY) to 60.0,
                    ),
            )
        val calibration = TrainingLoadCalibration(scale = 1.12, sampleCount = 12, medianAbsoluteErrorPercent = 8.4)
        for (theme in ThemeMode.entries.filter { it != ThemeMode.SYSTEM }) {
            for (formAsPercent in listOf(false, true)) {
                val suffix = if (formAsPercent) "-percent" else ""
                val scene =
                    ImageComposeScene(960, 470, Density(1f)) {
                        RunningCoachTheme(theme) {
                            CompositionLocalProvider(LocalFormAsPercent provides formAsPercent) {
                                Surface(color = MaterialTheme.colorScheme.background) {
                                    Panel(Modifier.padding(Spacing.l)) {
                                        FitnessProjectionView(projection, calibration)
                                    }
                                }
                            }
                        }
                    }
                try {
                    val png = scene.render().encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                    Files.write(out.resolve("${theme.name.lowercase()}-plan-fitness-projection$suffix.png"), png.bytes)
                } finally {
                    scene.close()
                }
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
        ownerSettings: AthleteSettings = AthleteSettings(),
        plans: Map<String, PlanRecord> = emptyMap(),
        events: List<EventDto> = emptyList(),
        applied: Boolean = true,
        shortcuts: ShortcutRouter? = null,
        steps: List<(ImageComposeScene) -> Unit> = emptyList(),
        until: (ImageComposeScene) -> Boolean = { true },
        normalize: suspend (ImageComposeScene, suspend () -> Unit) -> Unit = { _, _ -> },
        after: (FakeIntervalsServer, PreferencesStore) -> Unit = { _, _ -> },
        formDisplay: FormDisplay = FormDisplay.FOLLOW_INTERVALS,
        inspect: (ImageComposeScene) -> Unit = {},
    ): Image {
        val dir = Files.createTempDirectory(temp, name)
        val prefs = PreferencesStore(dir.resolve("preferences.json"))
        prefs.save(
            if (connected) {
                AppPreferences(
                    ownerAthleteId = OWNER,
                    coachedAthleteIds = listOf(COACHED_A, COACHED_B),
                    athleteNames = NAMES,
                    display = DisplayPrefs(theme = theme, formDisplay = formDisplay.name),
                    athletes = mapOf(OWNER to ownerSettings),
                    plans = plans,
                )
            } else {
                AppPreferences(display = DisplayPrefs(theme = theme, formDisplay = formDisplay.name))
            },
        )
        val secrets = InMemorySecretStore().apply { if (connected) entries[API_KEY_ACCOUNT] = TEST_API_KEY }
        val server = syntheticServer(events, applied)
        return runBlocking {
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
            val scene = ImageComposeScene(width, height, Density(1f), coroutineContext) { App(services, tab, shortcuts) }
            try {
                var image: Image = scene.render()
                var frame = 0L

                // Settled once nothing is in flight or left to draw for SETTLED_FRAMES frames and, after the last step, [until] holds.
                suspend fun settle(done: () -> Boolean = { true }) {
                    var quiet = 0
                    var seen = server.requests.size
                    val last = frame + MAX_FRAMES
                    while (settle && (quiet < SETTLED_FRAMES || !done()) && frame < last) {
                        delay(FRAME_MS)
                        frame++
                        image = scene.render(frame * FRAME_MS * 1_000_000)
                        val idle = server.inFlight == 0 && server.requests.size == seen && !scene.hasInvalidations()
                        quiet = if (idle) quiet + 1 else 0
                        seen = server.requests.size
                    }
                    check(!settle || (quiet >= SETTLED_FRAMES && done())) { "$name did not settle in $MAX_FRAMES frames" }
                }
                settle(if (steps.isEmpty()) ({ until(scene) }) else ({ true }))
                // After each step, such as a click, the screen settles again; after the last, until [until] holds.
                steps.forEachIndexed { i, step ->
                    step(scene)
                    settle(if (i == steps.lastIndex) ({ until(scene) }) else ({ true }))
                }
                normalize(scene) { settle { until(scene) } }
                inspect(scene)
                after(server, prefs)
                val png = image.encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
                Files.write(out.resolve("$name.png"), png.bytes)
                image
            } finally {
                scene.close()
            }
        }
    }

    private inline fun <reified T> json(value: T): String = IntervalsJson.encodeToString(value)

    /**
     * The synthetic athletes' intervals.icu, their calendars holding [extraEvents] besides the plan and family trip; with
     * no plan [applied], the family trip alone.
     */
    private fun syntheticServer(
        extraEvents: List<EventDto>,
        applied: Boolean = true,
    ): FakeIntervalsServer {
        val server = FakeIntervalsServer()
        NAMES.forEach { (id, name) -> server.onJson(HttpMethod.Get, "/athlete/$id", body = json(AthleteDto(id, name))) }
        val plan =
            TrainingPlanDto(
                trainingPlanId = FOLDER,
                trainingPlanStartDate = PLAN_START.toString(),
                timezone = "UTC",
                trainingPlan = FolderDto(FOLDER, PLAN_NAME),
            )
        val calendar = if (applied) events() else events().filter { it.category != "WORKOUT" }
        for (id in NAMES.keys) {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$id/training-plan",
                body = json(if (applied) plan else TrainingPlanDto(timezone = "UTC")),
            )
            // Read at each request, so a test may change [extraEvents] (a mutable list) between reads.
            server.on(HttpMethod.Get, "/athlete/$id/events") {
                eventsGate?.await()
                respondJson(json(calendar + synchronized(extraEvents) { extraEvents.toList() }))
            }
            server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = json(activities()))
            server.onJson(HttpMethod.Get, "/athlete/$id/activities/.+", body = json(activityDetails()))
            server.onJson(HttpMethod.Get, "/athlete/$id/wellness", body = wellnessJson())
        }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = json(listOf(FolderDto(FOLDER, PLAN_NAME, "PLAN", "${PLAN_START}T00:00:00", OWNER))),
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
            W(w, 1, "Easy $easy mi + strides", listOf(easyStep(easy), strides()), "${easyText(easy)}\n\n$STRIDES_TEXT", easy),
            if (down) easyRun(w, 2, mi(4.0)) else W(w, 2, "2 × 15 min T", tempoSteps(), TEMPO_TEXT, mi(7.0)),
            easyRun(w, 3, easy),
            if (down) easyRun(w, 5, mi(5.0)) else W(w, 5, "5 × 1 km I", intervalSteps(), INTERVAL_TEXT, mi(6.5)),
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
            steps =
                listOf(
                    StepDto(text = "strides", duration = 20.0),
                    StepDto(text = "walk back", duration = 60.0, intensity = "rest", pace = pace(REST_FAST, REST_SLOW)),
                ),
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
                        StepDto(text = "jog", duration = 180.0, intensity = "rest", pace = pace(REST_FAST, REST_SLOW)),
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
                        StepDto(text = "jog", duration = 180.0, intensity = "rest", pace = pace(REST_FAST, REST_SLOW)),
                    ),
            ),
        )

    private fun workoutDtos() =
        workouts.map { w -> WorkoutDto(w.id, FOLDER, w.day, w.name, w.description, "Run", WorkoutDocDto(steps = w.steps)) }

    private fun dateOf(w: W) = PLAN_START.plusDays(w.day.toLong())

    /** The plan's workouts, and a family trip from Saturday to Tuesday that crosses a week row and dims its workouts. */
    private fun events() =
        workouts.map { w -> EventDto(5000L + w.day, "WORKOUT", "${dateOf(w)}T00:00:00", w.name, FOLDER, w.id) } +
            EventDto(
                9001,
                "HOLIDAY",
                "${FAMILY_TRIP_START}T00:00:00",
                "Family trip",
                endDateLocal = "${FAMILY_TRIP_START.plusDays(FAMILY_TRIP_DAYS)}T00:00:00",
                description = "Visiting family; no running",
                trainingAvailability = "UNAVAILABLE",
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

    /**
     * The first threshold session's recorded intervals: its two T reps run [FAST_T_PACE] against a 7:05–7:15 band, so
     * the calendar marks it off target.
     */
    private fun activityDetails(): List<ActivityDetailDto> {
        val rep = IntervalDto("WORK", T_REP_SEC, T_REP_SEC / FAST_T_PACE * METERS_PER_MILE)
        val jog = IntervalDto("RECOVERY", JOG_SEC, JOG_METRES)
        // The run of week 0's Wednesday workout, day 2 of the plan.
        return listOf(ActivityDetailDto("p2", listOf(rep, jog, rep)))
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

    /**
     * Wellness records are free-form JSON keyed by field name, so they are built as JSON objects: twelve weeks of HRV,
     * resting heart rate and sleep with [syntheticFitness], then the fitness alone for the days intervals.icu projects.
     */
    private fun wellnessJson(): String {
        val rnd = Random(3)
        val days = 12 * 7
        val fitness = syntheticFitness()
        val past =
            (0 until days).map { i ->
                val date = today.minusDays((days - 1 - i).toLong())
                buildJsonObject {
                    put("id", date.toString())
                    put("hrv", Math.round(54.0 + rnd.nextDouble(10.0)))
                    put("restingHR", 46 + rnd.nextInt(5))
                    put("sleepSecs", 24_000 + rnd.nextInt(6000))
                    fitness.getValue(date).let { (ctl, atl) -> putFitness(ctl, atl) }
                }
            }
        val projected =
            fitness.filterKeys { it > today }.map { (date, values) ->
                buildJsonObject {
                    put("id", date.toString())
                    putFitness(values.first, values.second)
                }
            }
        return JsonArray(past + projected).toString()
    }

    private fun JsonObjectBuilder.putFitness(
        ctl: Double,
        atl: Double,
    ) {
        put("ctl", ctl)
        put("atl", atl)
    }

    /**
     * Made-up fitness and fatigue by date, through [PROJECTED_DAYS] after today: a made-up daily load (rest on Monday and
     * Friday and through the family trip, a long run on Sunday, growing a little each week) through 42- and 7-day
     * averages, as intervals.icu reports them.
     */
    private fun syntheticFitness(): Map<LocalDate, Pair<Double, Double>> {
        val first = today.minusWeeks(12)
        var ctl = FIRST_CTL
        var atl = FIRST_CTL
        return generateSequence(first) { it.plusDays(1) }
            .takeWhile { it <= today.plusDays(PROJECTED_DAYS) }
            .associateWith { date ->
                val week = ChronoUnit.WEEKS.between(first, date)
                val away = date >= FAMILY_TRIP_START && date < FAMILY_TRIP_START.plusDays(FAMILY_TRIP_DAYS)
                val load =
                    when {
                        away -> 0.0
                        date.dayOfWeek == java.time.DayOfWeek.MONDAY || date.dayOfWeek == java.time.DayOfWeek.FRIDAY -> 0.0
                        date.dayOfWeek == java.time.DayOfWeek.SUNDAY -> 95.0
                        date.dayOfWeek == java.time.DayOfWeek.WEDNESDAY -> 70.0
                        else -> 45.0
                    } * (1 + week * WEEKLY_LOAD_GROWTH)
                ctl += (load - ctl) / CTL_DAYS
                atl += (load - atl) / ATL_DAYS
                ctl to atl
            }
    }

    private companion object {
        // Recoveries walked or jogged at 15:00-20:00/mi, as generated plans write them, so every step can be written.
        const val REST_FAST = 900.0
        const val REST_SLOW = 1200.0
        const val STRIDES_TEXT = "6x\n- 20s strides\n- 60s 15:00-20:00/mi Pace walk back"
        const val TEMPO_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\n\n2x\n- 15m 7:05-7:15/mi Pace T\n- 3m 15:00-20:00/mi Pace jog\n\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val INTERVAL_TEXT =
            "- 2mi 8:50-9:40/mi Pace warm up\n\n5x\n- 1km 6:28-6:34/mi Pace I\n- 3m 15:00-20:00/mi Pace jog\n\n" +
                "- 1.5mi 8:50-9:40/mi Pace cool down"
        const val OWNER = "i100001"
        const val COACHED_A = "i100002"
        const val COACHED_B = "i100003"
        val NAMES = mapOf(OWNER to "Alex Rivera", COACHED_A to "Jordan Kim", COACHED_B to "Priya Nair")
        const val FOLDER = 7L
        const val PLAN_NAME = "Spring Half"
        const val WEEKS = 16
        const val TIME_OFF_WEEK_INDEX = 2
        val PLAN_START: LocalDate = LocalDate.of(2026, 11, 30)
        val FAMILY_TRIP_START: LocalDate = LocalDate.of(2026, 12, 12)
        const val FAMILY_TRIP_DAYS = 4L
        val AWAY_FIRST: LocalDate = LocalDate.of(2026, 12, 21)

        // The synthetic fitness: where it starts, intervals.icu's 42- and 7-day averages, the load's weekly growth, and
        // the days after today intervals.icu projects.
        const val FIRST_CTL = 38.0
        const val CTL_DAYS = 42.0
        const val ATL_DAYS = 7.0
        const val WEEKLY_LOAD_GROWTH = 0.02
        const val PROJECTED_DAYS = 14L

        // Captures tall enough to reach the Fitness card below the Today row, wide and stacked.
        const val FITNESS_HEIGHT_WIDE = 1500
        const val FITNESS_HEIGHT_NARROW = 2600

        // An Unavailable week with a note, and a Limited conference in January.
        val AWAY_PERIODS =
            listOf(
                AwayPeriodRecord("2026-12-23", "2026-12-29", note = "Family visit"),
                AwayPeriodRecord("2027-01-11", "2027-01-15", "LIMITED", maxMinutes = 45, note = "Conference"),
            )

        // A LIMITED sick event's cap: 30 min a day.
        const val LIMITED_CAP_SEC = 1800

        // A marathon seven full weeks after the default start, too soon for its 12 weeks, and the note's sentence on it.
        val READINESS_RACE: LocalDate = LocalDate.of(2027, 1, 31)
        const val READINESS_TEXT = "Not yet in a good spot to finish a marathon"

        // Away ten days from the Monday the half's peak week follows, so the return runs into its peak and taper.
        val TAPER_AWAY_FIRST: LocalDate = LocalDate.of(2027, 2, 15)

        // The realigned half's ceiling, and a capture tall enough for its card and diff.
        const val REALIGN_CEILING_MILES = 40
        const val REALIGN_HEIGHT = 2000

        // A 1:45:00 half-marathon goal; tall enough for the family trip's card and the away period's below it.
        const val HALF_GOAL_SEC = 6300

        // The review sheet's synthetic figures: workouts added and removed, and the goal moved by 63 s.
        const val ADDED_COUNT = 63
        const val REPLACED_COUNT = 68
        const val GOAL_MOVE_SEC = 63
        const val AWAY_CARD_HEIGHT = 1800

        // The start of the line an Away or Realign card shows of what its Apply rewrites, once read.
        const val REWRITES = "Applying rewrites"

        /** A frame's length; also the real time each frame waits for intervals.icu fakes answering on other threads. */
        const val FRAME_MS = 16L

        /** Frames in a row with nothing loading or drawing before a screen counts as settled. */
        const val SETTLED_FRAMES = 6
        const val MAX_FRAMES = 600L

        /** Frames a component scene runs: enough for a 400 ms tooltip delay and the menu's entry animation. */
        const val COMPONENT_FRAMES = 60L

        /** A chip on the December grid that opens the drawer. */
        const val TEMPO = "2 × 15 min T"

        // The first threshold session's T reps, 12 s/mi faster than its band's fast end, and the jog between them.
        const val T_REP_SEC = 900
        const val FAST_T_PACE = 413.0
        const val JOG_SEC = 180
        const val JOG_METRES = 300.0

        // A 48:30 10K, entered by hand.
        const val MANUAL_TEN_K_SEC = 2910.0

        // The plan preview's text until it has a plan to show.
        const val PREVIEW_PLACEHOLDER =
            "The preview builds as you fill in the form; nothing is written to intervals.icu until you create the plan."

        /** The move captures' window: the drawer docked, tall enough for a swap's preview. */
        const val CALENDAR_WIDTH = 1440
        const val CALENDAR_HEIGHT = 1200

        /** More than the header's spacing between Today and Refresh: the stretch that pins the picker right. */
        const val CALENDAR_HEADER_GAP = 100f

        /** Past the 64 dp rail and the scene's padding, at density 1. */
        const val RAIL_RIGHT_PX = 96
    }
}
