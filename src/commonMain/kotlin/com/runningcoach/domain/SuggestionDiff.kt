package com.runningcoach.domain

/**
 * One row of an Away card's plan diff (SPEC AC 62): the workout's date as [label], its title [now] and the title it
 * becomes, [proposed]; null when it is removed.
 */
data class PlanDiffLine(
    val label: String,
    val now: String,
    val proposed: String?,
)

/**
 * A workout as a suggestion shows it: its title, its steps (null when unparsed) and its workout text. [shown] is the
 * title and text as the diff compares them, rendered as the other pane is so the two differ only where the workout
 * does; display only, never written or compared.
 */
data class WorkoutSnapshot(
    val name: String,
    val steps: List<StepNode>?,
    val text: String,
    val shown: String = "$name\n$text",
)

enum class Change { SAME, ADDED, REMOVED }

/**
 * Stands in for a step the encoder cannot write, in a previewed after text that has no original line for it; a diff
 * never shows it ([diffLines]).
 */
const val INCOMPLETE_STEP = "(step without amount or pace)"

/** The encoder's default intensity token, which says nothing a reader needs; a diff never shows it ([diffLines]). */
private val ACTIVE_INTENSITY = Regex("""\s*intensity=active\b""")
private val INCOMPLETE_STEP_MARK = Regex("""\s*""" + Regex.escape(INCOMPLETE_STEP))

/**
 * One line of a before/after diff; a [Change.SAME] line is unchanged in both panes. A changed line's [spans] are the
 * character ranges that differ from the line it replaces, or the whole line when it replaces none.
 */
data class DiffLine(
    val text: String,
    val change: Change,
    val spans: List<IntRange> = emptyList(),
)

/**
 * Line diff of [before] against [after] along their longest common subsequence; removals precede additions at a change.
 * Encoder noise ([ACTIVE_INTENSITY], [INCOMPLETE_STEP]) is stripped first (SPEC AC 119). Within a change the k-th removed
 * line pairs with the k-th added one, and each highlights only what lies between their common prefix and suffix (SPEC
 * AC 118).
 */
fun diffLines(
    before: String,
    after: String,
): List<DiffLine> {
    val a = before.lines().map(::withoutNoise)
    val b = after.lines().map(::withoutNoise)
    // common[i][j]: longest common subsequence of a[i..] and b[j..].
    val common = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.indices.reversed()) {
        for (j in b.indices.reversed()) {
            common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
    }
    val diff = mutableListOf<DiffLine>()
    var i = 0
    var j = 0
    while (i < a.size || j < b.size) {
        when {
            i < a.size && j < b.size && a[i] == b[j] -> {
                diff += DiffLine(a[i], Change.SAME)
                i++
                j++
            }
            j == b.size || (i < a.size && common[i + 1][j] >= common[i][j + 1]) -> diff += DiffLine(a[i++], Change.REMOVED)
            else -> diff += DiffLine(b[j++], Change.ADDED)
        }
    }
    return withSpans(diff)
}

/** [line] without the encoder's default intensity token and the incomplete-step marker. */
private fun withoutNoise(line: String): String = line.replace(ACTIVE_INTENSITY, "").replace(INCOMPLETE_STEP_MARK, "")

/** [diff] with each changed line's [DiffLine.spans]: paired lines by common prefix and suffix, unpaired ones whole. */
private fun withSpans(diff: List<DiffLine>): List<DiffLine> {
    val out = mutableListOf<DiffLine>()
    var k = 0
    while (k < diff.size) {
        if (diff[k].change == Change.SAME) {
            out += diff[k++]
            continue
        }
        val removed = diff.drop(k).takeWhile { it.change == Change.REMOVED }
        val added = diff.drop(k + removed.size).takeWhile { it.change == Change.ADDED }
        val pairs = minOf(removed.size, added.size)
        val spans = removed.zip(added).map { (r, a) -> changedSpans(r.text, a.text) }
        out += removed.mapIndexed { n, r -> r.copy(spans = if (n < pairs) spans[n].first else whole(r.text)) }
        out += added.mapIndexed { n, a -> a.copy(spans = if (n < pairs) spans[n].second else whole(a.text)) }
        k += removed.size + added.size
    }
    return out
}

/** The range of [old] and of [new] between their common prefix and suffix; empty for a side with nothing there. */
private fun changedSpans(
    old: String,
    new: String,
): Pair<List<IntRange>, List<IntRange>> {
    val prefix = old.commonPrefixWith(new).length
    val suffix = old.drop(prefix).commonSuffixWith(new.drop(prefix)).length
    return nonEmpty(prefix until old.length - suffix) to nonEmpty(prefix until new.length - suffix)
}

private fun whole(text: String): List<IntRange> = nonEmpty(text.indices)

private fun nonEmpty(range: IntRange): List<IntRange> = if (range.isEmpty()) emptyList() else listOf(range)
