package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.realignInput
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The write-path differential corpus: for a sample of the plan corpus's generated plans, what the JVM's RulesEngine
 * (`planChecks`, `analyse`), PlanVerifier (`preWrite`), MoveCheck (two moves), DeleteCheck (one delete) and Realigner
 * (a proposal around a 10-day layoff, for a realignable type) answer. Each row carries the full encoded request, so the
 * Rust test regenerates the same plan, then runs the same checks.
 *
 * Free text (reasons, notes, check details, titles) is hashed (SHA-256, first 16 hex); dates are ISO; doubles are raw
 * IEEE-754 bits. Lists keep the order the JVM returns them in.
 */
object WritePathExporter {
    const val SAMPLE_EVERY = 37

    fun export(
        path: Path,
        cases: List<Pair<String, PlanRequest>>,
        encodeRequest: (PlanRequest) -> String,
    ) {
        val rows = mutableListOf("# key\trequest\tchecks\tprewrite\tanalyse\tmove1\tmove2\tdelete\trealign")
        cases.forEachIndexed { index, (key, request) ->
            if (index % SAMPLE_EVERY != 0) return@forEachIndexed
            val ceiling = request.volumeCeiling ?: PlanRequestValidator.defaultCeiling(request)
            val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = ceiling))
            if (validation !is PlanValidation.Ok) return@forEachIndexed
            val plan = PlanGenerator.generate(validation.spec)
            rows += listOf(key, encodeRequest(request), *row(plan, request).toTypedArray()).joinToString("\t")
        }
        java.util.zip.GZIPOutputStream(Files.newOutputStream(path)).use { out ->
            out.write(rows.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun row(
        plan: GeneratedPlan,
        request: PlanRequest,
    ): List<String> {
        val spec = plan.spec
        val today = request.today
        val analysed = analysed(plan)
        val workouts = analysed.workouts.sortedWith(compareBy({ it.date }, { it.workout.id }))
        val n = workouts.size
        val first = workouts[n / 3]
        val second = workouts[n / 2]
        val third = workouts[minOf(n / 3 + 1, n - 1)]
        val checks = RulesEngine.planChecks(plan, today).joinToString(";") { "${it.rule.id}:${sha16(it.name)}:${it.finding?.fingerprint ?: "-"}" }
        val preWrite = report(PlanVerifier.preWrite(plan, today))
        val suggestions = RulesEngine.analyse(analysisInput(plan, today)).joinToString(";", transform = ::suggestion)
        val move1 = attempt { move(MoveCheck.check(moveInput(plan, analysed, first.workout.id, first.date.plus(DatePeriod(days = 1)), today))) }
        val move2 = attempt { move(MoveCheck.check(moveInput(plan, analysed, second.workout.id, second.date.minus(DatePeriod(days = 2)), today))) }
        val delete =
            attempt {
                delete(
                    DeleteCheck.check(
                        DeleteCheckInput(
                            plan = analysed,
                            workoutId = third.workout.id,
                            today = today,
                            completedRunToday = false,
                            raceDate = spec.raceDate,
                            intent = plan.intent,
                            external = false,
                            runsPerWeek = spec.runsPerWeek,
                            effectiveCeiling = spec.volumeCeiling,
                            basis = spec.basis,
                        ),
                    ),
                )
            }
        return listOf(checks, preWrite, suggestions, move1, move2, delete, attempt { realign(plan, request) })
    }

    private fun analysed(plan: GeneratedPlan): AnalysedPlan {
        val spec = plan.spec
        return WorkoutClassifier.classify(
            plan.previewFolder,
            plan.written(),
            spec.method,
            spec.raceDate,
            requestedStartDate = spec.startDate,
            distanceUnit = spec.distanceUnit,
        )
    }

    private fun analysisInput(
        plan: GeneratedPlan,
        today: LocalDate,
    ): AnalysisInput {
        val spec = plan.spec
        return AnalysisInput(
            today = today,
            plan = analysed(plan),
            methodKnown = true,
            runsPerWeek = spec.runsPerWeek,
            volumeCeiling = spec.volumeCeiling,
            activities = emptyList(),
            activitiesFrom = today,
            wellness = emptyList(),
            injuryReports = emptyList(),
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = spec.raceDate,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            athleteBasis = spec.basis,
            planBasis = spec.basis,
            planIntent = plan.intent,
        )
    }

    private fun moveInput(
        plan: GeneratedPlan,
        analysed: AnalysedPlan,
        source: Long,
        destination: LocalDate,
        today: LocalDate,
    ): MoveCheckInput {
        val spec = plan.spec
        return MoveCheckInput(
            plan = analysed,
            sourceWorkoutId = source,
            destination = destination,
            today = today,
            timeZoneValid = true,
            completedRunToday = false,
            calendarSpans = emptyList(),
            raceEvents = emptyList(),
            raceDate = spec.raceDate,
            intent = plan.intent,
            external = false,
            runsPerWeek = spec.runsPerWeek,
            effectiveCeiling = spec.volumeCeiling,
            basis = spec.basis,
        )
    }

    /**
     * The proposal for [plan], applied and built here, judged 25 days after its start: the athlete ran 5 mi every day
     * from six weeks before the start but for a 10-day layoff ending two days before. Only a realignable type is asked.
     */
    private fun realign(
        plan: GeneratedPlan,
        request: PlanRequest,
    ): String {
        val spec = plan.spec
        if (plan.intent.planType !in setOf(PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE)) return "-"
        val day = spec.startDate.plus(DatePeriod(days = 25))
        val from = spec.startDate.minus(DatePeriod(days = 42))
        val layoff = day.minus(DatePeriod(days = 12))..day.minus(DatePeriod(days = 3))
        val history =
            generateSequence(from) { it.plus(DatePeriod(days = 1)) }
                .takeWhile { it < day }
                .filter { it !in layoff }
                .map { RunActivity("a$it", it.atTime(LocalTime(7, 0)), "Run", 5 * METERS_PER_MILE, 2700, 2700, false, null) }
                .toList()
        val record = DtoMapping.planRecord(plan, 900, "o1", "o1")
        val input =
            AnalysisInput(
                today = day,
                plan = analysed(plan),
                methodKnown = true,
                runsPerWeek = spec.runsPerWeek,
                volumeCeiling = spec.volumeCeiling,
                activities = history,
                activitiesFrom = from,
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = spec.raceDate,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                athleteBasis = spec.basis,
                planBasis = spec.basis,
                goalTimeSec = request.goalTimeSec,
                anchor = AnchorCandidate(AnchorSource.MANUAL, day.minus(DatePeriod(days = 10)), 5000.0, 1500.0, null),
                planIntent = plan.intent,
                revisable = Revisable.YES,
                realignInput = record.realignInput ?: return "NO_INPUT",
            )
        val p = Realigner.propose(input)
        val realigned =
            when (val r = p.realigned) {
                is RealignedPlan.Rebuilt ->
                    "REBUILT:" + sha16(r.plan.workouts.joinToString(";") { "${it.date}|${it.name}|${bits(it.volume)}" })
                is RealignedPlan.Shifted ->
                    "SHIFTED:" + sha16(r.plan.workouts.joinToString(";") { "${it.workout.id}|${it.date}|${it.workout.name}|${bits(it.volume)}" })
                null -> "NONE"
            }
        return listOf(
            realigned,
            p.diff.joinToString(",") { sha16("${it.label}\u0001${it.now}\u0001${it.proposed ?: "-"}") },
            p.failingChecks.joinToString(","),
            p.options.joinToString(",") { it.name },
            p.option?.name ?: "-",
            p.raceDate?.toString() ?: "-",
            p.notes.joinToString(",") { sha16(it) },
            p.goal?.let { "${it.goalSec}:${it.from.layoffStart}:${it.from.goalSec}:${it.from.layoffLast}" } ?: "-",
            p.layoff?.let { "${it.first}:${it.last}" } ?: "-",
            p.basis.currentVolume?.let(::bits) ?: "-",
            p.limitedSpans.joinToString(",") { (s, cap) -> "${s.first}:${s.last}:${cap ?: "-"}" },
            p.encodable.toString(),
            p.tooHard.toString(),
        ).joinToString("|")
    }

    private fun report(report: VerificationReport): String = report.checks.joinToString(";") { "${it.name}:${it.status}:${sha16(it.detail)}" }

    private fun suggestion(s: Suggestion): String =
        listOf(
            s.ruleId,
            s.targetWorkoutId?.toString() ?: "-",
            s.targetDate?.toString() ?: "-",
            s.writable.toString(),
            s.fingerprint,
            s.afterVolume?.let(::bits) ?: "-",
            s.targetKind?.name ?: "-",
            sha16(listOf(s.reason, s.citation, s.currentValue ?: "-", s.proposedValue ?: "-", s.groupId ?: "-").joinToString("\u0001")),
        ).joinToString(",")

    private fun violation(v: MoveViolation): String =
        listOf(
            sha16(v.label),
            sha16(v.reason),
            v.weekMonday?.toString() ?: "-",
            v.workoutIds.joinToString(","),
            v.targets.entries.joinToString(",") { "${it.key}@${it.value}" },
            sha16(v.problem),
        ).joinToString(":")

    private fun move(r: MoveCheckResult): String =
        listOf(
            if (r.resultingPlan == null) "N" else "Y",
            r.changes.joinToString(";") { "${it.workoutId}>${it.receivingWorkoutId}@${it.from}>${it.to}:${sha16(it.title)}" },
            r.hardBlocks.joinToString(";") { sha16(it) },
            r.violations.joinToString(";", transform = ::violation),
            r.weekVolumes.joinToString(";") { "${it.monday}:${bits(it.before)}:${bits(it.after)}" },
        ).joinToString("|")

    private fun delete(r: DeleteCheckResult): String =
        listOf(
            r.hardBlocks.joinToString(";") { sha16(it) },
            r.weekVolume?.let { "${it.monday}:${bits(it.before)}:${bits(it.after)}" } ?: "-",
            r.violations.joinToString(";", transform = ::violation),
            r.volumeUnit.name,
        ).joinToString("|")

    /** [block]'s text, or `THROWS` when the JVM throws: the Rust side must then panic too. */
    private fun attempt(block: () -> String): String =
        try {
            block()
        } catch (_: IllegalStateException) {
            "THROWS"
        } catch (_: IllegalArgumentException) {
            "THROWS"
        }

    private fun bits(value: Double): String = java.lang.Double.doubleToRawLongBits(value).toULong().toString(16).padStart(16, '0')

    private fun sha16(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
}
