package com.runningcoach.domain

import com.runningcoach.desktopCompatibleUtf8
import org.kotlincrypto.hash.sha2.SHA256

/**
 * A suggestion's identity across analyses: rule, target and a SHA-256 of the proposed workout text and the values the
 * rule compared. It never includes the analysis date, so a rejection holds until the inputs change (AC 65, 66).
 */
fun fingerprint(
    ruleId: String,
    workoutId: Long?,
    encodedText: String,
    comparedValues: List<String>,
): String = "$ruleId|${workoutId ?: "-"}|" + sha256Hex(encodedText + "\n" + comparedValues.joinToString("|"))

/** [text]'s SHA-256 as lowercase hex: a suggestion's fingerprint, and a move preview's (`MoveService`). */
internal fun sha256Hex(text: String): String =
    SHA256()
        .digest(desktopCompatibleUtf8(text))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
