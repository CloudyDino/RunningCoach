//! How far a day is open to training — DayAvailability.kt.

/// The ordinal order is restrictiveness, so the most restrictive is the largest.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Availability {
    Normal,
    Limited,
    Unavailable,
}

/// A date's resolved availability; `cap_sec` is the day's training-time cap, set only when LIMITED with a cap.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct DayAvailability {
    pub availability: Availability,
    pub cap_sec: Option<i32>,
}

impl DayAvailability {
    pub const NORMAL: DayAvailability = DayAvailability {
        availability: Availability::Normal,
        cap_sec: None,
    };
}

impl Default for DayAvailability {
    fn default() -> Self {
        Self::NORMAL
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn availability_order_is_restrictiveness() {
        assert!(Availability::Normal < Availability::Limited);
        assert!(Availability::Limited < Availability::Unavailable);
    }

    #[test]
    fn normal_day_availability() {
        assert_eq!(DayAvailability::NORMAL.availability, Availability::Normal);
        assert_eq!(DayAvailability::NORMAL.cap_sec, None);
    }
}
