//! The outcome of an edit write: what was written, what failed, and whether it may still have
//! landed.
//!
//! Mirrors Kotlin's `sealed interface AcceptResult` (`AcceptResult.kt`). The six variants are the
//! six Kotlin cases; `Failure`'s `pending`/`restored` default to `false`/empty, which Rust spells
//! as explicit fields.

use runningcoach_domain::verification_report::VerificationReport;

use crate::written_object::WrittenObject;

/// The outcome of an edit write.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AcceptResult {
    /// The edit was written and the folder read back passed every check; `written` lists each
    /// changed object (AC 102). `warning` says what of the app's own record could not be updated
    /// after it.
    Success {
        written: Vec<WrittenObject>,
        report: VerificationReport,
        warning: Option<String>,
    },
    /// The edit was written but the folder read back failed [`AcceptResult::failing_checks`];
    /// nothing was written after (AC 103).
    VerificationFailed {
        written: Vec<WrittenObject>,
        report: VerificationReport,
        warning: Option<String>,
    },
    /// `failed_call` failed; `written` lists what was written before it (AC 100), `uncertain` what
    /// it may still have changed. `pending`, only in a browser, when a request may still arrive:
    /// the Accept stays reserved until a fresh read settles it. `restored` what a recovery put
    /// back.
    Failure {
        failed_call: String,
        written: Vec<WrittenObject>,
        message: String,
        uncertain: Vec<WrittenObject>,
        pending: bool,
        restored: Vec<WrittenObject>,
    },
    /// The suggestion cannot be written, for `reason`; no request was sent.
    NotWritable { reason: String },
    /// Another write for the selected athlete was in flight; nothing was sent (AC 101).
    Busy,
    /// The folder changed since the analysis the suggestion came from; nothing was written, and it
    /// must be analysed again.
    Stale,
}

impl AcceptResult {
    /// The failing checks' names (Kotlin's `VerificationFailed.failingChecks`).
    pub fn failing_checks(&self) -> Vec<String> {
        match self {
            Self::VerificationFailed { report, .. } => report
                .failing()
                .into_iter()
                .map(|check| check.name)
                .collect(),
            _ => Vec::new(),
        }
    }
}
