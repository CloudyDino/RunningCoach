package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** A revised or realigned folder's name (SPEC AC 70). */
object RevisionNames {
    private const val FIRST_SUFFIX = 2

    /**
     * "<[current]> (<[verb]> Thu 31 Dec)" for [today], in the app's short date form, never ISO (QA-13), with " 2", " 3"
     * and so on appended while the name is [taken].
     */
    fun name(
        current: String,
        verb: String,
        today: LocalDate,
        taken: Set<String>,
    ): String {
        val base = "$current ($verb ${formatEnglishShortDate(today)})"
        return (sequenceOf(base) + generateSequence(FIRST_SUFFIX) { it + 1 }.map { "$base $it" }).first { it !in taken }
    }
}
