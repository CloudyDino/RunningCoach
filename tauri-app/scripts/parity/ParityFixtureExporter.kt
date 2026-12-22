package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.withBasis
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
        Files.deleteIfExists(output.resolve("plan-corpus.tsv"))
        val cases = PlanGrid.cases.map { it.key to PlanGrid.request(it) } + extraCases()
        exportPlans(output.resolve("plan-corpus.tsv.gz"), cases)
        WritePathExporter.export(output.resolve("write-path-corpus.tsv.gz"), cases, ::encodeRequest)
        exportRules(output.resolve("rule-corpus.tsv"))
        RecordFormatExporter.export(output.resolve("record-formats.tsv"))
    }

    /**
     * Every PlanGrid case plus [extraCases], one row each: the full request (so the Rust side decodes it rather than
     * rebuilding fixture defaults), the validation outcome with each error's field and message, and for a plan its
     * workouts, weeks, intent and week-1 guard. Gzipped: the corpus is mostly hashes.
     */
    private fun exportPlans(
        path: Path,
        cases: List<Pair<String, PlanRequest>>,
    ) {
        val lines = ArrayList<String>(cases.size + 1)
        lines +=
            "# key\trequest\tstatus\tvalidation\tdefaultBits\tworkouts\tweeksSummary\tintentHash\tlongestWeek1Bits"
        for ((key, request) in cases) {
            val default = if (request.volumeCeiling == null) PlanRequestValidator.defaultCeiling(request) else null
            val prefix = listOf(key, encodeRequest(request)).joinToString("\t")
            when (val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = request.volumeCeiling ?: default))) {
                is PlanValidation.Ok -> {
                    val plan = PlanGenerator.generate(validation.spec)
                    lines +=
                        listOf(
                            prefix,
                            "PLAN",
                            "-",
                            default?.let(::bits) ?: "-",
                            workouts(plan),
                            weeks(plan),
                            intent(plan),
                            plan.longestWeek1Run?.let(::bits) ?: "-",
                        ).joinToString("\t")
                }
                is PlanValidation.Invalid ->
                    lines +=
                        "$prefix\tINVALID\t${validation.errors.joinToString(";") { "${it.field}=${b64(it.message)}" }}\t" +
                        "${default?.let(::bits) ?: "-"}\t-\t-\t-\t-"
                is PlanValidation.Blocked ->
                    lines += "$prefix\tBLOCKED\t${b64(validation.message)}\t${default?.let(::bits) ?: "-"}\t-\t-\t-\t-"
            }
        }
        java.util.zip.GZIPOutputStream(Files.newOutputStream(path)).use { out ->
            out.write(lines.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** Every field of [r], in a fixed text form the Rust parity test decodes field by field. */
    private fun encodeRequest(r: PlanRequest): String {
        fun opt(value: Double?) = value?.let(::bits) ?: "-"
        val anchor =
            r.anchor?.let {
                listOf(it.source.name, it.date, bits(it.distanceM), bits(it.timeSec), it.activityId?.let(::b64) ?: "-").joinToString(",")
            } ?: "-"
        val goal =
            when (val g = r.goal) {
                is PlanGoalInput.Race -> "RACE,${g.date ?: "-"},${bits(g.distanceM)}"
                is PlanGoalInput.Base -> "BASE,${g.weeks}"
                PlanGoalInput.Maintenance -> "MAINTENANCE"
                is PlanGoalInput.PostRace ->
                    "POST_RACE,${g.race?.let { "${it.raceDate}:${bits(it.raceDistanceM)}" } ?: "-"},${opt(g.vRace)}"
            }
        val b = r.basis
        val basis =
            listOf(
                opt(b.currentVolume),
                opt(b.recentLongestRun),
                b.currentVolumeEdited,
                opt(b.peakWeek),
                b.recentRuns.joinToString(";") { "${it.date}:${bits(it.volume)}" },
            ).joinToString(",")
        val a = r.availability
        val availability =
            listOf(
                a.days.entries.joinToString(";") { "${it.key}:${it.value.availability.name}:${it.value.capSec ?: "-"}" },
                a.earlierStretches.joinToString(";") { "${it.first}:${it.last}" },
                a.earlierVPre.entries.joinToString(";") { "${it.key}:${bits(it.value)}" },
            ).joinToString(",")
        return listOf(
            b64(r.name),
            r.method.id,
            anchor,
            goal,
            r.startDate ?: "-",
            r.runsPerWeek,
            r.unavailableDays.sortedBy { it.ordinal }.joinToString(";") { it.name },
            r.longRunDay.name,
            opt(r.volumeCeiling),
            r.today,
            basis,
            r.goalTimeSec ?: "-",
            r.downWeekEvery ?: "-",
            availability,
            r.limitedWeekdays.entries.sortedBy { it.key.ordinal }.joinToString(";") { "${it.key.name}:${it.value ?: "-"}" },
            r.distanceUnit.name,
            r.anchorProjected,
        ).joinToString("|")
    }

    /**
     * Requests beyond PlanGrid's Race axes (review D2): Base, Maintenance and Post-race goals, the 4-run Base
     * hill-sprint guard case, away stretches and limited days (held weeks and their rise-cap exemptions), multi-run
     * recent histories for the 1.3x 30-day spike guard, the edited-current-volume flag, and requests the validator
     * rejects or blocks.
     */
    private fun extraCases(): List<Pair<String, PlanRequest>> =
        buildList {
            val methods = listOf(DanielsMethod(), SinglesMethod())
            var index = 0
            fun unit() = if ((index / 2) % 3 == 0) DistanceUnit.KM else DistanceUnit.MI
            fun vdot() = if (index % 2 == 0) 33.8 else 50.0

            fun basic(
                method: TrainingMethod,
                runs: Int,
                miles: Double,
                vdot: Double,
                planType: PlanType = PlanType.RACE,
                weeks: Int = 12,
                raceDistanceM: Double = TEN_K_M,
                longRunDay: java.time.DayOfWeek = java.time.DayOfWeek.SUNDAY,
                postRace: RecoveryRace? = null,
                vRace: Double? = null,
                downWeekEvery: Int? = null,
            ): PlanRequest {
                val mile = PlanGrid.mile(method, vdot)
                return PlanFixtures.request(
                    method,
                    weeks = weeks,
                    runsPerWeek = runs,
                    longRunDay = longRunDay,
                    raceDistanceM = raceDistanceM,
                    ceiling = null,
                    anchor = PlanGrid.anchor(vdot),
                    currentVolume = miles * mile,
                    recentLongestRun = miles * 0.3 * mile,
                    downWeekEvery = downWeekEvery,
                    planType = planType,
                    baseWeeks = if (planType == PlanType.BASE) weeks else null,
                    postRace = postRace,
                    vRace = vRace,
                )
            }

            fun add(key: String, request: PlanRequest) {
                add("extra/${index++}/$key" to request)
            }

            // Base, Maintenance and Post-race goals.
            for (method in methods) {
                for (runs in 3..7) {
                    for (miles in listOf(12.0, 26.0, 45.0)) {
                        for (weeks in listOf(8, 12, 19)) {
                            add(
                                "${method.id}/BASE/r$runs/v$miles/w$weeks",
                                basic(method, runs, miles, vdot(), PlanType.BASE, weeks, downWeekEvery = if (index % 2 == 0) 4 else null)
                                    .copy(distanceUnit = unit()),
                            )
                        }
                        add(
                            "${method.id}/MAINTENANCE/r$runs/v$miles",
                            basic(method, runs, miles, vdot(), PlanType.MAINTENANCE).copy(distanceUnit = unit()),
                        )
                        for (distance in listOf(FIVE_K_M, HALF_MARATHON_M, MARATHON_M)) {
                            val race = RecoveryRace(PlanFixtures.START.minusDays(1).toKotlinLocalDate(), distance)
                            val v = vdot()
                            val current = miles * PlanGrid.mile(method, v)
                            add(
                                "${method.id}/POST_RACE/r$runs/v$miles/d${distance.toInt()}",
                                basic(method, runs, miles, v, PlanType.POST_RACE, postRace = race, vRace = current)
                                    .copy(distanceUnit = unit()),
                            )
                        }
                    }
                    for (distance in listOf(FIVE_K_M, HALF_MARATHON_M, MARATHON_M)) {
                        add("${method.id}/POST_RACE/athlete/r$runs/d${distance.toInt()}", PlanFixtures.postRaceRequest(method, distance, runsPerWeek = runs))
                    }
                }
            }

            // The 4-run Base hill-sprint guard: Daniels, 6 mi a week, the long run on Saturday, 3-5 runs.
            for (runs in 3..5) {
                for (weeks in listOf(8, 12, 19)) {
                    add(
                        "DANIELS/BASE/hill-guard/r$runs/w$weeks",
                        basic(DanielsMethod(), runs, 6.0, 33.8, PlanType.BASE, weeks, longRunDay = java.time.DayOfWeek.SATURDAY),
                    )
                }
            }

            // Away stretches and limited days: held weeks and their rise-cap exemptions.
            val start = PlanFixtures.START
            val variants: List<Pair<String, (TrainingMethod, Int, Int, Double) -> PlanRequest>> =
                listOf(
                    "away-week3" to { m, r, w, d ->
                        PlanFixtures.athleteRequest(m, r, w, availability = PlanFixtures.away(start.plusWeeks(2)..start.plusWeeks(2).plusDays(6)))
                            .copy(goal = PlanGoalInput.Race((PlanFixtures.request(m, weeks = w).goal as PlanGoalInput.Race).date, d))
                    },
                    "away-midweek5" to { m, r, w, d ->
                        PlanFixtures.athleteRequest(m, r, w, availability = PlanFixtures.away(start.plusWeeks(4).plusDays(1)..start.plusWeeks(4).plusDays(3)))
                            .copy(goal = PlanGoalInput.Race((PlanFixtures.request(m, weeks = w).goal as PlanGoalInput.Race).date, d))
                    },
                    "limited-wednesday" to { m, r, w, d ->
                        PlanFixtures.athleteRequest(m, r, w, limitedWeekdays = mapOf(java.time.DayOfWeek.WEDNESDAY to 30 * 60))
                            .copy(goal = PlanGoalInput.Race((PlanFixtures.request(m, weeks = w).goal as PlanGoalInput.Race).date, d))
                    },
                    "limited-days-week4" to { m, r, w, d ->
                        PlanFixtures.athleteRequest(
                            m,
                            r,
                            w,
                            availability =
                                PlanFixtures.away(
                                    start.plusWeeks(3)..start.plusWeeks(3).plusDays(6),
                                    availability = Availability.LIMITED,
                                    capSec = 40 * 60,
                                ),
                        ).copy(goal = PlanGoalInput.Race((PlanFixtures.request(m, weeks = w).goal as PlanGoalInput.Race).date, d))
                    },
                    "away-and-limited" to { m, r, w, d ->
                        PlanFixtures.athleteRequest(
                            m,
                            r,
                            w,
                            downWeekEvery = 4,
                            availability = PlanFixtures.away(start.plusWeeks(5)..start.plusWeeks(5).plusDays(9)),
                            limitedWeekdays = mapOf(java.time.DayOfWeek.TUESDAY to null, java.time.DayOfWeek.THURSDAY to 45 * 60),
                        ).copy(goal = PlanGoalInput.Race((PlanFixtures.request(m, weeks = w).goal as PlanGoalInput.Race).date, d))
                    },
                )
            for (method in methods) {
                for (distance in listOf(TEN_K_M, HALF_MARATHON_M, MARATHON_M)) {
                    for (runs in listOf(4, 5, 6)) {
                        for ((name, build) in variants) {
                            val weeks = if (index % 2 == 0) 12 else 19
                            add("${method.id}/$name/d${distance.toInt()}/r$runs/w$weeks", build(method, runs, weeks, distance).copy(distanceUnit = unit()))
                        }
                    }
                }
            }

            // Multi-run recent histories for the 1.3x 30-day spike guard.
            for (method in methods) {
                for (distance in listOf(FIVE_K_M, HALF_MARATHON_M, MARATHON_M)) {
                    for (runs in listOf(3, 5, 7)) {
                        val v = vdot()
                        val mile = PlanGrid.mile(method, v)
                        val base = basic(method, runs, 26.0, v, raceDistanceM = distance)
                        val kStart = start.toKotlinLocalDate()
                        fun before(days: Int) = start.minusDays(days.toLong()).toKotlinLocalDate()
                        add("${method.id}/edge-history/d${distance.toInt()}/r$runs", base.withBasis { copy(recentRuns = PlanFixtures.edgeHistory(method, kStart)) })
                        add(
                            "${method.id}/spike-history/d${distance.toInt()}/r$runs",
                            base.withBasis {
                                copy(recentRuns = listOf(28, 21, 17, 14, 10, 7, 3).map { RunVolume(before(it), (if (it == 10) 11.0 else 4.0) * mile) })
                            },
                        )
                        add(
                            "${method.id}/short-history/d${distance.toInt()}/r$runs",
                            base.withBasis {
                                copy(recentLongestRun = 5.0 * mile, recentRuns = listOf(26, 19, 12, 5).map { RunVolume(before(it), 5.0 * mile) })
                            },
                        )
                    }
                }
            }

            // The edited-current-volume flag.
            for (method in methods) {
                for (miles in listOf(12.0, 26.0, 45.0)) {
                    for (distance in listOf(TEN_K_M, MARATHON_M)) {
                        for (runs in listOf(4, 6)) {
                            for (edited in listOf(true, false)) {
                                val v = vdot()
                                val mile = PlanGrid.mile(method, v)
                                add(
                                    "${method.id}/edited-$edited/v$miles/d${distance.toInt()}/r$runs",
                                    basic(method, runs, miles, v, raceDistanceM = distance)
                                        .copy(volumeCeiling = 1.3 * miles * mile)
                                        .withBasis { copy(currentVolumeEdited = edited, peakWeek = if (edited) null else miles * mile * 1.2) },
                                )
                            }
                        }
                    }
                }
            }

            // Requests the validator rejects or blocks: the message and field are compared too.
            for (method in methods) {
                val ok = basic(method, 5, 26.0, 41.0)
                val mile = PlanGrid.mile(method, 41.0)
                add("${method.id}/invalid/runs8", ok.copy(runsPerWeek = 8))
                add("${method.id}/invalid/runs0", ok.copy(runsPerWeek = 0))
                add(
                    "${method.id}/invalid/long-run-day-unavailable",
                    ok.copy(unavailableDays = setOf(kotlinx.datetime.DayOfWeek.SUNDAY)),
                )
                add("${method.id}/invalid/too-few-days", ok.copy(unavailableDays = kotlinx.datetime.DayOfWeek.entries.take(4).toSet()))
                add("${method.id}/invalid/ceiling-below-current", ok.copy(volumeCeiling = 10.0 * mile))
                add("${method.id}/invalid/race-before-start", ok.copy(goal = PlanGoalInput.Race(PlanFixtures.TODAY.toKotlinLocalDate(), TEN_K_M)))
                add("${method.id}/invalid/race-date-missing", ok.copy(goal = PlanGoalInput.Race(null, TEN_K_M)))
                add("${method.id}/invalid/no-anchor", ok.copy(anchor = null))
                add("${method.id}/invalid/base-weeks-0", ok.copy(goal = PlanGoalInput.Base(0)))
                add("${method.id}/invalid/post-race-missing", ok.copy(goal = PlanGoalInput.PostRace(null, null)))
                add("${method.id}/invalid/down-weeks-1", ok.copy(downWeekEvery = 1))
                add("${method.id}/invalid/start-in-past", ok.copy(startDate = PlanFixtures.TODAY.minusDays(7).toKotlinLocalDate()))
            }
        }

    private fun workouts(plan: GeneratedPlan): String =
        plan.workouts.joinToString(";") { workout ->
            listOf(
                workout.day,
                workout.date,
                workout.weekIndex,
                workout.kind.name,
                bits(workout.volume),
                sha16(workout.name),
                sha16(workout.description),
                sha16(canonical(workout.steps)),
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

    /** The first 64 bits of [sha]: plenty to catch a difference, a quarter of the corpus size. */
    private fun sha16(value: String): String = sha(value).take(16)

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
