package com.runningcoach.domain

import com.runningcoach.ui.AgendaRow
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.MonthGrid
import com.runningcoach.ui.SpanEntry
import com.runningcoach.ui.UnappliedPlan
import com.runningcoach.ui.agendaWeeks
import com.runningcoach.ui.defaultEntry
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.atTime
import org.junit.jupiter.api.Test

/**
 * Writes Calendar batch A's JVM source-of-truth corpus. Injected into the oracle's desktopTest
 * source set at runtime, so the oracle source stays unchanged.
 */
class CalendarReadExporter {
    @Test
    fun exportCalendarReadFixtures() {
        val output = Path.of(checkNotNull(System.getenv("RC_PARITY_OUTPUT_DIR")))
        Files.createDirectories(output)
        val lines = mutableListOf("# type\tcase\tfirst/parent\tpayload")
        render(lines, "four-week", Scene(YearMonth(2027, 2), emptyList(), emptyList(), emptyMap(), dec(9)))
        render(lines, "five-week-leap", Scene(YearMonth(2028, 2), emptyList(), emptyList(), emptyMap(), dec(9)))
        render(lines, "six-week", Scene(YearMonth(2026, 8), emptyList(), emptyList(), emptyMap(), dec(9)))
        render(lines, "entries-and-spans", entriesScene())
        render(lines, "unapplied-preview", unappliedScene())
        renderFolders(lines)
        renderRanges(lines)
        Files.write(
            output.resolve("calendar-read-corpus.tsv"),
            lines.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8),
        )
    }

    private data class Scene(
        val month: YearMonth,
        val events: List<CalendarEvent>,
        val activities: List<RunActivity>,
        val workouts: Map<Long, PlanWorkout>,
        val today: LocalDate,
        val unapplied: UnappliedPlan? = null,
        val appliedFolderId: Long? = null,
        val priorNames: Map<Long, String> = emptyMap(),
        val priorCutoff: LocalDate? = null,
    )

    private fun render(
        lines: MutableList<String>,
        name: String,
        scene: Scene,
    ) {
        val (first, last) = MonthGrid.span(scene.month)
        val (readFirst, readLast) = MonthGrid.readSpan(scene.month)
        lines += "M\t$name\t${scene.month}\t$first\t$last\t$readFirst\t$readLast"
        val weeks =
            MonthGrid.build(
                scene.month,
                scene.events,
                scene.activities,
                scene.workouts,
                scene.today,
                unapplied = scene.unapplied,
                appliedFolderId = scene.appliedFolderId,
                priorPlanNames = scene.priorNames,
                priorPlanCutoff = scene.priorCutoff,
            )
        weeks.forEach { week ->
            lines +=
                listOf(
                    "W",
                    name,
                    week.monday,
                    bits(week.plannedDistanceM),
                    bits(week.doneDistanceM),
                    week.planned,
                    week.done,
                    week.missed,
                ).joinToString("\t")
            week.days.forEach { day ->
                lines += "D\t$name\t${day.date}\t${day.inMonth}\t${day.isToday}"
                day.entries.forEach { entry -> lines += entryRow(name, entry) }
                day.spans.forEach { span -> lines += spanRow(name, span) }
            }
        }
        agendaWeeks(weeks).forEach { week ->
            week.rows.forEach { row ->
                lines +=
                    when (row) {
                        is AgendaRow.Span ->
                            "A\t$name\t${week.first}\tS\t${row.entry.date}\tspan:${row.entry.span.eventId}"
                        is AgendaRow.Day ->
                            "A\t$name\t${week.first}\tD\t${row.day.date}\t${row.rest}\t${row.empty}"
                    }
            }
        }
        lines += "DEFAULT\t$name\t${entryKey(defaultEntry(weeks, scene.today)) ?: "-"}"
    }

    private fun entryRow(
        name: String,
        entry: DayEntry,
    ): String =
        listOf(
            "E",
            name,
            entry.date,
            entryKey(entry) ?: "-",
            entry.title,
            entry.state.name,
            entry.zone?.name ?: "-",
            entry.race,
            entry.plannedDistanceM?.let(::bits) ?: "-",
            entry.plannedTimeSec?.let(::bits) ?: "-",
            entry.event?.id ?: "-",
            entry.workout?.id ?: "-",
            entry.activity?.id ?: "-",
            entry.deEmphasised,
            entry.notApplied,
            entry.fromAppliedPlan,
        ).joinToString("\t")

    private fun spanRow(
        name: String,
        entry: SpanEntry,
    ): String =
        listOf(
            "S",
            name,
            entry.date,
            "span:${entry.span.eventId}",
            entry.label,
            entry.availability,
            entry.starts,
            entry.ends,
            entry.showsLabel,
            entry.light,
            entry.hatched,
        ).joinToString("\t")

    private fun entryKey(entry: DayEntry?): String? =
        when {
            entry == null -> null
            entry.event != null -> "event:${entry.event.id}"
            entry.notApplied -> entry.workout?.let { "workout:${it.id}:${entry.date}" }
            else -> entry.activity?.let { "activity:${it.id}" }
        }

    private fun entriesScene(): Scene {
        val today = dec(9)
        val easy =
            PlanWorkout(
                1,
                7,
                0,
                "Easy",
                null,
                WorkoutDoc(
                    listOf(
                        LeafStep("easy", null, 8000.0, DistanceUnit.MI, PaceBand(480.0, 500.0), StepIntensity.ACTIVE),
                    ),
                ),
            )
        val tempo =
            PlanWorkout(
                2,
                7,
                1,
                "Tempo",
                null,
                WorkoutDoc(
                    listOf(
                        LeafStep("warm up", null, 3000.0, DistanceUnit.MI, PaceBand(400.0, 410.0), StepIntensity.ACTIVE),
                        RepeatBlock(2, listOf(LeafStep("T", 900, null, null, PaceBand(400.0, 410.0), StepIntensity.INTERVAL))),
                    ),
                ),
            )
        val complete = CalendarEvent(10, "WORKOUT", dec(1), "Event 10", 7, easy.id)
        val events =
            listOf(
                CalendarEvent(1, "HOLIDAY", LocalDate(2026, 8, 1), "Long break", null, null, lastDate = dec(2)),
                CalendarEvent(2, "SICK", dec(3), "Sick", null, null),
                complete,
                CalendarEvent(11, "WORKOUT", dec(2), "Event 11", 7, tempo.id),
                CalendarEvent(
                    12,
                    "WORKOUT",
                    dec(3),
                    "Old plan easy",
                    99,
                    555,
                    distanceM = 6100.0,
                ),
                CalendarEvent(13, "NOTE", dec(4), "Physio", null, null),
                CalendarEvent(14, "RACE_A", dec(5), "Parkrun", null, null),
                CalendarEvent(
                    15,
                    "WORKOUT",
                    dec(6),
                    "Strength",
                    null,
                    null,
                    type = "WeightTraining",
                    doc = WorkoutDoc(listOf(LeafStep("strength", 2100, null, null, null, StepIntensity.ACTIVE))),
                ),
                CalendarEvent(
                    3,
                    "INJURED",
                    dec(12),
                    "Calf",
                    null,
                    null,
                    lastDate = dec(15),
                    description = "synthetic strain",
                    trainingAvailability = "LIMITED",
                    maxTrainingTimeSec = 2700,
                ),
                CalendarEvent(16, "WORKOUT", dec(10), "Event 16", 7, easy.id),
            )
        val run = RunActivity("a10", dec(1).atTime(7, 0), "Run", 8100.0, 2400, 2460, false, complete.id)
        val loose = RunActivity("a-loose", dec(8).atTime(7, 0), "Run", 5000.0, 1500, 1500, false, null)
        val stub =
            RunActivity("unshared", dec(7).atTime(18, 0), null, null, null, null, false, null)
        return Scene(
            YearMonth(2026, 12),
            events,
            listOf(run, loose, stub),
            listOf(easy, tempo).associateBy { it.id },
            today,
            appliedFolderId = 7,
            priorNames = mapOf(99L to "Old base"),
            priorCutoff = dec(9),
        )
    }

    private fun unappliedScene(): Scene {
        val easy =
            PlanWorkout(
                1,
                7,
                0,
                "Applied easy",
                null,
                WorkoutDoc(listOf(LeafStep("easy", null, 8000.0, DistanceUnit.MI, null, StepIntensity.ACTIVE))),
            )
        val preview =
            PlanWorkout(
                2,
                8,
                3,
                "Picked tempo",
                null,
                easy.doc,
            )
        val applied = CalendarEvent(40, "WORKOUT", dec(8), "Applied event", 7, 1)
        val other = CalendarEvent(41, "WORKOUT", dec(10), "Foreign event", 12, 12)
        return Scene(
            YearMonth(2026, 12),
            listOf(applied, other, CalendarEvent(42, "NOTE", dec(11), "Physio", null, null)),
            listOf(RunActivity("r40", dec(8).atTime(7, 0), "Run", 8100.0, 2400, 2460, false, 40)),
            emptyMap(),
            dec(9),
            UnappliedPlan(8, listOf(preview to dec(12)), 7),
        )
    }

    private fun renderFolders(lines: MutableList<String>) {
        val workout = PlanWorkout(1, 7, 10, "Easy", null, null)
        val aligned = CalendarMapper.folderCalendar(FolderSnapshot(7, "Plan", LocalDate(2026, 11, 30)), listOf(workout))
        val misaligned =
            CalendarMapper.folderCalendar(FolderSnapshot(8, "Other", LocalDate(2026, 12, 2)), listOf(workout))
        check(aligned is FolderCalendar.Aligned)
        check(misaligned is FolderCalendar.Misaligned)
        lines += "FOLDER\taligned\t${aligned.dated.single().first.id}\t${aligned.dated.single().second}"
        lines += "FOLDER\tmisaligned\t${misaligned.error}"
    }

    private fun renderRanges(lines: MutableList<String>) {
        val start = dec(9)
        lines += "RANGE\tmidnight\t${CalendarEventRanges.lastCoveredDay(start, "${dec(10)}T00:00:00")}"
        lines += "RANGE\ttimed\t${CalendarEventRanges.lastCoveredDay(start, "${dec(10)}T00:00:01")}"
        lines += "RANGE\tmissing\t${CalendarEventRanges.lastCoveredDay(start, null)}"
    }

    private fun bits(value: Double): String =
        java.lang.Double.doubleToRawLongBits(value).toULong().toString(16)

    private fun dec(day: Int) = LocalDate(2026, 12, day)
}
