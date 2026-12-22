package com.runningcoach.domain

import com.runningcoach.testing.PlanGrid
import com.runningcoach.domain.rules.AwayRule
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.QualityRules
import com.runningcoach.domain.rules.SpreadLimits
import com.runningcoach.domain.rules.VolumeRules
import com.runningcoach.domain.rules.WeekSpreads
import com.runningcoach.domain.rules.workoutVolume
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import org.junit.jupiter.api.Test

/**
 * Writes the JVM-side source-of-truth corpus consumed by Rust integration tests.
 *
 * This file is injected into the oracle repository's desktopTest source set at runtime, so the
 * oracle repository itself remains unchanged.
 */
class ParityFixtureExporter {
    @Test
    fun exportParityFixtures() {
        val output = Path.of(checkNotNull(System.getenv("RC_PARITY_OUTPUT_DIR")))
        Files.createDirectories(output)
        exportPlans(output.resolve("plan-corpus.tsv"))
        exportRules(output.resolve("rule-corpus.tsv"))
    }

    private fun exportPlans(path: Path) {
        val lines = ArrayList<String>(PlanGrid.cases.size + 1)
        lines +=
            "# key\tmethod\tdistanceBits\truns\tweeks\tmilesBits\tceiling\tvdotBits\tunit\t" +
            "downWeeks\tpastPeak\tstatus\tdefaultBits\tworkouts\tweeksSummary\tintentHash\tlongestWeek1Bits"
        for (case in PlanGrid.cases) {
            val outcome = PlanGrid.outcome(case)
            val prefix =
                listOf(
                    case.key,
                    case.method.id,
                    bits(case.distanceM),
                    case.runs,
                    case.weeks,
                    bits(case.miles),
                    case.ceiling.name,
                    bits(case.vdot),
                    case.unit,
                    case.downWeeks,
                    case.pastPeak,
                ).joinToString("\t")
            when (outcome) {
                is PlanGrid.Outcome.NotOk ->
                    lines += "$prefix\tINVALID\t-\t-\t-\t${sha(outcome.validation)}\t-"
                is PlanGrid.Outcome.Plan -> {
                    val plan = outcome.plan
                    lines +=
                        listOf(
                            prefix,
                            "PLAN",
                            outcome.default?.let(::bits) ?: "-",
                            workouts(plan),
                            weeks(plan),
                            intent(plan),
                            plan.longestWeek1Run?.let(::bits) ?: "-",
                        ).joinToString("\t")
                }
            }
        }
        Files.write(path, lines.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8))
    }

    private fun workouts(plan: GeneratedPlan): String =
        plan.workouts.joinToString(";") { workout ->
            listOf(
                workout.day,
                workout.date,
                workout.weekIndex,
                workout.kind.name,
                bits(workout.volume),
                sha(workout.name),
                sha(workout.description),
                sha(canonical(workout.steps)),
            ).joinToString(",")
        }

    private fun weeks(plan: GeneratedPlan): String =
        plan.weeks.joinToString(";") { week ->
            listOf(
                week.index,
                week.fullWeek ?: "-",
                week.phase?.name ?: "-",
                week.downWeek,
                bits(week.volume),
            ).joinToString(",")
        }

    private fun intent(plan: GeneratedPlan): String {
        val i = plan.intent
        val race = i.raceWeek
        val raceSharpener =
            race
                ?.sharpener
                ?.let {
                    listOf(
                        it.reps,
                        it.repSec,
                        it.walkSec,
                        bits(it.repPaceDistanceM),
                        it.goalPaceReps,
                        it.daysBefore.first,
                        it.daysBefore.last,
                    ).joinToString(",")
                }.orElse("-")
        val text =
            listOf(
                i.planType.name,
                i.taperWeeks ?: "-",
                race?.sessions?.toString() ?: "-",
                race?.easyCuts?.joinToString(",") { bits(it) } ?: "-",
                race?.longRunDaysBefore?.toString() ?: "-",
                raceSharpener,
                i.downWeekIndexes.sorted().joinToString(","),
                i.replacedLongestRuns.toSortedMap().entries.joinToString(",") { "${it.key}:${bits(it.value)}" },
                i.replacedVolumes.toSortedMap().entries.joinToString(",") { "${it.key}:${bits(it.value)}" },
                i.runCaps?.toSortedMap()?.entries?.joinToString(",") { "${it.key}:${bits(it.value)}" } ?: "-",
                i.levels?.let { levels ->
                    listOf(
                        bits(levels.beforeWeek1),
                        levels.weeks.joinToString(",") { bits(it) },
                        levels.leadIn?.let(::bits) ?: "-",
                        levels.beforeLeadIn?.let(::bits) ?: "-",
                    ).joinToString(":")
                } ?: "-",
                i.builtOn?.toString() ?: "-",
                i.recoveryFrom?.toString() ?: "-",
                i.recoveryDistanceM?.let(::bits) ?: "-",
                i.danielsMaxRun?.let(::bits) ?: "-",
                i.guardHeldWeeks.sorted().joinToString(","),
            ).joinToString("|")
        return sha(text)
    }

    private fun exportRules(path: Path) {
        val lines =
            mutableListOf(
                "# scenario\tmodule\tresult",
                weekSpreadScenario(),
                qualityRuleScenario(),
                threeZoneScenario(),
                layoffScenario(),
                awayScenario(),
                volumeScenario(),
            )
        Files.write(path, lines.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * The Away card over a steady 4-week plan with one UNAVAILABLE away stretch (AC 61–68): four workouts
     * removed inside the stretch and the return window's runs rewritten to one easy step each, capped by the
     * graded return of the last clean week. Serialises each draft and every change so the Rust port is held
     * to the same workouts, edits and encodability.
     */
    private fun awayScenario(): String {
        val workouts =
            (0..3).flatMap { w ->
                val easy = if (w == 0) 4.0 else 5.0
                val long = if (w == 0) 8.0 else 10.0
                listOf(
                    RuleFixtures.workout((100 + 7 * w).toLong(), 7 * w, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 2).toLong(), 7 * w + 2, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 4).toLong(), 7 * w + 4, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 6).toLong(), 7 * w + 6, listOf(RuleFixtures.longMi(long))),
                )
            }
        val plan = RuleFixtures.plan(workouts)
        val span =
            CalendarSpan(
                -1,
                SpanKind.AWAY,
                java.time.LocalDate.of(2027, 3, 14).toKotlinLocalDate(),
                java.time.LocalDate.of(2027, 3, 20).toKotlinLocalDate(),
                "",
                null,
                Availability.UNAVAILABLE,
            )
        val input =
            RuleFixtures.input(plan, java.time.LocalDate.of(2027, 3, 9))
                .copy(runsPerWeek = 4, calendarSpans = listOf(span))
        val drafts = AwayRule.drafts(input)
        val changes = AwayRule.changes(input)
        val draftsStr = drafts.joinToString(";") { "${it.ruleId}:${sha(it.reason)}:${it.encodable}" }
        val changesStr =
            changes.joinToString(";") { c ->
                val name = c.replacement?.let { sha(it.name) } ?: "-"
                val desc = c.replacement?.let { sha(it.description.orEmpty()) } ?: "-"
                val written = c.written?.let { sha(it) } ?: "-"
                "${c.workout.workout.id}:$name:$desc:$written"
            }
        return "away-stretch\tAwayRule\t${draftsStr}||${changesStr}"
    }

    /**
     * The §6 volume rules over a steady two-week plan with a weekly ceiling (AC 46, 76–80) and a long run over
     * the method's share (AC 48, 49): rule 1's weekly cuts and per-run advisories plus its spike-guard
     * advisories, and rule 2's long-run cuts. Serialises each draft's identity fields, reason, finding,
     * problem, title, action, date, compared values, uncovered runs and edits so the Rust port is held to the
     * same cards.
     */
    private fun volumeScenario(): String {
        val workouts =
            (0..1).flatMap { w ->
                val easy = if (w == 0) 4.0 else 5.0
                val long = if (w == 0) 8.0 else 10.0
                listOf(
                    RuleFixtures.workout((100 + 7 * w).toLong(), 7 * w, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 2).toLong(), 7 * w + 2, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 4).toLong(), 7 * w + 4, listOf(RuleFixtures.easyMi(easy))),
                    RuleFixtures.workout((100 + 7 * w + 6).toLong(), 7 * w + 6, listOf(RuleFixtures.longMi(long))),
                )
            }
        val plan = RuleFixtures.plan(workouts)
        val input =
            RuleFixtures.input(plan, java.time.LocalDate.of(2027, 3, 1))
                .copy(runsPerWeek = 4, volumeCeiling = 22.0)
        val rule1 = VolumeRules.rule1(input)
        val rule2 = VolumeRules.rule2(input)
        val r1 = rule1.joinToString(";") { volumeDraft(it) }
        val r2 = rule2.joinToString(";") { volumeDraft(it) }
        return "volume-ceiling\tVolumeRules\t$r1||$r2"
    }

    /** One draft's parity-relevant fields: identity, text, action, date, compared values, uncovered and edits. */
    private fun volumeDraft(d: com.runningcoach.domain.rules.RuleDraft): String =
        listOf(
            d.ruleId,
            d.groupKey ?: "-",
            sha(d.reason),
            sha(d.citation),
            d.currentValue?.let(::sha) ?: "-",
            d.proposedValue?.let(::sha) ?: "-",
            d.finding?.let(::sha) ?: "-",
            d.problem ?: "-",
            d.title?.let(::sha) ?: "-",
            d.action?.toString() ?: "-",
            d.change?.toString() ?: "-",
            d.date?.toString() ?: "-",
            d.target?.workout?.id?.toString() ?: "-",
            d.subject?.workout?.id?.toString() ?: "-",
            d.afterSteps?.let { sha(canonical(it)) } ?: "-",
            d.comparedValues.joinToString(",") { sha(it) },
            d.uncovered.sorted().joinToString(","),
            d.notes.joinToString(",") { sha(it) },
            d.edits.joinToString(",") { "${it.run.workout.id}:${bits(it.cut)}:${sha(canonical(it.steps))}" },
        ).joinToString(":")

    private fun weekSpreadScenario(): String {
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 1, listOf(RuleFixtures.easyMi(2.25))),
                    RuleFixtures.workout(
                        2,
                        3,
                        listOf(
                            RuleFixtures.easyMi(0.5, StepLabels.WARM_UP).copy(intensity = StepIntensity.WARMUP),
                            RuleFixtures.tRep(1.25),
                            RuleFixtures.easyMi(0.5, StepLabels.COOL_DOWN).copy(intensity = StepIntensity.COOLDOWN),
                        ),
                    ),
                    RuleFixtures.workout(3, 6, listOf(RuleFixtures.longMi(4.0))),
                ),
            )
        val input = RuleFixtures.input(plan)
        val spread =
            WeekSpreads.spread(
                input,
                plan,
                0,
                RuleFixtures.mi(7.0),
                SpreadLimits(mustCut = { 0.0 }, chainNeed = 0.0),
            )
        val edits =
            spread.cuts.joinToString(";") {
                "${it.run.workout.id}:${bits(it.cut)}:${bits(workoutVolume(plan, it.run, it.steps))}:${sha(canonical(it.steps))}"
            }
        return listOf(
            "user-example",
            "WeekSpread",
            listOf(
                bits(spread.left),
                spread.unreadable,
                bits(spread.easyFloor),
                spread.first.sorted().joinToString(",") { it.name },
                spread.chainHeld,
                spread.anyRun,
                spread.editable,
                spread.shareCap?.let(::bits) ?: "-",
                spread.shareAlongside,
                spread.overShare.sorted().joinToString(","),
                edits,
            ).joinToString("|"),
        ).joinToString("\t")
    }

    private fun qualityRuleScenario(): String {
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 0, listOf(RuleFixtures.easyMi(5.0))),
                    RuleFixtures.workout(2, 1, RuleFixtures.session(4, RuleFixtures.tRep())),
                    RuleFixtures.workout(3, 3, listOf(RuleFixtures.easyMi(5.0))),
                    RuleFixtures.workout(4, 6, listOf(RuleFixtures.longMi(8.0))),
                ),
            )
        val result = QualityRules.rule3(RuleFixtures.input(plan)).joinToString(";") { qualityDraft(it) }
        return "four-t-reps\tQualityRules\t$result"
    }

    private fun qualityDraft(draft: com.runningcoach.domain.rules.RuleDraft): String =
        listOf(
            draft.ruleId,
            draft.target?.workout?.id ?: draft.subject?.workout?.id ?: "-",
            sha(draft.reason),
            draft.afterSteps?.let { steps -> sha(canonical(steps)) } ?: "-",
            draft.comparedValues.joinToString(",") { v -> sha(v) },
        ).joinToString(":")

    /**
     * Rule 3 over a session reaching three zones (E warm-up, T reps, R reps): the session's zone volumes in the
     * order its steps reach them, the week's zone distance (summed in that order, as `groupBy` keeps it) and the
     * drafts, whose compared values quote that week distance. A hash-ordered zone map changes the sum's last bit.
     */
    private fun threeZoneScenario(): String {
        val jog = LeafStep(StepLabels.JOG, 60, null, null, RuleFixtures.D_BANDS.rest, StepIntensity.REST)
        val mixed =
            listOf(
                LeafStep(StepLabels.WARM_UP, null, RuleFixtures.mi(1.3), DistanceUnit.MI, RuleFixtures.D_BANDS.e, StepIntensity.WARMUP),
                RepeatBlock(4, listOf(RuleFixtures.tRep(1.1), jog)),
                RepeatBlock(5, listOf(RuleFixtures.rRep(0.3), jog)),
                LeafStep(StepLabels.COOL_DOWN, null, RuleFixtures.mi(0.7), DistanceUnit.MI, RuleFixtures.D_BANDS.e, StepIntensity.COOLDOWN),
            )
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 0, listOf(RuleFixtures.easyMi(5.3))),
                    RuleFixtures.workout(2, 1, mixed),
                    RuleFixtures.workout(3, 3, listOf(RuleFixtures.easyMi(5.3))),
                    RuleFixtures.workout(4, 6, listOf(RuleFixtures.longMi(8.7))),
                ),
            )
        val session = plan.workouts.single { it.workout.id == 2L }
        val zones = session.zoneDistanceM.entries.joinToString(",") { "${it.key.name}:${bits(it.value)}" }
        val week = bits(plan.week(0).sumOf { it.zoneDistanceM.values.sum() })
        val drafts = QualityRules.rule3(RuleFixtures.input(plan)).joinToString(";") { qualityDraft(it) }
        return "three-zones\tQualityRules\t$zones|$week|$drafts"
    }

    private fun layoffScenario(): String {
        val plan =
            RuleFixtures.plan(
                (10..40).map { day ->
                    RuleFixtures.workout(day.toLong(), day, listOf(RuleFixtures.easyMi(4.0)))
                },
            )
        val today = java.time.LocalDate.of(2027, 3, 17)
        val activities = (2..3).map { RunActivityFixture.on(it, RuleFixtures.START) }
        val input =
            RuleFixtures.input(plan, today).copy(
                activities = activities,
                activitiesFrom = RuleFixtures.START.toKotlinLocalDate(),
                runsPerWeek = 4,
            )
        val layoff = checkNotNull(LayoffRule.layoff(input))
        val drafts = LayoffRule.rule0(input)
        val targets =
            drafts.mapNotNull { draft ->
                draft.target?.workout?.id?.let { id ->
                    "$id:${draft.afterSteps?.singleOrNull()?.let { leaf -> bits((leaf as LeafStep).volume(VolumeUnit.DISTANCE_M, false)) } ?: "-"}"
                }
            }
        return "ten-day-gap\tLayoffRule\t${layoff.first}|${layoff.last}|${targets.joinToString(";")}|${drafts.joinToString(";") { sha(it.reason) }}"
    }

    private fun canonical(nodes: List<StepNode>): String =
        nodes.joinToString(";") { node ->
            when (node) {
                is LeafStep ->
                    listOf(
                        "L",
                        node.label?.let(::b64) ?: "-",
                        node.durationSec ?: "-",
                        node.distanceM?.let(::bits) ?: "-",
                        node.distanceUnit?.name ?: "-",
                        node.pace?.let { "${bits(it.fastSecPerMi)},${bits(it.slowSecPerMi)}" } ?: "-",
                        node.intensity.name,
                        node.unreadPaceUnits?.let(::b64) ?: "-",
                        node.statedPace?.let(::bits) ?: "-",
                    ).joinToString(",")
                is RepeatBlock ->
                    listOf("R", node.reps, canonical(node.steps).let(::b64)).joinToString(",")
            }
        }

    private fun bits(value: Double): String = java.lang.Double.doubleToRawLongBits(value).toString(16).padStart(16, '0')

    private fun b64(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun sha(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun String?.orElse(other: String): String = this ?: other

    object RunActivityFixture {
        fun on(day: Int, start: java.time.LocalDate): RunActivity =
            RunActivity(
                id = "run-$day",
                startDateLocal = start.plusDays(day.toLong()).atTime(7, 0).toKotlinLocalDateTime(),
                type = "Run",
                distanceM = 5000.0,
                movingTimeSec = 1800,
                elapsedTimeSec = 1800,
                race = false,
                pairedEventId = null,
            )
    }
}
