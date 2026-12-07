package com.runningcoach.ui

import androidx.compose.runtime.getValue

/**
 * Which of a form's errors show (DESIGN "Forms"): none on a fresh form; a field's once the user has [left] it, or once a
 * load or an edit prefilled it, which the user has not set since, and all of them once the
 * user has pressed Create ([submitted]), so Create is never a silent dead end.
 */
data class FormErrors(
    val left: Set<String> = emptySet(),
    val submitted: Boolean = false,
) {
    /** These errors once the user has left [field]. */
    fun leave(field: String): FormErrors = if (field in left) this else copy(left = left + field)

    /** These errors once the user has pressed Create: every one shows. */
    fun submit(): FormErrors = if (submitted) this else copy(submitted = true)

    /** The [errors], by field, that show: every one once [submitted], else those of the fields [left] or [prefilled]. */
    fun shown(
        errors: Map<String, String>,
        prefilled: Set<String> = emptySet(),
    ): Map<String, String> = if (submitted) errors else errors.filterKeys { it in left || it in prefilled }
}
