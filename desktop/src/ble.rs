//! Transport abstraction for BeamSync Desktop (`ble` on Linux via BlueZ, `udp` for local testing).

#[cfg(target_os = "linux")]
use std::time::{SystemTime, UNIX_EPOCH};

#[cfg(target_os = "linux")]
use beamsync_core::{CheckInResult, SessionConfig, SessionManager, TokenCodec};

/// Shared BLE UUIDs matching `BleConstants.kt` on Android.
pub const SERVICE_UUID: &str = "7e570001-b3a0-4e9b-9c12-beaa00000001";
pub const TOKEN_CHAR_UUID: &str = "7e570002-b3a0-4e9b-9c12-beaa00000002";

/// Derives a stable 8-byte desktop device identifier from machine-id or host/user env vars.
pub fn desktop_device_id() -> [u8; 8] {
    let seed = std::fs::read_to_string("/etc/machine-id")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| {
            let host = std::env::var("HOSTNAME")
                .or_else(|_| std::env::var("COMPUTERNAME"))
                .unwrap_or_default();
            let user = std::env::var("USER")
                .or_else(|_| std::env::var("USERNAME"))
                .unwrap_or_default();
            format!("{host}:{user}:beamsync-desktop")
        });

    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in seed.as_bytes() {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash.to_be_bytes()
}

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
            other => Err(format!(
                "unknown --transport '{other}' (expected 'ble' or 'udp')"
            )),
        }
    }
}

#[cfg(target_os = "linux")]
fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(target_os = "linux")]
pub fn run_ble_teacher(
    room_id: String,
    secret: Vec<u8>,
    rssi_threshold_dbm: i16,
) -> Result<(), String> {
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|e| format!("tokio runtime: {e}"))?;

    rt.block_on(async move {
        use bluer::adv::{Advertisement, Type as AdvType};
        use bluer::gatt::local::{
            Application, Characteristic, CharacteristicWrite, CharacteristicWriteMethod, Service,
        };
        use bluer::Uuid;
        use tokio::sync::mpsc;

        let service_uuid: Uuid = SERVICE_UUID.parse().map_err(|e| format!("uuid: {e}"))?;
        let token_char_uuid: Uuid = TOKEN_CHAR_UUID.parse().map_err(|e| format!("uuid: {e}"))?;

        let session = bluer::Session::new()
            .await
            .map_err(|e| format!("BlueZ session: {e}"))?;
        let adapter = session
            .default_adapter()
            .await
            .map_err(|e| format!("Bluetooth adapter: {e}"))?;
        adapter
            .set_powered(true)
            .await
            .map_err(|e| format!("power on adapter: {e}"))?;

        let (tx, mut rx) = mpsc::unbounded_channel::<(Vec<u8>, bluer::Address)>();

        let app = Application {
            services: vec![Service {
                uuid: service_uuid,
                primary: true,
                characteristics: vec![Characteristic {
                    uuid: token_char_uuid,
                    write: Some(CharacteristicWrite {
                        write: true,
                        write_without_response: true,
                        method: CharacteristicWriteMethod::Fun(Box::new(move |new_value, req| {
                            let tx = tx.clone();
                            Box::pin(async move {
                                let _ = tx.send((new_value, req.device_address));
                                Ok(())
                            })
                        })),
                        ..Default::default()
                    }),
                    ..Default::default()
                }],
                ..Default::default()
            }],
            ..Default::default()
        };

        let _app_handle = adapter
            .serve_gatt_application(app)
            .await
            .map_err(|e| format!("serve GATT application: {e}"))?;

        let adv = Advertisement {
            advertisement_type: AdvType::Peripheral,
            service_uuids: [service_uuid].into_iter().collect(),
            discoverable: Some(true),
            local_name: Some("AttendBeacon".to_string()),
            ..Default::default()
        };

        let _adv_handle = adapter
            .advertise(adv)
            .await
            .map_err(|e| format!("start BLE advertisement: {e}"))?;

        println!(
            "[AttendBeacon Teacher BLE] Advertising room '{room_id}' on {} ({}) — press Ctrl+C to stop",
            adapter.name(),
            SERVICE_UUID
        );

        let mut manager = SessionManager::new(SessionConfig {
            room_id,
            secret,
            max_token_age_secs: 120,
            rssi_threshold_dbm,
            stale_timeout_secs: Some(300),
        });

        loop {
            tokio::select! {
                _ = tokio::signal::ctrl_c() => {
                    println!("\n[AttendBeacon Teacher BLE] Stopping beacon. Total checked in: {}", manager.count());
                    break;
                }
                Some((packet, addr)) = rx.recv() => {
                    let now = now_secs();
                    // Connected GATT write; BlueZ doesn't expose per-write RSSI, so use -60 dBm.
                    match manager.process_packet(&packet, -60, now) {
                        Ok(CheckInResult::CheckedIn(rec)) => {
                            println!("[CHECK-IN] {} via BLE {} (total: {})", rec.student_id, addr, manager.count());
                        }
                        Ok(CheckInResult::Refreshed(rec)) => {
                            println!("[REFRESH]  {} (#{}, total: {})", rec.student_id, rec.check_in_count, manager.count());
                        }
                        Ok(CheckInResult::OutOfRange { student_id, rssi_dbm }) => {
                            println!("[IGNORED]  {student_id} out of range ({rssi_dbm} dBm)");
                        }
                        Ok(CheckInResult::DeviceConflict {
                            student_id,
                            bound_student_id,
                        }) => {
                            eprintln!(
                                "[CONFLICT] rejected '{student_id}' from {addr}: device already bound to '{bound_student_id}'"
                            );
                        }
                        Err(err) => {
                            eprintln!("[REJECTED] BLE packet from {addr}: {err}");
                        }
                    }
                }
            }
        }

        Ok(())
    })
}

