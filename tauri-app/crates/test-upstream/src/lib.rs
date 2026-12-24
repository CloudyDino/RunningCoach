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
mod write_matrix;

#[cfg(not(target_arch = "wasm32"))]
pub use handler::{
    upstream_request, FakeIntervalsUpstream, Faults, PauseGate, ScriptRule, UpstreamBehavior,
    UpstreamCall, ANY_WRITE,
};
#[cfg(not(target_arch = "wasm32"))]
pub use model::{
    Activity, AppliedPlan, Event, FakeAthlete, FakeCredential, FakeOAuthGrant, Folder, Interval,
    SportSettings, SyntheticIntervals, TrainingAvailability, UpstreamExchange, UpstreamFailure,
    UpstreamOptions, UpstreamRequest, UpstreamResponse, UpstreamState, WireFields, Workout,
    API_PREFIX, APPROVE_PATH, AUTHORIZE_PATH, DISCONNECT_PATH, FAKE_ORIGIN, OAUTH_CLIENT_ID,
    OAUTH_TOKEN_PATH, SYNTHETIC_ECHOED_KEY,
};
#[cfg(not(target_arch = "wasm32"))]
pub use profile::{FixedClock, TestProfile};
#[cfg(not(target_arch = "wasm32"))]
pub use server::LoopbackUpstream;
#[cfg(not(target_arch = "wasm32"))]
pub use write_matrix::{
    assert_outcome_matches_landed, BlindPostReplayCheck, MatrixFault, MatrixFuture,
    MatrixObservation, MatrixOutcome, MatrixRecoveryAction, MatrixWritePath, WriteMatrix,
};
#[cfg(not(target_arch = "wasm32"))]
pub use UpstreamFailure as UpstreamTransportFailure;
