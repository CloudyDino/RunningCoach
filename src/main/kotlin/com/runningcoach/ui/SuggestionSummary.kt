package com.runningcoach.ui

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import java.time.LocalDate

/** One row of the Dashboard's suggestions summary: a kind's [title] and a one-line [detail]. */
data class SummaryRow(
    val title: String,
    val detail: String,
)

/** How many rows the Dashboard's suggestions summary shows. */
const val SUMMARY_ROWS = 3

/**
 * The Dashboard's suggestions summary in [units]: one row per kind of actionable suggestion, as the triage list groups
 * them ([triage]), then the advisory ones in one row, at most [limit] rows. [input] is the analysis a Realign card's
 * chart is drawn from, null when not known.
 */
internal fun suggestionSummary(
    suggestions: List<Suggestion>,
    input: AnalysisInput?,
    units: Units,
    limit: Int = SUMMARY_ROWS,
): List<SummaryRow> {
    val sorted = triage(suggestions)
    val information =
        sorted.information.takeIf { it.isNotEmpty() }?.let {
            SummaryRow("For information", "${count(it.size, "suggestion")} RunningCoach won't write")
        }
    return (sorted.groups.map { summaryRow(it, input, units) } + listOfNotNull(information)).take(limit)
}

/** [group]'s summary row: a Realign card's peak, the next away period, a batch of trims, or the kind's first card. */
private fun summaryRow(
    group: SuggestionGroup,
    input: AnalysisInput?,
    units: Units,
): SummaryRow {
    val first = group.suggestions.first()
    val single = group.suggestions.size == 1
    return when (group.kind) {
        REALIGN_KIND -> {
            val proposal = (first.action as? SuggestionAction.Realign)?.proposal
            val peak =
                proposal?.let { p -> input?.let { realignChart(it, p) } }?.let { realignVerdict(it, units).firstOrNull() }
            SummaryRow("Realign the plan", peak?.let { (label, figures) -> "$label $figures" } ?: rowTitle(first, units))
        }
        AWAY_KIND -> {
            val next =
                group.suggestions.minByOrNull {
                    (it.action as? SuggestionAction.ReviseForAway)?.stretch?.first ?: it.targetDate
                        ?: LocalDate.MAX
                }
            val tag = next?.let(::rowTag)
            SummaryRow(
                count(group.suggestions.size, "away period"),
                if (tag == null) {
                    rowTitle(first, units)
                } else if (single) {
                    tag
                } else {
                    "$tag next"
                },
            )
        }
        else -> {
            val batch = trimBatch(group)?.takeIf { it.runs == group.suggestions.size }
            when {
                batch != null -> {
                    val weeks = "over ${count(batch.weeks, "week")}"
                    val cut = batch.cut?.let { c -> batch.unit?.let { "−${units.volume(it, c)} $weeks" } }
                    SummaryRow("Trim ${count(batch.runs, if (batch.easyOnly) "easy run" else "run")}", cut ?: weeks)
                }
                single -> SummaryRow(rowTitle(first, units), suggestionMeta(first))
                else -> SummaryRow(count(group.suggestions.size, "${group.kind.lowercase()} change"), rowTitle(first, units))
            }
        }
    }
}

/** [n] [thing]s, as in "1 away period" or "3 away periods". */
private fun count(
    n: Int,
    thing: String,
): String = "$n $thing${if (n == 1) "" else "s"}"
