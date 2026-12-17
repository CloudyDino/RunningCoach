//! A multi-day calendar category; an `illness` span is SICK or INJURED. AWAY is an away period kept in
//! the app's preferences, never an intervals.icu category — SpanKind.kt.

/// A multi-day calendar category. The derived order is declaration order; nothing compares spans by it
/// (EventSpans sorts by an explicit kind order), so the order only needs to be total.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum SpanKind {
    Sick,
    Injured,
    Holiday,
    Away,
}

impl SpanKind {
    /// Whether this is an illness that can stop training: SICK or INJURED (AC 17, 18).
    pub const fn illness(self) -> bool {
        matches!(self, SpanKind::Sick | SpanKind::Injured)
    }

    /// The event category that maps to this span kind, or None when the category is never a span:
    /// AWAY is a preferences away period, not an intervals.icu category (AC 8, 9).
    pub fn from_category(category: &str) -> Option<SpanKind> {
        match category {
            "SICK" => Some(SpanKind::Sick),
            "INJURED" => Some(SpanKind::Injured),
            "HOLIDAY" => Some(SpanKind::Holiday),
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn illness_is_sick_or_injured() {
        assert!(SpanKind::Sick.illness());
        assert!(SpanKind::Injured.illness());
        assert!(!SpanKind::Holiday.illness());
        assert!(!SpanKind::Away.illness());
    }

    #[test]
    fn categories_map_to_kinds_and_away_never_is_one() {
        assert_eq!(SpanKind::from_category("SICK"), Some(SpanKind::Sick));
        assert_eq!(SpanKind::from_category("INJURED"), Some(SpanKind::Injured));
        assert_eq!(SpanKind::from_category("HOLIDAY"), Some(SpanKind::Holiday));
        assert_eq!(SpanKind::from_category("AWAY"), None);
        assert_eq!(SpanKind::from_category("WORKOUT"), None);
    }
}
