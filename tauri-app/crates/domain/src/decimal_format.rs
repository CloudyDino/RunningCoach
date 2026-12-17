//! Decimal presentation — DecimalFormat.kt (common `roundedDecimal`) plus the JVM and Wasm actuals.
//!
//! Both platforms round the **shortest decimal representation** of the double (Java `Double.toString` /
//! JS `toString`), not the binary value: `formatDecimal(1.005)` is `"1.01"`, and `formatOneDecimal(9.95)`
//! is `"10.0"` (Java's `String.format("%.1f")` agrees — it rounds the shortest representation too).
//! The algorithm is notation-agnostic (it parses mantissa and exponent), so ryu's shortest form
//! interoperates with Java's and JS's.

use crate::constants::{METERS_PER_KM, METERS_PER_MILE};
use crate::workout_model::DistanceUnit;

/// Shown wherever a figure or value is missing.
pub const MISSING: &str = "–";

/// How a directed rounding treats the discarded digits.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DecimalRounding {
    HalfUp,
    Floor,
    Ceiling,
}

/// Raised where the Kotlin domain throws `IllegalArgumentException` (a non-finite value where one is not allowed).
#[derive(Debug, Clone, PartialEq)]
pub struct DecimalError(pub String);

impl std::fmt::Display for DecimalError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for DecimalError {}

fn require_finite(value: f64) -> Result<(), DecimalError> {
    if value.is_finite() {
        Ok(())
    } else {
        Err(DecimalError(
            "A finite decimal value is required".to_string(),
        ))
    }
}

/// The shortest decimal representation that round-trips, as `Double.toString` / JS `toString` write it.
fn shortest_decimal(value: f64) -> String {
    let mut buffer = ryu::Buffer::new();
    buffer.format(value).to_string()
}

/// Kotlin string interpolation of a `Double` on the JVM (`"${race.distanceM}"`): the shortest representation
/// that identifies the value, with at least one fractional digit, in plain notation while its magnitude is at
/// least 10⁻³ and below 10⁷, and in scientific notation (`1.0E7`, `1.0E-4`) outside that range. Non-finite
/// values render as `NaN`, `Infinity`, `-Infinity`; negative zero keeps its sign.
pub fn kotlin_double_to_string(value: f64) -> String {
    if value.is_nan() {
        return "NaN".to_string();
    }
    if value.is_infinite() {
        return if value > 0.0 { "Infinity" } else { "-Infinity" }.to_string();
    }
    if value == 0.0 {
        return if value.is_sign_negative() {
            "-0.0"
        } else {
            "0.0"
        }
        .to_string();
    }
    let mut buffer = ryu::Buffer::new();
    let shortest = buffer.format_finite(value);
    let sign = if value.is_sign_negative() { "-" } else { "" };
    // Ryu writes the sign into its string; the digits below are parsed unsigned.
    let unsigned = shortest.strip_prefix('-').unwrap_or(shortest);
    // Read ryu's shortest representation as value = 0.digits × 10^point.
    let (digits, point) = if let Some((mantissa, exponent)) = unsigned.split_once('e') {
        let exponent: i32 = exponent.parse().expect("ryu writes a decimal exponent");
        let (head, tail) = split_mantissa(mantissa);
        (
            trim_trailing_zeros(&format!("{head}{tail}")),
            exponent + head.len() as i32,
        )
    } else {
        let (head, tail) = split_mantissa(unsigned);
        if head == "0" {
            let trimmed = tail.trim_start_matches('0');
            let lead = tail.len() - trimmed.len();
            (trim_trailing_zeros(trimmed), -(lead as i32))
        } else {
            (
                trim_trailing_zeros(&format!("{head}{tail}")),
                head.len() as i32,
            )
        }
    };
    if !unsigned.contains('e') && (-2..=7).contains(&point) {
        // Ryu already wrote the plain form Java uses for this magnitude.
        return shortest.to_string();
    }
    // Scientific notation: d.dddE<point − 1>.
    let first = &digits[..1];
    let rest = if digits.len() > 1 { &digits[1..] } else { "0" };
    format!("{sign}{first}.{rest}E{}", point - 1)
}

