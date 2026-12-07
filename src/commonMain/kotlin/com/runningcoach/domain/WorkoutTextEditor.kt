package com.runningcoach.domain

import kotlin.math.roundToInt

/**
 * Rewrites an existing workout's `description` for an edited step list, touching only the edited lines.
 *
 * intervals.icu reads every paced step back with both a distance and a duration and nothing saying which one
 * the author wrote, so re-encoding a read-back doc silently turns `3mi` into `1710s`. Here every unchanged step
 * line is copied verbatim, and a changed step keeps its original line's unit, plus its amount text when that
 * amount is unchanged. An inserted step (such as a split-off injury-cut marker) takes the unit of the line it is
 * placed next to. A written step's pace is per mile or per kilometre as its line's, else as the line beside it, else as
 * the description's first pace (QA-6).
 */
object WorkoutTextEditor {
    private val STEP_LINE = Regex("""^\s*-\s""")
    private val REPEAT_LINE = Regex("""(?:^|\s)(\d+)x\s*$""")
    private val DISTANCE_AMOUNT = Regex("""^\d+(?:\.\d+)?(mi|km)$""")
    private val TIME_AMOUNT = Regex("""^(?:\d+(?:\.\d+)?[hms])+$""")
    private val PACE_TARGET = Regex("""\d+:\d{2}/(mi|km)\b""")

    // One pace written alone (`5:00/km`), not either end of a range.
    private val SINGLE_PACE = Regex("""(?<![-\d:])\d+:\d{2}/(?:mi|km)(?![-\w])""")
    private val WHITESPACE = Regex("""\s+""")
    private val TOP_LEVEL_SEPARATOR = listOf("")

    /**
     * [description] with [before] (the doc intervals.icu parsed from it) edited into [after]; null when the
     * description's step lines do not line up with [before], or a changed step's unit cannot be known. A step written
     * where no line says its pace unit has its pace per [paceUnit], the plan's unit.
     */
    fun edit(
        description: String,
        before: List<StepNode>,
        after: List<StepNode>,
        paceUnit: DistanceUnit = DistanceUnit.MI,
    ): String? {
        val lines = description.split("\n")
        val located = locate(lines, before) ?: return null
        val edits = Edits(lines, paceUnitOf(description) ?: paceUnit)
        return if (edits.apply(located, after, TOP_LEVEL_SEPARATOR)) edits.render() else null
    }

    /**
     * [description] with each line intervals.icu parsed into one of [steps] written as [WorkoutEncoder.encodeLeaf] writes
     * that step, in the line's unit with its amount as [WorkoutEncoder.shownAmount] shows it; every other line, and a
     * step the encoder cannot write, stays as it is. Null when the description's step lines do not line up with [steps].
     * For display: two texts normalised alike differ only where their steps do, whatever amount text each line had, and
     * [edit] still lines the result up with [steps].
     */
    fun normalised(
        description: String,
        steps: List<StepNode>,
    ): String? {
        val lines = description.split("\n").toMutableList()
        val paceUnit = paceUnitOf(description) ?: DistanceUnit.MI

        fun normalise(located: Located) {
            when (val node = located.node) {
                is LeafStep -> {
                    val i = located.lines.single()
                    lines[i] = encodedInPlace(node, lines[i], paceUnit) ?: lines[i]
                }
                is RepeatBlock -> located.children.forEach(::normalise)
            }
        }
        locate(lines, steps)?.forEach(::normalise) ?: return null
        return lines.joinToString("\n")
    }

    /**
     * [steps]' top-level single steps as [description]'s lines write them: each in its line's unit and carrying only
     * that amount, so its amount is the one an [edit] writes for it. A repeat block, or a step that cannot be written in
     * its line's unit, is null. Null when the description's step lines do not line up with [steps].
     */
    fun asWritten(
        description: String,
        steps: List<StepNode>,
    ): List<LeafStep?>? {
        val lines = description.split("\n")
        return locate(lines, steps)?.map { located ->
            (located.node as? LeafStep)?.let { leaf -> amountOf(lines[located.lines.single()])?.let { inUnit(leaf, it.unit) } }
        }
    }

