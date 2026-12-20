//! Whether a failed write reached intervals.icu and may still have landed.
//!
//! Mirrors Kotlin's `WriteFailureClassification.kt`. Its two `internal val IntervalsApiException`
//! extension properties become free functions: the orphan rule forbids an inherent
//! `impl IntervalsApiException` block in this crate (the type lives in `runningcoach-data`). The
//! file's `runCatchingApi` is a `suspend` helper and moves with tier 2.

use runningcoach_data::intervals_api_exception::IntervalsApiException;

/// Whether the request reached intervals.icu and succeeded although its body was unreadable: the
/// client reports that as an exception with the 2xx status, so the write most likely landed.
pub fn answered_success(exception: &IntervalsApiException) -> bool {
    exception
        .status
        .is_some_and(|status| SUCCESS_STATUSES.contains(&status))
}

/// Whether the write may have landed, including platform-reported uncertain outcomes.
pub fn may_have_landed(exception: &IntervalsApiException) -> bool {
    exception.write_outcome_uncertain
        || answered_success(exception)
        || exception.status.is_none()
        || exception
            .status
            .is_some_and(|status| status >= FIRST_SERVER_ERROR)
}

/// Kotlin's `private val SUCCESS_STATUSES = 200..299`.
const SUCCESS_STATUSES: std::ops::RangeInclusive<i32> = 200..=299;
const FIRST_SERVER_ERROR: i32 = 500;

#[cfg(test)]
mod tests {
    use runningcoach_data::intervals_api_exception::IntervalsApiException;

    use super::*;

    // Mirrors WriteFailureClassificationTest.`uncertainWritesIncludeTransportAndServerErrorsButNotClientRejections`.
    // Kotlin's `Triple(null, false, true)` list becomes an array of `(Option<i32>, bool, bool)`.
    #[test]
    fn uncertain_writes_include_transport_and_server_errors_but_not_client_rejections() {
        let cases: [(Option<i32>, bool, bool); 9] = [
            (None, false, true),
            (Some(199), false, false),
            (Some(200), true, true),
            (Some(299), true, true),
            (Some(300), false, false),
            (Some(400), false, false),
            (Some(499), false, false),
            (Some(500), false, true),
            (Some(503), false, true),
        ];
        for (status, success, uncertain) in cases {
            let error = IntervalsApiException::without_cause(
                "POST",
                "/synthetic",
                status,
                "synthetic failure".to_string(),
            );
            assert_eq!(success, answered_success(&error), "status {status:?}");
            assert_eq!(uncertain, may_have_landed(&error), "status {status:?}");
        }
    }

    // Mirrors WriteFailureClassificationTest.`explicitUncertaintyIsNotOverriddenByAClientErrorStatus`.
    #[test]
    fn explicit_uncertainty_is_not_overridden_by_a_client_error_status() {
        let error = IntervalsApiException::new(
            "POST".to_string(),
            "/synthetic".to_string(),
            Some(422),
            "synthetic failure".to_string(),
            None,
            true,
        );
        assert!(may_have_landed(&error));
    }
}
