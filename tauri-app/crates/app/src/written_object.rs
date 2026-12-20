//! One object a write created or changed in intervals.icu.
//!
//! Mirrors the `WrittenObject` data class that Kotlin declares inside `WriteCoordinator.kt`. That
//! file is stateful (a `StateFlow` write gate) and moves with tier 2, but this pure shape is
//! extracted here: the write-failure helpers and, later, the tier-2 services read it. The Kotlin
//! field is named `type`, a Rust keyword, so the Rust field is `kind`.

/// One object a write created or changed in intervals.icu; `kind` is `folder`, `workout`, `event`
/// or `sport-settings`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WrittenObject {
    pub kind: String,
    pub id: String,
}

impl WrittenObject {
    /// The Kotlin data class constructor.
    pub fn new(kind: &str, id: &str) -> WrittenObject {
        WrittenObject {
            kind: kind.to_string(),
            id: id.to_string(),
        }
    }

    pub const FOLDER: &'static str = "folder";
    pub const WORKOUT: &'static str = "workout";
    pub const EVENT: &'static str = "event";
    pub const SPORT_SETTINGS: &'static str = "sport-settings";
}
