package com.runningcoach.domain

/**
 * Rule ids a suggestion carries: `R/AGENTS.md` §6 rules 0–8, the injury-confirm advisory, the threshold advisory,
 * the Away and Limited cards on time away and limited days (SPEC AC 61, 80) and the Realign card (AC 133).
 */
object RuleIds {
    fun rule(n: Int): String = "§6 rule $n"

    const val INJURY_CONFIRM = "§6 rule 8 confirm"
    const val THRESHOLD = "threshold"
    const val AWAY = "away"
    const val LIMITED = "limited"
    const val REALIGN = "realign"
    const val HARD_DAYS = "hard days"
    const val PACE = "pace"
}
