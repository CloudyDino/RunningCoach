use std::path::PathBuf;
use std::sync::Arc;

use chrono::{DateTime, NaiveDate, Utc};

use crate::SyntheticIntervals;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FixedClock {
    instant: DateTime<Utc>,
}

impl FixedClock {
    pub fn at(instant: DateTime<Utc>) -> Self {
        Self { instant }
    }

    pub fn now(&self) -> DateTime<Utc> {
        self.instant
    }

    pub fn today(&self) -> NaiveDate {
        self.instant.date_naive()
    }
}

impl Default for FixedClock {
    fn default() -> Self {
        Self::at(
            "2026-12-07T12:00:00Z"
                .parse()
                .expect("synthetic clock is valid"),
        )
    }
}

#[derive(Clone, Debug)]
pub struct TestProfile {
    pub config_dir: PathBuf,
    pub keychain_service: String,
    pub fake_base_url: String,
    pub clock: Arc<FixedClock>,
}

impl TestProfile {
    pub const KEYCHAIN_SERVICE: &'static str = "com.cloudydino.runningcoach.test";

    pub fn new(config_dir: impl Into<PathBuf>, fake_base_url: impl Into<String>) -> Self {
        Self {
            config_dir: config_dir.into(),
            keychain_service: Self::KEYCHAIN_SERVICE.to_string(),
            fake_base_url: fake_base_url.into(),
            clock: Arc::new(FixedClock::default()),
        }
    }

    pub fn with_clock(mut self, clock: FixedClock) -> Self {
        self.clock = Arc::new(clock);
        self
    }

    pub fn synthetic_today(&self) -> NaiveDate {
        SyntheticIntervals::today()
    }
}