    /**
     * [step] as the encoder writes it in [line]'s unit and pace unit (else [paceUnit]), its amount as shown; null when it
     * cannot be written so.
     */
    private fun encodedInPlace(
        step: LeafStep,
        line: String,
        paceUnit: DistanceUnit,
    ): String? {
        val amount = amountOf(line) ?: return null
        val inLineUnit = inUnit(step, amount.unit) ?: return null
        if (!WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(inLineUnit)))) return null
        return WorkoutEncoder.encodeLeaf(inLineUnit, WorkoutEncoder.shownAmount(inLineUnit), amount.paceUnit ?: paceUnit)
    }

    /** A step node of the original doc with the description line indices it was parsed from. */
    private class Located(
        val node: StepNode,
        val lines: List<Int>,
        val children: List<Located>,
    )

    /** The amount token of a step line; [unit] is null for a time amount. [paceUnit] is the line's pace unit, null with no pace. */
    private class Amount(
        val token: String,
        val unit: DistanceUnit?,
        val paceUnit: DistanceUnit?,
    )

    /** The unit of the first pace target in [text] (`5:49/km-6:28/km`), null with none. */
    private fun paceUnitOf(text: String): DistanceUnit? = PACE_TARGET.find(text)?.let { unitNamed(it.groupValues[1]) }

    private fun unitNamed(label: String): DistanceUnit = if (label == DistanceUnit.MI.label) DistanceUnit.MI else DistanceUnit.KM

    private fun isStep(line: String) = STEP_LINE.containsMatchIn(line)

    /** A step line intervals.icu parses as a step: a bullet with an amount; a bullet with none (`- Bring water`) is a note. */
    private fun isParsedStep(line: String) = isStep(line) && amountOf(line) != null

    private fun repeatReps(line: String): Int? =
        if (isStep(line)) {
            null
        } else {
            REPEAT_LINE
                .find(line)
                ?.groupValues
                ?.get(1)
                ?.toInt()
        }

    private fun locate(
        lines: List<String>,
        nodes: List<StepNode>,
    ): List<Located>? {
        var cursor = 0

        fun nextStructural(): Int? {
            while (cursor < lines.size && !isParsedStep(lines[cursor]) && repeatReps(lines[cursor]) == null) cursor++
            return if (cursor < lines.size) cursor++ else null
        }

        val located =
            nodes.map { node ->
                val at = nextStructural() ?: return null
                when (node) {
                    is LeafStep -> if (isParsedStep(lines[at])) Located(node, listOf(at), emptyList()) else return null
                    is RepeatBlock -> {
                        if (repeatReps(lines[at]) != node.reps) return null
                        val children =
                            node.steps.mapIndexed { i, step ->
                                val child = at + 1 + i
                                if (child >= lines.size || !isParsedStep(lines[child])) return null
                                Located(step, listOf(child), emptyList())
                            }
                        cursor = at + 1 + node.steps.size
                        Located(node, listOf(at) + children.flatMap { it.lines }, children)
                    }
                }
            }
        return if (nextStructural() == null) located else null
    }

    private fun amountOf(line: String): Amount? {
        val paceUnit = paceUnitOf(line)
        return line
            .trim()
            .removePrefix("-")
            .trim()
            .split(WHITESPACE)
            .firstNotNullOfOrNull { token ->
                DISTANCE_AMOUNT.find(token)?.let { Amount(token, unitNamed(it.groupValues[1]), paceUnit) }
                    ?: if (TIME_AMOUNT.matches(token)) Amount(token, null, paceUnit) else null
            }
    }

    /**
     * A step with no original line, its pace per [paceUnit]; refused when it carries a distance without saying its unit, or
     * has no pace target the encoder could write ([writesPace]).
     */
    private fun encodeNewLeaf(
        step: LeafStep,
        paceUnit: DistanceUnit,
    ): String? =
        if ((step.distanceM != null && step.distanceUnit == null) || !writesPace(step)) {
            null
        } else {
            WorkoutEncoder.encodeLeaf(step, paceUnit = paceUnit)
        }

    /**
     * Whether the encoder can write [step]'s target: it has a pace, or is a stride or hill sprint run by feel. A step
     * written outside the app may have none (a heart-rate target), and an edit of its line is then refused, not thrown.
     */
    private fun writesPace(step: LeafStep): Boolean = step.pace != null || WorkoutClassifier.mayOmitPace(step)

    /** [node] written new, beside [neighbour]'s line when it has one, its paces per that line's unit, else [paceUnit]. */
    private fun encodeNew(
        node: StepNode,
        paceUnit: DistanceUnit,
        neighbour: Amount? = null,
    ): List<String>? {
        val unit = neighbour?.paceUnit ?: paceUnit
        return when (node) {
            is LeafStep -> encodeNewLeaf(inUnitOf(node, neighbour), unit)?.let(::listOf)
            is RepeatBlock -> listOf("${node.reps}x") + node.steps.map { encodeNewLeaf(inUnitOf(it, neighbour), unit) ?: return null }
        }
    }

    /**
     * [leaf] in [neighbour]'s unit when it carries that amount: a read-back leaf has both a distance and a duration,
     * so without this an inserted step would be written as a distance next to timed steps.
     */
    private fun inUnitOf(
        leaf: LeafStep,
        neighbour: Amount?,
    ): LeafStep = neighbour?.let { inUnit(leaf, it.unit) } ?: leaf

    /** [leaf] written in [unit] (time when null), converting its other amount at its pace; null when it cannot be. */
    private fun inUnit(
        leaf: LeafStep,
        unit: DistanceUnit?,
    ): LeafStep? {
        // The same one estimate the rules measure volume with, so written amounts agree with them. A walk is written as
        // the distance it covers, though no running distance counts it (QA-24): this is the step's amount, not volume.
        val seconds = leaf.volume(VolumeUnit.TIME_SEC).takeIf { it > 0.0 }?.roundToInt()
        val metres = leaf.volume(VolumeUnit.DISTANCE_M, walksCounted = true).takeIf { it > 0.0 }
        return when {
            unit == null -> seconds?.let { leaf.copy(durationSec = it, distanceM = null, distanceUnit = null) }
            else -> metres?.let { leaf.copy(distanceM = it, distanceUnit = unit, durationSec = null) }
        }
    }

    private fun rewriteLeaf(
        before: LeafStep,
        line: String,
        after: LeafStep,
        paceUnit: DistanceUnit,
    ): String? {
        if (after == before) return line
        val original = amountOf(line) ?: return null
        val unit = original.unit
        // A step that cannot be written in its line's unit is refused rather than switched to another unit.
        val step = inUnit(after, unit)?.takeIf(::writesPace) ?: return null
        val amountUnchanged = if (unit != null) step.distanceM == before.distanceM else step.durationSec == before.durationSec
        val linePaceUnit = original.paceUnit ?: paceUnit
        val encoded =
            WorkoutEncoder.encodeLeaf(
                step,
                if (amountUnchanged) original.token else WorkoutEncoder.amount(step),
                linePaceUnit,
            )
        // A single pace the edit leaves as it was keeps its own text, rather than the band it reads back as.
        val single = SINGLE_PACE.find(line)?.value
        val pace = step.pace
        return if (single != null && pace != null && pace == before.pace) encoded.replace(pace.wireText(linePaceUnit), single) else encoded
    }

    /** Edits of [lines]; a step written where no line beside it says its pace unit has its pace per [paceUnit]. */
    private class Edits(
        private val lines: List<String>,
        private val paceUnit: DistanceUnit,
    ) {
        private val replaced = mutableMapOf<Int, List<String>>()

        private fun current(i: Int) = replaced[i] ?: listOf(lines[i])

        fun render(): String = lines.indices.flatMap(::current).joinToString("\n")

        /** Edits [before] into [after], pairing unchanged nodes by longest common subsequence. */
        fun apply(
            before: List<Located>,
            after: List<StepNode>,
            separator: List<String>,
        ): Boolean {
            var b = 0
            var a = 0
            for ((matchB, matchA) in commonPairs(before.map { it.node }, after) + (before.size to after.size)) {
                if (!hunk(before, b, matchB, after.subList(a, matchA), separator)) return false
                b = matchB + 1
                a = matchA + 1
            }
            return true
        }

        /** Changed nodes pair up in order; leftover old nodes are dropped and leftover new nodes inserted. */
        private fun hunk(
            before: List<Located>,
            from: Int,
            to: Int,
            news: List<StepNode>,
            separator: List<String>,
        ): Boolean {
            val olds = before.subList(from, to)
            olds.zip(news).forEach { (old, new) -> if (!rewrite(old, new)) return false }
            olds.drop(news.size).forEach { remove(it, separator) }
            val inserted = news.drop(olds.size)
            if (inserted.isEmpty()) return true
            val anchorAfter = olds.lastOrNull() ?: before.getOrNull(from - 1)
            val neighbourLine = anchorAfter?.lines?.last() ?: before.getOrNull(to)?.lines?.first()
            val neighbour = neighbourLine?.let { amountOf(lines[it]) }
            val added = inserted.map { encodeNew(it, paceUnit, neighbour) ?: return false }
            if (anchorAfter != null) {
                val last = anchorAfter.lines.last()
                replaced[last] = current(last) + added.flatMap { separator + it }
            } else {
                val first = before.getOrNull(to)?.lines?.first() ?: return false
                replaced[first] = added.flatMap { it + separator } + current(first)
            }
            return true
        }

        private fun rewrite(
            old: Located,
            new: StepNode,
        ): Boolean {
            val node = old.node
            when {
                node is LeafStep && new is LeafStep -> {
                    val i = old.lines.single()
                    replaced[i] = listOf(rewriteLeaf(node, lines[i], new, paceUnit) ?: return false)
                }
                node is RepeatBlock && new is RepeatBlock -> {
                    val header = old.lines.first()
                    if (node.reps != new.reps) {
                        val match = REPEAT_LINE.find(lines[header])!!
                        val digits = match.groupValues[1]
                        val start = match.range.first + match.value.indexOf(digits)
                        replaced[header] = listOf(lines[header].replaceRange(start, start + digits.length, new.reps.toString()))
                    }
                    return apply(old.children, new.steps, emptyList())
                }
                else -> {
                    replaced[old.lines.first()] = encodeNew(new, paceUnit) ?: return false
                    old.lines.drop(1).forEach { replaced[it] = emptyList() }
                }
            }
            return true
        }

        /** Drops [old]'s lines and, between top-level nodes, one adjacent blank separator. */
        private fun remove(
            old: Located,
            separator: List<String>,
        ) {
            old.lines.forEach { replaced[it] = emptyList() }
            if (separator.isEmpty()) return
            val blank =
                listOf(old.lines.last() + 1, old.lines.first() - 1).firstOrNull {
                    it in lines.indices &&
                        it !in replaced &&
                        lines[it].isBlank()
                }
            if (blank != null) replaced[blank] = emptyList()
        }
    }

    /** Index pairs of a longest common subsequence of [a] and [b], in order. */
    private fun <T> commonPairs(
        a: List<T>,
        b: List<T>,
    ): List<Pair<Int, Int>> {
        val len = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                len[i][j] = if (a[i] == b[j]) len[i + 1][j + 1] + 1 else maxOf(len[i + 1][j], len[i][j + 1])
            }
        }
        val pairs = mutableListOf<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> pairs += (i++ to j++)
                len[i + 1][j] >= len[i][j + 1] -> i++
                else -> j++
            }
        }
        return pairs
    }
}
