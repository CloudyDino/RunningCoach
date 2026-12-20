//! The failure receipt a write result names when a remote write fails.
//!
//! Mirrors Kotlin's `WriteFailures.kt` (`writeFailure`).

use runningcoach_data::intervals_api_exception::IntervalsApiException;

use crate::accept_result::AcceptResult;
use crate::write_failure_classification::{answered_success, may_have_landed};
use crate::written_object::WrittenObject;

/// `call` failed with `exception` after `written`: `target` counts as written when the call
/// answered 2xx, and as uncertain when it may have reached the server before failing.
pub fn write_failure(
    call: &str,
    written: &[WrittenObject],
    target: &WrittenObject,
    exception: &IntervalsApiException,
) -> AcceptResult {
    if answered_success(exception) {
        let mut written = written.to_vec();
        written.push(target.clone());
        AcceptResult::Failure {
            failed_call: call.to_string(),
            written,
            message: format!("{call} failed ({}).", exception.message),
            uncertain: Vec::new(),
            pending: false,
            restored: Vec::new(),
        }
    } else if may_have_landed(exception) {
        AcceptResult::Failure {
            failed_call: call.to_string(),
            written: written.to_vec(),
            message: format!(
                "{call} failed ({}); it may still have been applied.",
                exception.message
            ),
            uncertain: vec![target.clone()],
            pending: false,
            restored: Vec::new(),
        }
    } else {
        AcceptResult::Failure {
            failed_call: call.to_string(),
            written: written.to_vec(),
            message: format!("{call} failed ({}).", exception.message),
            uncertain: Vec::new(),
            pending: false,
            restored: Vec::new(),
        }
    }
}

#[cfg(test)]
mod tests {
    use runningcoach_data::intervals_api_exception::IntervalsApiException;

    use super::*;
    use crate::written_object::WrittenObject;

    // Mirrors WriteFailuresTest.`failure receipts distinguish prior writes, success responses and
    // uncertain writes`. Kotlin's `fun failure(status: Int?)` becomes a closure; its
    // `assertEquals(listOf(previous, target), failure(200).written)` reads the receipt's fields,
    // which here means matching the `Failure` variant.
    #[test]
    fn failure_receipts_distinguish_prior_writes_success_responses_and_uncertain_writes() {
        let previous = WrittenObject::new(WrittenObject::FOLDER, "1");
        let target = WrittenObject::new(WrittenObject::WORKOUT, "2");

        let failure = |status: Option<i32>| {
            let exception = IntervalsApiException::without_cause(
                "PUT",
                "/workout/2",
                status,
                "error".to_string(),
            );
            match write_failure(
                "PUT workout",
                std::slice::from_ref(&previous),
                &target,
                &exception,
            ) {
                AcceptResult::Failure {
                    written, uncertain, ..
                } => (written, uncertain),
                other => panic!("expected a Failure receipt, got {other:?}"),
            }
        };

        assert_eq!(failure(Some(200)).0, vec![previous.clone(), target.clone()]);
        assert!(failure(Some(200)).1.is_empty());
        assert_eq!(failure(None).0, vec![previous.clone()]);
        assert_eq!(failure(None).1, vec![target.clone()]);
        assert_eq!(failure(Some(500)).1, vec![target.clone()]);
        assert!(failure(Some(400)).1.is_empty());
        assert_eq!(failure(Some(400)).0, vec![previous.clone()]);
    }
}
