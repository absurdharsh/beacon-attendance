//! BeamSync Desktop CLI: run a laptop as either a Teacher Beacon or a Student Client.
//!
//! Uses UDP loopback/LAN as an offline-ready transport stand-in so the shared `beamsync-core`
//! engine can be exercised immediately on Linux/macOS/Windows before wiring `btleplug`/`bluer`.

mod ble;

use std::env;
use std::net::UdpSocket;
use std::process;
use std::time::{SystemTime, UNIX_EPOCH};

use beamsync_core::{CheckInResult, SessionConfig, SessionManager, TokenCodec};
use ble::TransportKind;

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn print_usage() {
    eprintln!(
        "AttendBeacon Desktop Runner\n\n\
         USAGE:\n  \
           beamsync teacher --room <ROOM> --secret <SECRET> [--transport udp|ble] [--bind <ADDR>] [--rssi <DBM>]\n  \
           beamsync student --room <ROOM> --student-id <ID> --secret <SECRET> [--transport udp|ble] [--target <ADDR>]\n"
    );
}

fn parse_flag(args: &[String], flag: &str) -> Option<String> {
    args.windows(2)
        .find(|w| w[0] == flag)
        .map(|w| w[1].clone())
}

fn default_transport() -> TransportKind {
    if cfg!(target_os = "linux") {
        TransportKind::Ble
    } else {
        TransportKind::Udp
    }
}

fn run_teacher(args: &[String]) -> Result<(), String> {
    let transport = match parse_flag(args, "--transport") {
        Some(val) => TransportKind::parse(&val)?,
        None => default_transport(),
    };

    let room_id = parse_flag(args, "--room").ok_or("missing --room")?;
    let secret = parse_flag(args, "--secret").ok_or("missing --secret")?;
    let rssi_threshold_dbm: i16 = parse_flag(args, "--rssi")
        .as_deref()
        .unwrap_or("-80")
        .parse()
        .map_err(|_| "invalid --rssi value")?;

    if transport == TransportKind::Ble {
        return ble::run_ble_teacher(room_id, secret.into_bytes(), rssi_threshold_dbm);
    }

    let bind_addr = parse_flag(args, "--bind").unwrap_or_else(|| "0.0.0.0:41234".to_string());

    let mut manager = SessionManager::new(SessionConfig {
        room_id: room_id.clone(),
        secret: secret.into_bytes(),
        max_token_age_secs: 120,
        rssi_threshold_dbm,
        stale_timeout_secs: Some(300),
    });

    let socket = UdpSocket::bind(&bind_addr).map_err(|e| format!("bind {bind_addr}: {e}"))?;
    println!("[AttendBeacon Teacher] Room '{room_id}' listening on {bind_addr} (RSSI >= {rssi_threshold_dbm} dBm)");

    let mut buf = [0u8; 512];
    loop {
        let (len, peer) = socket
            .recv_from(&mut buf)
            .map_err(|e| format!("recv error: {e}"))?;
        let now = now_secs();
        // Simulated proximity RSSI for local laptop testing; BLE transport supplies real RSSI.
        let simulated_rssi = -55;

        match manager.process_packet(&buf[..len], simulated_rssi, now) {
            Ok(CheckInResult::CheckedIn(rec)) => {
                println!(
                    "[CHECK-IN] {} from {} (total: {})",
                    rec.student_id,
                    peer,
                    manager.count()
                );
            }
            Ok(CheckInResult::Refreshed(rec)) => {
                println!(
                    "[REFRESH]  {} (#{}, total: {})",
                    rec.student_id,
                    rec.check_in_count,
                    manager.count()
                );
            }
            Ok(CheckInResult::OutOfRange { student_id, rssi_dbm }) => {
                println!("[IGNORED]  {student_id} out of range ({rssi_dbm} dBm)");
            }
            Ok(CheckInResult::DeviceConflict {
                student_id,
                bound_student_id,
            }) => {
                eprintln!(
                    "[CONFLICT] rejected '{student_id}' from {peer}: device already bound to '{bound_student_id}'"
                );
            }
            Err(err) => {
                eprintln!("[REJECTED] packet from {peer}: {err}");
            }
        }
    }
}

fn run_student(args: &[String]) -> Result<(), String> {
    let transport = match parse_flag(args, "--transport") {
        Some(val) => TransportKind::parse(&val)?,
        None => default_transport(),
    };

    let room_id = parse_flag(args, "--room").ok_or("missing --room")?;
    let student_id = parse_flag(args, "--student-id").ok_or("missing --student-id")?;
    let secret = parse_flag(args, "--secret").ok_or("missing --secret")?;

    if transport == TransportKind::Ble {
        return ble::run_ble_student(room_id, student_id, secret.into_bytes());
    }

    let target = parse_flag(args, "--target").unwrap_or_else(|| "127.0.0.1:41234".to_string());

    let now = now_secs();
    let nonce = (now & 0xffff_ffff) as u32;
    let device_id = ble::desktop_device_id();
    let packet = TokenCodec::issue(secret.as_bytes(), &room_id, &student_id, device_id, now, nonce)
        .map_err(|e| format!("token error: {e}"))?;

    let socket = UdpSocket::bind("0.0.0.0:0").map_err(|e| format!("socket error: {e}"))?;
    socket
        .send_to(&packet, &target)
        .map_err(|e| format!("send to {target}: {e}"))?;

    println!(
        "[AttendBeacon Student] Sent {}B attendance token for '{student_id}' to room '{room_id}' ({target})",
        packet.len()
    );
    Ok(())
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 {
        print_usage();
        process::exit(1);
    }

    let result = match args[1].as_str() {
        "teacher" => run_teacher(&args[2..]),
        "student" => run_student(&args[2..]),
        _ => {
            print_usage();
            process::exit(1);
        }
    };

    if let Err(err) = result {
        eprintln!("Error: {err}");
        process::exit(1);
    }
}
