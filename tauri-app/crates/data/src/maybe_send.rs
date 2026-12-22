//! `Send`/`Sync` bounds that hold on native targets and vanish on `wasm32`.
//!
//! No Kotlin counterpart: Kotlin's coroutines need no thread-safety bounds. Tauri runs async commands
//! on a multi-threaded runtime and keeps managed `State` behind `Send + Sync`, so on native targets the
//! client's engine, retry wait, logger, platform constants and every future they return must be
//! `Send` (and the shared ones `Sync`). In a browser everything runs on one thread and JS-backed
//! values (`JsValue`, `JsFuture`) are not `Send`, so the bounds are dropped there. Error causes are
//! `Send + Sync` everywhere ([`DynError`]): an error crosses threads as easily as a result does.

use std::future::Future;
use std::pin::Pin;

#[cfg(not(target_arch = "wasm32"))]
mod bounds {
    /// `Send` natively; nothing on `wasm32`.
    pub trait MaybeSend: Send {}
    impl<T: Send + ?Sized> MaybeSend for T {}

    /// `Sync` natively; nothing on `wasm32`.
    pub trait MaybeSync: Sync {}
    impl<T: Sync + ?Sized> MaybeSync for T {}

    /// A boxed future, `Send` natively.
    pub type BoxFuture<'a, T> = super::Pin<Box<dyn super::Future<Output = T> + Send + 'a>>;

    /// A shared callback, `Send + Sync` natively.
    pub type SharedFn<A, R> = dyn Fn(A) -> R + Send + Sync;
}

#[cfg(target_arch = "wasm32")]
mod bounds {
    /// `Send` natively; nothing on `wasm32`.
    pub trait MaybeSend {}
    impl<T: ?Sized> MaybeSend for T {}

    /// `Sync` natively; nothing on `wasm32`.
    pub trait MaybeSync {}
    impl<T: ?Sized> MaybeSync for T {}

    /// A boxed future, `Send` natively.
    pub type BoxFuture<'a, T> = super::Pin<Box<dyn super::Future<Output = T> + 'a>>;

    /// A shared callback, `Send + Sync` natively.
    pub type SharedFn<A, R> = dyn Fn(A) -> R;
}

pub use bounds::{BoxFuture, MaybeSend, MaybeSync, SharedFn};

/// An error's cause, `Send + Sync` on every target.
pub type DynError = Box<dyn std::error::Error + Send + Sync>;
