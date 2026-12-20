//! Application identity sent to intervals.icu (`AppInfo.kt`).

/// Also names the app-data directory, so renaming it moves where existing users' data is found.
pub const NAME: &str = "RunningCoach";

/// Must equal `app` in gradle/libs.versions.toml (checked by VersionCatalogTest).
pub const VERSION: &str = "1.0.0";

/// `"$NAME/$VERSION"` in Kotlin; spelled out because `concat!` needs literals.
pub const USER_AGENT: &str = "RunningCoach/1.0.0";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn user_agent_is_name_over_version() {
        // IntervalsClientTest: `assertEquals("RunningCoach/${AppInfo.VERSION}", AppInfo.USER_AGENT)`
        // and `Regex("""\d+\.\d+\.\d+""").matches(AppInfo.VERSION)`.
        assert_eq!(USER_AGENT, format!("RunningCoach/{VERSION}"));
        assert_eq!(VERSION.split('.').collect::<Vec<_>>().len(), 3);
        assert!(VERSION
            .split('.')
            .all(|part| !part.is_empty() && part.chars().all(|c| c.is_ascii_digit())));
    }
}
