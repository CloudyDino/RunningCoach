package com.runningcoach.ui

import com.runningcoach.domain.VerificationReport

/** The drawer's action that opens a workout's delete check (availability SPEC AC 78). */
internal const val DELETE_WORKOUT = "Delete workout"

/** What the delete check says the deletion does (availability request, 2026-12-06). */
internal const val DELETE_EFFECT = "Deletes it from your calendar and the plan. Can't be undone."

/** The check's line when the plan without the workout breaks no rule it kept (AC 90). */
internal const val NO_RULE_PROBLEMS = "No rule problems."

/** What the drawer says once the workout was deleted and read back gone (AC 104). */
internal const val WORKOUT_DELETED = "Workout deleted."

/** What the drawer says when the confirmation found the check out of date, which it shows checked again (AC 95). */
internal const val STALE_DELETE = "This changed since you looked; check it again."

/** What a change says while another write for the athlete runs (AC 99). */
internal const val CHANGE_BUSY = "Another change is being saved; try again."

/** The deletion's line once a read-back check failed, naming the failing checks (AC 104). */
internal fun checkFailed(report: VerificationReport): String = "Deleted, but the check failed: ${report.failing.joinToString { it.name }}."

/** The action of a deletion whose outcome is not known, which reads intervals.icu again to find out (COR-1). */
internal const val CHECK_AGAIN = "Check again"
