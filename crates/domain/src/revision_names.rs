//! A revised or realigned folder's name — RevisionNames.kt.

use std::collections::BTreeSet;

use chrono::NaiveDate;

use crate::english_date_format::format_english_short_date;

/// A revised or realigned folder's name (SPEC AC 70).
pub struct RevisionNames;

impl RevisionNames {
    const FIRST_SUFFIX: i32 = 2;

    /// `"<current> (<verb> Thu 31 Dec)"` for `today`, in the app's short date form, never ISO
    /// (QA-13), with `" 2"`, `" 3"` and so on appended while the name is `taken`.
    pub fn name(
        current: &str,
        verb: &str,
        today: NaiveDate,
        taken: &BTreeSet<String>,
    ) -> String {
        let base = format!("{current} ({verb} {})", format_english_short_date(today));
        // (sequenceOf(base) + generateSequence(FIRST_SUFFIX) { it + 1 }.map { "$base $it" })
        //     .first { it !in taken }
        std::iter::once(base.clone())
            .chain((Self::FIRST_SUFFIX..).map(|n| format!("{base} {n}")))
            .find(|candidate| !taken.contains(candidate))
            .expect("an untaken name exists")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors `RevisionNamesTest.kt`.
    #[test]
    fn names_use_english_short_dates_and_avoid_existing_names() {
        let date = NaiveDate::from_ymd_opt(2026, 12, 31).expect("a real date");
        let base = "Spring (revised Thu 31 Dec)".to_string();
        assert_eq!(
            base,
            RevisionNames::name("Spring", "revised", date, &BTreeSet::new())
        );
        let taken = BTreeSet::from([base.clone(), format!("{base} 2")]);
        assert_eq!(format!("{base} 3"), RevisionNames::name("Spring", "revised", date, &taken));
        assert_eq!(
            "Spring (realigned Sat 29 Feb)",
            RevisionNames::name(
                "Spring",
                "realigned",
                NaiveDate::from_ymd_opt(2020, 2, 29).expect("a real date"),
                &BTreeSet::new()
            )
        );
    }
}