//! Compact binary attendance token encoding and HMAC-SHA256 verification.

use std::fmt;

const TOKEN_VERSION: u8 = 2;
const MAC_LEN: usize = 8;
const DEVICE_ID_LEN: usize = 8;

/// Errors returned while encoding, decoding, or verifying an attendance token.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TokenError {
    FieldTooLong(&'static str),
    InvalidCharacters(&'static str),
    MalformedPacket,
    UnsupportedVersion(u8),
    InvalidSignature,
    RoomMismatch,
    Expired,
}

impl fmt::Display for TokenError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::FieldTooLong(field) => write!(f, "{field} exceeds maximum length"),
            Self::InvalidCharacters(field) => write!(f, "{field} contains invalid control characters"),
            Self::MalformedPacket => write!(f, "malformed token packet"),
            Self::UnsupportedVersion(v) => write!(f, "unsupported token version: {v}"),
            Self::InvalidSignature => write!(f, "invalid token signature"),
            Self::RoomMismatch => write!(f, "token room does not match active session"),
            Self::Expired => write!(f, "token has expired"),
        }
    }
}

impl std::error::Error for TokenError {}

/// Decoded attendance token transmitted from a student device to a teacher beacon.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AttendanceToken {
    pub version: u8,
    pub room_id: String,
    pub student_id: String,
    pub device_id: [u8; DEVICE_ID_LEN],
    pub issued_at_secs: u64,
    pub nonce: u32,
}

fn has_control_chars(s: &str) -> bool {
    s.chars().any(char::is_control)
}

/// Issues and verifies compact HMAC-SHA256-signed attendance tokens.
pub struct TokenCodec;

impl TokenCodec {
    /// Creates and serializes a signed binary attendance token.
    pub fn issue(
        secret: &[u8],
        room_id: &str,
        student_id: &str,
        device_id: [u8; DEVICE_ID_LEN],
        issued_at_secs: u64,
        nonce: u32,
    ) -> Result<Vec<u8>, TokenError> {
        if has_control_chars(room_id) {
            return Err(TokenError::InvalidCharacters("room_id"));
        }
        if has_control_chars(student_id) {
            return Err(TokenError::InvalidCharacters("student_id"));
        }

        let room_bytes = room_id.as_bytes();
        let student_bytes = student_id.as_bytes();
        if room_bytes.is_empty() || room_bytes.len() > u8::MAX as usize {
            return Err(TokenError::FieldTooLong("room_id"));
        }
        if student_bytes.is_empty() || student_bytes.len() > u8::MAX as usize {
            return Err(TokenError::FieldTooLong("student_id"));
        }

        let mut payload = Vec::with_capacity(
            1 + 1 + room_bytes.len() + 1 + student_bytes.len() + DEVICE_ID_LEN + 8 + 4 + MAC_LEN,
        );
        payload.push(TOKEN_VERSION);
        payload.push(room_bytes.len() as u8);
        payload.extend_from_slice(room_bytes);
        payload.push(student_bytes.len() as u8);
        payload.extend_from_slice(student_bytes);
        payload.extend_from_slice(&device_id);
        payload.extend_from_slice(&issued_at_secs.to_be_bytes());
        payload.extend_from_slice(&nonce.to_be_bytes());

        let tag = hmac_sha256(secret, &payload);
        payload.extend_from_slice(&tag[..MAC_LEN]);
        Ok(payload)
    }

