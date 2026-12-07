//! Shared mobile session boundary; all blocking core operations run on one owned thread.
mod adapters;
mod filtering;
mod session;
mod types;

pub use adapters::Platform;
pub use filtering::{FilterConfig, TextFilterMode, test_filter};
pub use session::MobileSession;
pub use types::{
    AdapterError, BackgroundCapture, BackgroundClipboardSource, BackgroundSyncResult,
    ClipboardText, InboxMetadata, MobileConfig, MobileError, SensitivePolicy, SessionStatus,
    SyncDirection, SyncOutcome,
};

uniffi::setup_scaffolding!();

/// Delay between connection recovery attempts after consecutive transient failures.
/// Lifecycle and network changes may wake a platform scheduler sooner.
#[uniffi::export]
pub fn reconnect_delay_ms(failures: u32) -> u64 {
    (1_000_u64 << failures.saturating_sub(1).min(5)).min(30_000)
}
