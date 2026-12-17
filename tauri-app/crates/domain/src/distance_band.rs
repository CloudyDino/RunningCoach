//! The standard race distance a race of any length is read as — DistanceBand.kt.

use crate::constants::{FIFTEEN_K_M, FIVE_K_M, MARATHON_M, TEN_K_M};

/// The band of a race of `distance_m` metres. A distance between two standard ones takes the longer one's row.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum DistanceBand {
    UpTo5K,
    TenK,
    FifteenK,
    HalfMarathon,
    Marathon,
}

impl DistanceBand {
    pub fn of(distance_m: f64) -> DistanceBand {
        if distance_m <= FIVE_K_M {
            DistanceBand::UpTo5K
        } else if distance_m <= TEN_K_M {
            DistanceBand::TenK
        } else if distance_m <= FIFTEEN_K_M {
            DistanceBand::FifteenK
        } else if distance_m < MARATHON_M {
            DistanceBand::HalfMarathon
        } else {
            DistanceBand::Marathon
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bands_match_kotlin() {
        assert_eq!(DistanceBand::of(1609.344), DistanceBand::UpTo5K);
        assert_eq!(DistanceBand::of(5000.0), DistanceBand::UpTo5K);
        assert_eq!(DistanceBand::of(7000.0), DistanceBand::TenK);
        assert_eq!(DistanceBand::of(10000.0), DistanceBand::TenK);
        assert_eq!(DistanceBand::of(12000.0), DistanceBand::FifteenK);
        assert_eq!(DistanceBand::of(15000.0), DistanceBand::FifteenK);
        assert_eq!(DistanceBand::of(20000.0), DistanceBand::HalfMarathon);
        assert_eq!(DistanceBand::of(21097.5), DistanceBand::HalfMarathon);
        assert_eq!(DistanceBand::of(30000.0), DistanceBand::HalfMarathon);
        assert_eq!(DistanceBand::of(42195.0), DistanceBand::Marathon);
        assert_eq!(DistanceBand::of(50000.0), DistanceBand::Marathon);
    }
}