    /// Decodes and verifies a binary attendance token against the expected room and freshness window.
    pub fn verify(
        secret: &[u8],
        expected_room: &str,
        bytes: &[u8],
        now_secs: u64,
        max_age_secs: u64,
    ) -> Result<AttendanceToken, TokenError> {
        if bytes.len() < 1 + 1 + 1 + DEVICE_ID_LEN + 8 + 4 + MAC_LEN {
            return Err(TokenError::MalformedPacket);
        }

        let (body, mac) = bytes.split_at(bytes.len() - MAC_LEN);
        let expected_tag = hmac_sha256(secret, body);
        if !constant_time_eq(mac, &expected_tag[..MAC_LEN]) {
            return Err(TokenError::InvalidSignature);
        }

        let version = body[0];
        if version != TOKEN_VERSION {
            return Err(TokenError::UnsupportedVersion(version));
        }

        let mut cursor = 1usize;
        let room_len = *body.get(cursor).ok_or(TokenError::MalformedPacket)? as usize;
        cursor += 1;
        let room_slice = body.get(cursor..cursor + room_len).ok_or(TokenError::MalformedPacket)?;
        cursor += room_len;

        let student_len = *body.get(cursor).ok_or(TokenError::MalformedPacket)? as usize;
        cursor += 1;
        let student_slice = body.get(cursor..cursor + student_len).ok_or(TokenError::MalformedPacket)?;
        cursor += student_len;

        if cursor + DEVICE_ID_LEN + 12 != body.len() {
            return Err(TokenError::MalformedPacket);
        }

        let device_id: [u8; DEVICE_ID_LEN] = body[cursor..cursor + DEVICE_ID_LEN]
            .try_into()
            .map_err(|_| TokenError::MalformedPacket)?;
        cursor += DEVICE_ID_LEN;

        let issued_at_secs = u64::from_be_bytes(
            body[cursor..cursor + 8]
                .try_into()
                .map_err(|_| TokenError::MalformedPacket)?,
        );
        let nonce = u32::from_be_bytes(
            body[cursor + 8..cursor + 12]
                .try_into()
                .map_err(|_| TokenError::MalformedPacket)?,
        );

        let room_id = std::str::from_utf8(room_slice)
            .map_err(|_| TokenError::MalformedPacket)?
            .to_owned();
        let student_id = std::str::from_utf8(student_slice)
            .map_err(|_| TokenError::MalformedPacket)?
            .to_owned();

        if room_id.is_empty() || has_control_chars(&room_id) {
            return Err(TokenError::InvalidCharacters("room_id"));
        }
        if student_id.is_empty() || has_control_chars(&student_id) {
            return Err(TokenError::InvalidCharacters("student_id"));
        }

        if room_id != expected_room {
            return Err(TokenError::RoomMismatch);
        }

        // Allow small clock skew (+30s) in addition to max_age_secs.
        if now_secs > issued_at_secs.saturating_add(max_age_secs)
            || issued_at_secs > now_secs.saturating_add(30)
        {
            return Err(TokenError::Expired);
        }

        Ok(AttendanceToken {
            version,
            room_id,
            student_id,
            device_id,
            issued_at_secs,
            nonce,
        })
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Self-contained RFC 2104 HMAC-SHA256 so `beamsync-core` compiles offline without external crates.
fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    const BLOCK_SIZE: usize = 64;
    let mut normalized_key = [0u8; BLOCK_SIZE];
    if key.len() > BLOCK_SIZE {
        let hashed = sha256(key);
        normalized_key[..32].copy_from_slice(&hashed);
    } else {
        normalized_key[..key.len()].copy_from_slice(key);
    }

    let mut o_key_pad = [0x5cu8; BLOCK_SIZE];
    let mut i_key_pad = [0x36u8; BLOCK_SIZE];
    for i in 0..BLOCK_SIZE {
        o_key_pad[i] ^= normalized_key[i];
        i_key_pad[i] ^= normalized_key[i];
    }

    let mut inner = Vec::with_capacity(BLOCK_SIZE + data.len());
    inner.extend_from_slice(&i_key_pad);
    inner.extend_from_slice(data);
    let inner_hash = sha256(&inner);

    let mut outer = Vec::with_capacity(BLOCK_SIZE + 32);
    outer.extend_from_slice(&o_key_pad);
    outer.extend_from_slice(&inner_hash);
    sha256(&outer)
}

/// Self-contained FIPS 180-4 SHA-256.
fn sha256(data: &[u8]) -> [u8; 32] {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];

    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];

    let bit_len = (data.len() as u64) * 8;
    let mut padded = data.to_vec();
    padded.push(0x80);
    while (padded.len() % 64) != 56 {
        padded.push(0);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in padded.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }

        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);

            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }

        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    }

    let mut out = [0u8; 32];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn issue_and_verify_roundtrip() {
        let secret = b"class-secret-key";
        let device_id = [1, 2, 3, 4, 5, 6, 7, 8];
        let packet = TokenCodec::issue(secret, "CS101", "stu-42", device_id, 1_000, 77).unwrap();
        let decoded = TokenCodec::verify(secret, "CS101", &packet, 1_005, 60).unwrap();

        assert_eq!(decoded.version, TOKEN_VERSION);
        assert_eq!(decoded.room_id, "CS101");
        assert_eq!(decoded.student_id, "stu-42");
        assert_eq!(decoded.device_id, device_id);
        assert_eq!(decoded.issued_at_secs, 1_000);
        assert_eq!(decoded.nonce, 77);
    }

    #[test]
    fn rejects_tampered_or_expired_tokens() {
        let secret = b"class-secret-key";
        let device_id = [9, 8, 7, 6, 5, 4, 3, 2];
        let mut packet = TokenCodec::issue(secret, "CS101", "stu-42", device_id, 1_000, 1).unwrap();
        packet[4] ^= 0xff;
        assert_eq!(
            TokenCodec::verify(secret, "CS101", &packet, 1_005, 60),
            Err(TokenError::InvalidSignature)
        );

        let valid = TokenCodec::issue(secret, "CS101", "stu-42", device_id, 1_000, 1).unwrap();
        assert_eq!(
            TokenCodec::verify(secret, "CS101", &valid, 1_100, 60),
            Err(TokenError::Expired)
        );
        assert_eq!(
            TokenCodec::verify(secret, "OTHER", &valid, 1_005, 60),
            Err(TokenError::RoomMismatch)
        );
    }

    #[test]
    fn rejects_control_characters_in_room_and_student_id() {
        let secret = b"class-secret-key";
        let device_id = [0u8; 8];
        for bad in ["CS\t101", "CS\n101", "CS\r101"] {
            assert_eq!(
                TokenCodec::issue(secret, bad, "stu-1", device_id, 1_000, 1),
                Err(TokenError::InvalidCharacters("room_id"))
            );
            assert_eq!(
                TokenCodec::issue(secret, "CS101", bad, device_id, 1_000, 1),
                Err(TokenError::InvalidCharacters("student_id"))
            );
        }
    }
}