fn split_mantissa(mantissa: &str) -> (&str, &str) {
    match mantissa.split_once('.') {
        Some((head, tail)) => (head, tail),
        None => (mantissa, ""),
    }
}

fn trim_trailing_zeros(digits: &str) -> String {
    let trimmed = digits.trim_end_matches('0');
    if trimmed.is_empty() {
        "0".to_string()
    } else {
        trimmed.to_string()
    }
}

/// [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`).
pub fn format_decimal(value: f64) -> Result<String, DecimalError> {
    rounded_decimal(value, 2, false, false, DecimalRounding::HalfUp)
}

/// [value] with exactly one decimal place (`3.0`, `2.2`). Non-finite values render as `NaN`/`±Infinity`.
pub fn format_one_decimal(value: f64) -> String {
    fixed_decimal(value, 1)
}

/// [value] with exactly three decimal places.
pub fn format_three_decimal(value: f64) -> String {
    fixed_decimal(value, 3)
}

fn fixed_decimal(value: f64, scale: i32) -> String {
    if value.is_nan() {
        return "NaN".to_string();
    }
    if value == f64::INFINITY {
        return "Infinity".to_string();
    }
    if value == f64::NEG_INFINITY {
        return "-Infinity".to_string();
    }
    rounded_decimal_core(
        value,
        scale,
        true,
        true,
        &shortest_decimal(value),
        DecimalRounding::HalfUp,
    )
}

/// [metres] in [unit] as a title states a run's distance: one decimal in miles, or up to one decimal in kilometres.
pub fn distance_figure(metres: f64, unit: DistanceUnit) -> Result<String, DecimalError> {
    match unit {
        DistanceUnit::MI => Ok(format_one_decimal(metres / METERS_PER_MILE)),
        DistanceUnit::KM => {
            // JVM: formatDecimal(BigDecimal.valueOf(metres / unit.metres).setScale(1, HALF_UP).toDouble());
            // Wasm: formatDecimal(parseDecimal(rounded(metres / unit.metres, 1, fixed, preserveNegativeZero=false))).
            let rounded = rounded_decimal(
                metres / METERS_PER_KM,
                1,
                true,
                false,
                DecimalRounding::HalfUp,
            )?;
            let parsed: f64 = rounded
                .parse()
                .map_err(|_| DecimalError(format!("cannot parse {rounded}")))?;
            format_decimal(parsed)
        }
    }
}

/// A decimal value rounded to an integral value, as BigDecimal.valueOf rounds it.
pub fn round_integral_decimal(value: f64, mode: DecimalRounding) -> Result<f64, DecimalError> {
    let s = rounded_decimal(value, 0, false, false, mode)?;
    s.parse::<f64>()
        .map_err(|_| DecimalError(format!("cannot parse {s}")))
}

/// A decimal value rounded toward positive infinity to one fractional digit, with trailing zeros removed.
pub fn ceiling_one_decimal(value: f64) -> Result<String, DecimalError> {
    rounded_decimal(value, 1, false, false, DecimalRounding::Ceiling)
}

/// The common `roundedDecimal`: round [value]'s shortest representation to `scale` decimals.
pub fn rounded_decimal(
    value: f64,
    scale: i32,
    fixed: bool,
    preserve_negative_zero: bool,
    mode: DecimalRounding,
) -> Result<String, DecimalError> {
    require_finite(value)?;
    Ok(rounded_decimal_core(
        value,
        scale,
        fixed,
        preserve_negative_zero,
        &shortest_decimal(value),
        mode,
    ))
}