#[cfg(target_os = "linux")]
pub fn run_ble_student(room_id: String, student_id: String, secret: Vec<u8>) -> Result<(), String> {
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|e| format!("tokio runtime: {e}"))?;

    rt.block_on(async move {
        use bluer::{AdapterEvent, Uuid};
        use futures_util::StreamExt;

        let service_uuid: Uuid = SERVICE_UUID.parse().map_err(|e| format!("uuid: {e}"))?;
        let token_char_uuid: Uuid = TOKEN_CHAR_UUID.parse().map_err(|e| format!("uuid: {e}"))?;

        let now = now_secs();
        let nonce = (now & 0xffff_ffff) as u32;
        let device_id = desktop_device_id();
        let packet = TokenCodec::issue(&secret, &room_id, &student_id, device_id, now, nonce)
            .map_err(|e| format!("token error: {e}"))?;

        let session = bluer::Session::new()
            .await
            .map_err(|e| format!("BlueZ session: {e}"))?;
        let adapter = session
            .default_adapter()
            .await
            .map_err(|e| format!("Bluetooth adapter: {e}"))?;
        adapter
            .set_powered(true)
            .await
            .map_err(|e| format!("power on adapter: {e}"))?;

        println!("[AttendBeacon Student BLE] Scanning for teacher beacon ({SERVICE_UUID})...");
        let mut events = adapter
            .discover_devices_with_changes()
            .await
            .map_err(|e| format!("discover devices: {e}"))?;

        let timeout = tokio::time::sleep(std::time::Duration::from_secs(20));
        tokio::pin!(timeout);

        loop {
            tokio::select! {
                _ = &mut timeout => {
                    return Err("timed out after 20s waiting for an AttendBeacon teacher beacon".to_string());
                }
                maybe_ev = events.next() => {
                    let Some(ev) = maybe_ev else {
                        return Err("BLE discovery stream ended".to_string());
                    };
                    if let AdapterEvent::DeviceAdded(addr) = ev {
                        let device = match adapter.device(addr) {
                            Ok(d) => d,
                            Err(_) => continue,
                        };
                        let uuids = device.uuids().await.ok().flatten().unwrap_or_default();
                        if !uuids.contains(&service_uuid) {
                            continue;
                        }
                        println!("[AttendBeacon Student BLE] Found beacon at {addr}, connecting...");
                        if !device.is_connected().await.unwrap_or(false) {
                            device.connect().await.map_err(|e| format!("connect {addr}: {e}"))?;
                        }
                        for svc in device.services().await.map_err(|e| format!("services: {e}"))? {
                            if svc.uuid().await.ok() != Some(service_uuid) {
                                continue;
                            }
                            for ch in svc.characteristics().await.map_err(|e| format!("chars: {e}"))? {
                                if ch.uuid().await.ok() == Some(token_char_uuid) {
                                    ch.write(&packet).await.map_err(|e| format!("write token: {e}"))?;
                                    println!("[AttendBeacon Student BLE] Attendance token delivered for '{student_id}'!");
                                    let _ = device.disconnect().await;
                                    return Ok(());
                                }
                            }
                        }
                        let _ = device.disconnect().await;
                        return Err("beacon did not expose AttendBeacon token characteristic".to_string());
                    }
                }
            }
        }
    })
}

#[cfg(not(target_os = "linux"))]
pub fn run_ble_teacher(
    _room_id: String,
    _secret: Vec<u8>,
    _rssi_threshold_dbm: i16,
) -> Result<(), String> {
    Err("Laptop BLE mode is currently supported on Linux (BlueZ); use --transport udp here".to_string())
}

#[cfg(not(target_os = "linux"))]
pub fn run_ble_student(_room_id: String, _student_id: String, _secret: Vec<u8>) -> Result<(), String> {
    Err("Laptop BLE mode is currently supported on Linux (BlueZ); use --transport udp here".to_string())
}
