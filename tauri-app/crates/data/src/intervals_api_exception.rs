//! A failed intervals.icu call (`IntervalsApiException.kt`).

/// A failed intervals.icu call; `status` is the last HTTP status, or `None` for a transport
/// failure. `write_outcome_uncertain` means the write may have landed even if its status
/// suggests rejection.
///
/// Kotlin's class extends `Exception(message, cause)`; the Rust mirror carries the message as a
/// field and the cause as [`std::error::Error::source`], so a test can walk the chain exactly
/// as Kotlin's `generateSequence<Throwable>(error) { it.cause }` does.
#[derive(Debug)]
pub struct IntervalsApiException {
    pub method: String,
    pub path: String,
    pub status: Option<i32>,
    pub message: String,
    pub write_outcome_uncertain: bool,
    /// Kotlin's `Throwable.cause`: the transport failure or the nested exception this wraps,
    /// or `None` when there is none.
    pub cause: Option<crate::maybe_send::DynError>,
}

impl IntervalsApiException {
    /// Kotlin's constructor; `cause` and `writeOutcomeUncertain` default to `null`/`false`,
    /// which Rust spells as explicit arguments.
    pub fn new(
        method: String,
        path: String,
        status: Option<i32>,
        message: String,
        cause: Option<crate::maybe_send::DynError>,
        write_outcome_uncertain: bool,
    ) -> Self {
        Self {
            method,
            path,
            status,
            message,
            write_outcome_uncertain,
            cause,
        }
    }

    /// Kotlin's convenience constructor without a cause or uncertainty flag.
    pub fn without_cause(method: &str, path: &str, status: Option<i32>, message: String) -> Self {
        Self::new(
            method.to_string(),
            path.to_string(),
            status,
            message,
            None,
            false,
        )
    }
}

impl std::fmt::Display for IntervalsApiException {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for IntervalsApiException {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.cause
            .as_deref()
            .map(|cause| cause as &(dyn std::error::Error + 'static))
    }
}