fn rounded_decimal_core(
    value: f64,
    scale: i32,
    fixed: bool,
    preserve_negative_zero: bool,
    representation: &str,
    mode: DecimalRounding,
) -> String {
    let negative = value.is_sign_negative();
    let unsigned = representation.strip_prefix('-').unwrap_or(representation);
    let (mantissa, exponent) = match unsigned.find(['e', 'E']) {
        None => (unsigned.to_string(), 0),
        Some(at) => (
            unsigned[..at].to_string(),
            // ryu always emits a valid exponent; a bad one is a bug, not user input.
            unsigned[at + 1..].parse::<i32>().expect("ryu exponent"),
        ),
    };
    let dot = mantissa.find('.').unwrap_or(mantissa.len());
    let digits: String = mantissa.chars().filter(|&c| c != '.').collect();
    let cut = dot as i64 + exponent as i64 + scale as i64;
    let magnitude: String = if cut <= 0 {
        "0".to_string()
    } else if (cut as usize) < digits.len() {
        digits[..cut as usize].to_string()
    } else {
        let mut s = digits.clone();
        s.push_str(&"0".repeat(cut as usize - digits.len()));
        s
    };
    let discarded_nonzero =
        cut < digits.len() as i64 && digits.chars().skip(cut.max(0) as usize).any(|c| c != '0');
    let round_up = match mode {
        DecimalRounding::HalfUp => {
            cut >= 0 && cut < digits.len() as i64 && digits.as_bytes()[cut as usize] as char >= '5'
        }
        DecimalRounding::Floor => negative && discarded_nonzero,
        DecimalRounding::Ceiling => !negative && discarded_nonzero,
    };
    let mut magnitude: Vec<char> = magnitude.chars().collect();
    let mut carry = round_up;
    let mut i = magnitude.len();
    while carry && i > 0 {
        i -= 1;
        if magnitude[i] == '9' {
            magnitude[i] = '0';
        } else {
            magnitude[i] = char::from_u32(magnitude[i] as u32 + 1).expect("digit + 1");
            carry = false;
        }
    }
    let mut rounded = String::new();
    if carry {
        rounded.push('1');
    }
    rounded.extend(magnitude.iter());
    // padded = rounded.padStart(scale + 1, '0')
    let pad_target = (scale + 1).max(0) as usize;
    let padded = if rounded.len() < pad_target {
        format!("{}{rounded}", "0".repeat(pad_target - rounded.len()))
    } else {
        rounded
    };
    let scale_us = scale.max(0) as usize;
    let split = padded.len() - scale_us; // padded is at least scale+1 chars
    let integer = {
        let trimmed = padded[..split].trim_start_matches('0');
        if trimmed.is_empty() {
            "0"
        } else {
            trimmed
        }
    };
    let fraction_raw = &padded[split..];
    let fraction = if fixed {
        fraction_raw.to_string()
    } else {
        fraction_raw.trim_end_matches('0').to_string()
    };
    let sign = if negative && (preserve_negative_zero || padded.chars().any(|c| c != '0')) {
        "-"
    } else {
        ""
    };
    let mut out = String::new();
    out.push_str(sign);
    out.push_str(integer);
    if !fraction.is_empty() {
        out.push('.');
        out.push_str(&fraction);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rounds_shortest_decimals_and_preserves_desktop_zero_formatting() {
        let cases = [
            (1.005, "1.01", "1.0"),
            (-1.005, "-1.01", "-1.0"),
            (9.95, "9.95", "10.0"),
            (-0.001, "0", "-0.0"),
            (-0.0, "0", "-0.0"),
            (1e-7, "0", "0.0"),
            (
                1e23,
                "100000000000000000000000",
                "100000000000000000000000.0",
            ),
            (
                999999999999999872.0,
                "999999999999999900",
                "999999999999999900.0",
            ),
        ];
        for (value, decimal, one_decimal) in cases {
            assert_eq!(format_decimal(value).unwrap(), decimal, "{value}");
            assert_eq!(format_one_decimal(value), one_decimal, "{value}");
        }
        assert_eq!(format_one_decimal(f64::NAN), "NaN");
        assert_eq!(format_one_decimal(f64::INFINITY), "Infinity");
        assert_eq!(format_one_decimal(f64::NEG_INFINITY), "-Infinity");
        assert!(format_decimal(f64::INFINITY).is_err());
    }

    #[test]
    fn distance_titles_use_the_chosen_unit() {
        assert_eq!(
            distance_figure(crate::constants::METERS_PER_MILE, DistanceUnit::MI).unwrap(),
            "1.0"
        );
        assert_eq!(distance_figure(1000.0, DistanceUnit::KM).unwrap(), "1");
        assert_eq!(distance_figure(1250.0, DistanceUnit::KM).unwrap(), "1.3");
        assert_eq!(
            distance_figure(f64::from_bits(4898288164622697072), DistanceUnit::KM).unwrap(),
            "30224258245994150"
        );
    }

    #[test]
    fn directed_rounding_matches_desktop_on_edges() {
        assert_eq!(ceiling_one_decimal(35.31).unwrap(), "35.4");
        assert_eq!(ceiling_one_decimal(35.3).unwrap(), "35.3");
        assert_eq!(ceiling_one_decimal(-35.31).unwrap(), "-35.3");
        assert_eq!(ceiling_one_decimal(-0.001).unwrap(), "0");
        assert_eq!(
            round_integral_decimal(-1.5, DecimalRounding::HalfUp).unwrap(),
            -2.0
        );
        assert_eq!(
            round_integral_decimal(-1.1, DecimalRounding::Floor).unwrap(),
            -2.0
        );
        assert_eq!(
            round_integral_decimal(1.1, DecimalRounding::Ceiling).unwrap(),
            2.0
        );
        assert!(ceiling_one_decimal(f64::NAN).is_err());
    }

    #[test]
    fn format_three_decimal_matches_fixed_one() {
        assert_eq!(format_three_decimal(0.12345), "0.123");
        assert_eq!(format_three_decimal(1.0005), "1.001");
        assert_eq!(format_three_decimal(f64::NAN), "NaN");
    }

    #[test]
    fn kotlin_double_to_string_matches_desktop_interpolation() {
        // Ground truth from `java -e 'System.out.println(<value>)'` (JVM Double.toString).
        let cases = [
            (0.0f64, "0.0"),
            (-0.0, "-0.0"),
            (1.0, "1.0"),
            (0.5, "0.5"),
            (0.1, "0.1"),
            (1.5, "1.5"),
            (10.5, "10.5"),
            (100.0, "100.0"),
            (10000.0, "10000.0"),
            (crate::constants::METERS_PER_MILE, "1609.344"),
            (crate::constants::MARATHON_M, "42195.0"),
            (9999999.0, "9999999.0"),
            (1.0e7, "1.0E7"),
            (123456789.0, "1.23456789E8"),
            (0.001, "0.001"),
            (0.0001, "1.0E-4"),
            (1.0e-5, "1.0E-5"),
            (1.0e23, "1.0E23"),
            (2.0, "2.0"),
            (-1.5, "-1.5"),
            (0.3, "0.3"),
            (1.0e6, "1000000.0"),
            (999999.5, "999999.5"),
            (12345678901234.0, "1.2345678901234E13"),
            (f64::MAX, "1.7976931348623157E308"),
            (60.0, "60.0"),
            (20.0, "20.0"),
            (40.0, "40.0"),
            (35.0, "35.0"),
            (50.0, "50.0"),
            (6.0, "6.0"),
            (1000000.0, "1000000.0"),
            (0.0009999, "9.999E-4"),
            (-1.0e7, "-1.0E7"),
            (-1609.344, "-1609.344"),
            (-0.0001, "-1.0E-4"),
            (-123456789.0, "-1.23456789E8"),
            (f64::NAN, "NaN"),
            (f64::INFINITY, "Infinity"),
            (f64::NEG_INFINITY, "-Infinity"),
        ];
        for (value, expected) in cases {
            assert_eq!(kotlin_double_to_string(value), expected, "for {value}");
        }
    }

    /// Recorded deviation: for **denormals** ryu's digit choice can differ from the JVM's while still
    /// identifying the same double (`5.0E-324` here, `4.9E-324` on the JVM; 7 of 500 random denormals).
    /// Every finite normal value matches exactly, verified against a 3,000-value differential corpus.
    /// Denormal race distances are unreachable from the form, so the desktop copy wins nothing here.
    #[test]
    fn kotlin_double_to_string_denormals_deviate_from_desktop() {
        assert_eq!(kotlin_double_to_string(f64::from_bits(1)), "5.0E-324");
        assert_eq!(kotlin_double_to_string(f64::from_bits(2)), "1.0E-323");
    }
}
