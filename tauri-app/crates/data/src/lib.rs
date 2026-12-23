//! I/O layer for the RunningCoach migration (issue #22).
//!
//! Every module mirrors one Kotlin file under `app/src/commonMain/kotlin/com/runningcoach/`
//! (`oauth/` and `data/`), with `#[cfg(test)]` tests mirroring the Kotlin tests. The Kotlin app
//! stays the behavioural oracle. Unlike `crates/domain`, this crate owns the wire format (serde
//! DTOs and stored records), the transport seam and OAuth; the domain stays pure. See
//! `docs/DECISIONS.md` (batch 37) for the crate layout, the platform-seam mapping and the
//! hand-rolled crypto/encoding choices.

pub mod app_info;
pub mod commissioning;
pub mod credential_choice;
pub mod credentials;
pub mod decode;
#[cfg(all(feature = "desktop-store", not(target_arch = "wasm32")))]
pub mod desktop_preferences_access;
#[cfg(all(feature = "desktop-store", not(target_arch = "wasm32")))]
pub mod desktop_secret_store;
pub mod dtos;
pub mod encoding;
mod finite;
pub mod intervals_api_exception;
pub mod intervals_auth;
pub mod intervals_client;
pub mod maybe_send;
// Slice 00 F1: the native (desktop) transport. Native-only and feature-gated; the Wasm transport
// is slice 00 F4, so this never compiles for `wasm32` even if the feature were enabled there.
#[cfg(all(feature = "native-transport", not(target_arch = "wasm32")))]
pub mod native_transport;
pub mod oauth_authorization;
pub mod oauth_errors;
pub mod oauth_pkce;
pub mod oauth_protocol;
pub mod pending_intent;
pub mod preference_platform;
pub mod preference_records;
pub mod preferences_access;
#[cfg(all(feature = "desktop-store", not(target_arch = "wasm32")))]
pub mod preferences_store;
// Slice 11 K4: the typed write reservations (Kotlin's `WriteReservations` + `PreferenceResources`).
pub mod reservation;
// Slice 00 F2: the keyring-backed `SecretStore` (Kotlin's `KeyringSecretStore`). Native-only and
// feature-gated; the Wasm build never compiles it, so the keyring dependency never reaches `wasm32`.
#[cfg(all(feature = "secret-store", not(target_arch = "wasm32")))]
pub mod secret_store;
pub mod stored_state;
pub mod transport_platform;
