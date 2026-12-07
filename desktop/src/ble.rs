//! Transport abstraction for BeamSync Desktop (`udp` for offline local testing, `ble` for laptop BLE).

/// Shared BLE UUIDs matching `BleConstants.kt` on Android.
pub const SERVICE_UUID: &str = "7e570001-b3a0-4e9b-9c12-beaa00000001";
pub const TOKEN_CHAR_UUID: &str = "7e570002-b3a0-4e9b-9c12-beaa00000002";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransportKind {
    Udp,
    Ble,
}

impl TransportKind {
    pub fn parse(value: &str) -> Result<Self, String> {
        match value {
            "udp" => Ok(Self::Udp),
            "ble" => Ok(Self::Ble),
            other => Err(format!("unknown --transport '{other}' (expected 'udp' or 'ble')")),
        }
    }
}

/// Placeholder entrypoint for native laptop BLE (`bluer` on Linux / `btleplug` cross-platform).
///
/// Enable the `ble` feature in `desktop/Cargo.toml` once crates are fetched online.
pub fn ensure_ble_available() -> Result<(), String> {
    Err(format!(
        "laptop BLE transport is not enabled in this offline build; \
         enable `btleplug`/`bluer` in desktop/Cargo.toml (service {SERVICE_UUID}, char {TOKEN_CHAR_UUID}) \
         or use `--transport udp` for local testing"
    ))
}
