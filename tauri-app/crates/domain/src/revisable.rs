//! Whether an Away card's revision of the analysed plan can be written — Revisable.kt.

/// Whether an Away card's revision of the analysed plan can be written, else why not (`reason`, which
/// its advisory card states): a revision is written only for the athlete's applied plan, built here (its
/// record's origin GENERATED), whose record names that athlete and the owner (SPEC AC 61, 75).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Revisable {
    Yes,
    NotBuiltHere,
    NotApplied,
    OtherAthlete,
}

impl Revisable {
    /// Every variant in declaration order (Kotlin's `entries`).
    pub const ALL: &'static [Revisable] = &[
        Revisable::Yes,
        Revisable::NotBuiltHere,
        Revisable::NotApplied,
        Revisable::OtherAthlete,
    ];

    /// Why a revision cannot be written, or None when it can (SPEC AC 61, 75).
    pub const fn reason(self) -> Option<&'static str> {
        match self {
            Revisable::Yes => None,
            Revisable::NotBuiltHere => {
                Some("the plan was not built in RunningCoach, so RunningCoach does not revise it")
            }
            Revisable::NotApplied => Some(
                "this plan is not the athlete's applied plan, so RunningCoach does not revise it; \
                 analyse the applied plan",
            ),
            Revisable::OtherAthlete => Some(
                "this plan was built for another athlete, so RunningCoach does not revise it for \
                 this one",
            ),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_yes_has_no_reason() {
        assert_eq!(Revisable::Yes.reason(), None);
        assert!(Revisable::NotBuiltHere.reason().is_some());
        assert!(Revisable::NotApplied.reason().is_some());
        assert!(Revisable::OtherAthlete.reason().is_some());
        assert_eq!(Revisable::ALL.len(), 4);
    }
}
