//! Native-only test support for the synthetic intervals.icu upstream.
//!
//! This crate is a dev-dependency only. Its public surface is empty for Wasm, and no production
//! crate depends on it.

#[cfg(not(target_arch = "wasm32"))]
mod handler;
#[cfg(not(target_arch = "wasm32"))]
mod model;
#[cfg(not(target_arch = "wasm32"))]
mod profile;
#[cfg(not(target_arch = "wasm32"))]
mod server;

#[cfg(not(target_arch = "wasm32"))]
pub use handler::FakeIntervalsUpstream;
#[cfg(not(target_arch = "wasm32"))]
pub use model::{
    AppliedPlan, FakeAthlete, FakeCredential, FakeOAuthGrant, Folder, SportSettings,
    SyntheticIntervals, TrainingAvailability, UpstreamExchange, UpstreamRequest, UpstreamResponse,
    UpstreamState, Workout, API_PREFIX, APPROVE_PATH, AUTHORIZE_PATH, DISCONNECT_PATH,
    OAUTH_CLIENT_ID, OAUTH_TOKEN_PATH, SYNTHETIC_ECHOED_KEY,
};
#[cfg(not(target_arch = "wasm32"))]
pub use profile::{FixedClock, TestProfile};
#[cfg(not(target_arch = "wasm32"))]
pub use server::LoopbackUpstream;
