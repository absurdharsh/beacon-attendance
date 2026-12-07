//! In-memory peer hash map and attendance deduplication for a teacher's active session.

use std::collections::HashMap;

use crate::token::{TokenCodec, TokenError};

/// Configuration for a teacher's BeamSync attendance session.
#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub room_id: String,
    pub secret: Vec<u8>,
    pub max_token_age_secs: u64,
    pub rssi_threshold_dbm: i16,
    pub stale_timeout_secs: Option<u64>,
}

/// Attendance state tracked per student in the teacher's in-memory hash map.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AttendeeRecord {
    pub student_id: String,
    pub first_seen_secs: u64,
    pub last_seen_secs: u64,
    pub best_rssi_dbm: i16,
    pub check_in_count: u32,
}

/// Outcome of processing an incoming BLE attendance packet.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CheckInResult {
    /// First time this student checked in during the session.
    CheckedIn(AttendeeRecord),
    /// Student was already in the hash map; their last-seen timestamp and RSSI were updated.
    Refreshed(AttendeeRecord),
    /// Packet was valid but the BLE signal was weaker than `rssi_threshold_dbm`.
    OutOfRange { student_id: String, rssi_dbm: i16 },
}

/// Manages the live `HashMap<String, AttendeeRecord>` of connected/checked-in students.
pub struct SessionManager {
    config: SessionConfig,
    attendees: HashMap<String, AttendeeRecord>,
}

impl SessionManager {
    /// Creates a new attendance session with an empty peer hash map.
    pub fn new(config: SessionConfig) -> Self {
        Self {
            config,
            attendees: HashMap::new(),
        }
    }

    /// Verifies an incoming binary token packet and updates the peer hash map.
    pub fn process_packet(
        &mut self,
        packet: &[u8],
        rssi_dbm: i16,
        now_secs: u64,
    ) -> Result<CheckInResult, TokenError> {
        let token = TokenCodec::verify(
            &self.config.secret,
            &self.config.room_id,
            packet,
            now_secs,
            self.config.max_token_age_secs,
        )?;

        if rssi_dbm < self.config.rssi_threshold_dbm {
            return Ok(CheckInResult::OutOfRange {
                student_id: token.student_id,
                rssi_dbm,
            });
        }

        if let Some(existing) = self.attendees.get_mut(&token.student_id) {
            existing.last_seen_secs = now_secs;
            if rssi_dbm > existing.best_rssi_dbm {
                existing.best_rssi_dbm = rssi_dbm;
            }
            existing.check_in_count = existing.check_in_count.saturating_add(1);
            return Ok(CheckInResult::Refreshed(existing.clone()));
        }

        let record = AttendeeRecord {
            student_id: token.student_id.clone(),
            first_seen_secs: now_secs,
            last_seen_secs: now_secs,
            best_rssi_dbm: rssi_dbm,
            check_in_count: 1,
        };
        self.attendees.insert(token.student_id, record.clone());
        Ok(CheckInResult::CheckedIn(record))
    }

    /// Removes attendees whose `last_seen_secs` is older than `stale_timeout_secs`.
    pub fn prune_stale(&mut self, now_secs: u64) -> usize {
        let Some(timeout) = self.config.stale_timeout_secs else {
            return 0;
        };
        let before = self.attendees.len();
        self.attendees
            .retain(|_, rec| now_secs.saturating_sub(rec.last_seen_secs) <= timeout);
        before - self.attendees.len()
    }

    /// Returns a deterministic snapshot of the current attendance roster.
    pub fn roster(&self) -> Vec<AttendeeRecord> {
        let mut list: Vec<AttendeeRecord> = self.attendees.values().cloned().collect();
        list.sort_by(|a, b| {
            a.first_seen_secs
                .cmp(&b.first_seen_secs)
                .then_with(|| a.student_id.cmp(&b.student_id))
        });
        list
    }

    /// Returns the number of unique students currently in the hash map.
    pub fn count(&self) -> usize {
        self.attendees.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_config() -> SessionConfig {
        SessionConfig {
            room_id: "CS101".to_string(),
            secret: b"room-secret".to_vec(),
            max_token_age_secs: 60,
            rssi_threshold_dbm: -80,
            stale_timeout_secs: Some(120),
        }
    }

    #[test]
    fn deduplicates_repeated_ble_packets_and_enforces_rssi() {
        let mut mgr = SessionManager::new(test_config());
        let pkt = TokenCodec::issue(b"room-secret", "CS101", "alice", 100, 1).unwrap();

        let far = mgr.process_packet(&pkt, -92, 102).unwrap();
        assert!(matches!(far, CheckInResult::OutOfRange { .. }));
        assert_eq!(mgr.count(), 0);

        let first = mgr.process_packet(&pkt, -65, 103).unwrap();
        assert!(matches!(first, CheckInResult::CheckedIn(_)));
        assert_eq!(mgr.count(), 1);

        let second = mgr.process_packet(&pkt, -58, 110).unwrap();
        match second {
            CheckInResult::Refreshed(rec) => {
                assert_eq!(rec.check_in_count, 2);
                assert_eq!(rec.best_rssi_dbm, -58);
                assert_eq!(rec.first_seen_secs, 103);
                assert_eq!(rec.last_seen_secs, 110);
            }
            other => panic!("expected Refreshed, got {other:?}"),
        }
        assert_eq!(mgr.count(), 1);
    }

    #[test]
    fn prunes_stale_attendees() {
        let mut mgr = SessionManager::new(test_config());
        let pkt = TokenCodec::issue(b"room-secret", "CS101", "bob", 100, 1).unwrap();
        mgr.process_packet(&pkt, -60, 105).unwrap();
        assert_eq!(mgr.count(), 1);

        assert_eq!(mgr.prune_stale(200), 0);
        assert_eq!(mgr.prune_stale(250), 1);
        assert_eq!(mgr.count(), 0);
    }
}
