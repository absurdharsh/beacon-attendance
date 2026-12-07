//! BeamSync Core: portable attendance engine for Android (via UniFFI/JNI) and Laptop (desktop).
//!
//! Models a Bitchat-style peer hash map where a teacher's beacon collects and deduplicates
//! compact, HMAC-signed attendance tokens from nearby students over BLE.

pub mod jni;
pub mod session;
pub mod token;

pub use session::{AttendeeRecord, CheckInResult, SessionConfig, SessionManager};
pub use token::{AttendanceToken, TokenCodec, TokenError};
