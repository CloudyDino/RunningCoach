//! Kotlin stdlib numeric helpers whose semantics differ from Rust's built-ins.

/// Kotlin's `Double.roundToInt` / `roundToLong`: the nearest integer, **ties toward positive infinity**.
///
/// This is *not* Rust's `f64::round` (ties away from zero), and *not* `floor(x + 0.5)`: the addition
/// misrounds the double one ulp below a tie (`0.49999999999999994 + 0.5 == 1.0`, while Java's
/// `Math.round` — which Kotlin/JVM delegates to — correctly gives 0). The floor-then-remainder form
/// matches the documented Kotlin contract on every platform.
pub fn kotlin_round(x: f64) -> f64 {
    if x.is_nan() {
        // Math.round(NaN) == 0 on the JVM; the saturating cast turns it into 0 anyway.
        return 0.0;
    }
    if x.is_infinite() {
        return x;
    }
    let floored = x.floor();
    if x - floored >= 0.5 {
        floored + 1.0
    } else {
        floored
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ties_round_toward_positive_infinity() {
        assert_eq!(kotlin_round(2.5), 3.0);
        assert_eq!(kotlin_round(-2.5), -2.0);
        assert_eq!(kotlin_round(0.5), 1.0);
        assert_eq!(kotlin_round(-0.5), 0.0);
        assert_eq!(kotlin_round(1.5), 2.0);
        assert_eq!(kotlin_round(-1.5), -1.0);
    }

    #[test]
    fn one_ulp_below_a_tie_rounds_down() {
        // floor(x + 0.5) would give 1 here; Math.round gives 0.
        let below = 0.49999999999999994_f64;
        assert_eq!(kotlin_round(below), 0.0);
        assert_eq!(kotlin_round(below.next_down()), 0.0);
    }

    #[test]
    fn non_finite_matches_math_round_casts() {
        assert_eq!(kotlin_round(f64::NAN), 0.0);
        assert_eq!(kotlin_round(f64::INFINITY) as i64, i64::MAX);
        assert_eq!(kotlin_round(f64::NEG_INFINITY) as i64, i64::MIN);
    }

    #[test]
    fn ordinary_values() {
        assert_eq!(kotlin_round(9.95), 10.0);
        assert_eq!(kotlin_round(1.005), 1.0);
        assert_eq!(kotlin_round(2.675), 3.0);
        assert_eq!(kotlin_round(-9.95), -10.0);
        assert_eq!(kotlin_round(0.4), 0.0);
        assert_eq!(kotlin_round(0.6), 1.0);
    }
}
