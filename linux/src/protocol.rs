use anyhow::{bail, Result};
use crc32fast::Hasher;
use std::io::{Read, Write};

pub const MAGIC: [u8; 2] = [0x53, 0x56]; // "SV"
pub const VERSION: u8 = 0x02;

pub const HEADER_LEN: usize = 20; // magic(2) + ver(1) + type(1) + seq(4) + ts(8) + len(4)
pub const MAX_PAYLOAD_LEN: usize = 4 * 1024 * 1024; // 4 MiB safety cap

pub const TYPE_AUDIO: u8 = 0x01;
pub const TYPE_CONTROL: u8 = 0x02;
pub const TYPE_HEARTBEAT: u8 = 0x03;
pub const TYPE_VIDEO: u8 = 0x04;

pub const CTRL_REQUEST_IDR: u8 = 0x01;

pub const VIDEO_SUBHEADER_LEN: usize = 4; // flags(1) + rotation(1) + reserved(2)
pub const VIDEO_FLAG_KEYFRAME: u8 = 0x01;
pub const VIDEO_FLAG_CONFIG: u8 = 0x02;

#[derive(Debug, PartialEq, Eq)]
pub enum Packet {
    Audio {
        seq: u32,
        payload: Vec<u8>,
    },
    Video {
        seq: u32,
        timestamp_us: u64,
        flags: u8,
        /// Clockwise rotation in 90-degree increments (0..=3).
        rotation: u8,
        /// Annex-B H.264 NAL units.
        payload: Vec<u8>,
    },
    Heartbeat {
        seq: u32,
        timestamp_us: u64,
    },
    Control {
        seq: u32,
        cmd: u8,
        data: Vec<u8>,
    },
}

/// Read one complete v2 packet from `r`, validating magic, version, length, and CRC32.
pub fn read_packet(r: &mut impl Read) -> Result<Packet> {
    // --- Fixed header (20 bytes) ---
    let mut hdr = [0u8; HEADER_LEN];
    r.read_exact(&mut hdr)?;

    if hdr[0] != MAGIC[0] || hdr[1] != MAGIC[1] {
        bail!("Bad magic: {:02x} {:02x}", hdr[0], hdr[1]);
    }
    if hdr[2] != VERSION {
        bail!(
            "Unsupported protocol version: {} (expected {VERSION})",
            hdr[2]
        );
    }

    let packet_type = hdr[3];
    let seq = u32::from_le_bytes(hdr[4..8].try_into().unwrap());
    let timestamp_us = u64::from_le_bytes(hdr[8..16].try_into().unwrap());
    let payload_len = u32::from_le_bytes(hdr[16..20].try_into().unwrap()) as usize;

    if payload_len > MAX_PAYLOAD_LEN {
        bail!("Payload length {payload_len} exceeds max {MAX_PAYLOAD_LEN}");
    }

    // --- Payload ---
    let mut payload = vec![0u8; payload_len];
    r.read_exact(&mut payload)?;

    // --- CRC32 trailer ---
    let mut crc_bytes = [0u8; 4];
    r.read_exact(&mut crc_bytes)?;
    let expected_crc = u32::from_le_bytes(crc_bytes);

    let mut hasher = Hasher::new();
    hasher.update(&hdr);
    hasher.update(&payload);
    let actual_crc = hasher.finalize();

    if actual_crc != expected_crc {
        bail!("CRC32 mismatch (got {actual_crc:#010x}, expected {expected_crc:#010x})");
    }

    let pkt = match packet_type {
        TYPE_AUDIO => Packet::Audio { seq, payload },
        TYPE_VIDEO => {
            if payload.len() < VIDEO_SUBHEADER_LEN {
                bail!(
                    "Video packet too short: {} bytes (need at least {VIDEO_SUBHEADER_LEN})",
                    payload.len()
                );
            }
            let flags = payload[0];
            let rotation = payload[1] & 0x03;
            let nal_data = payload[VIDEO_SUBHEADER_LEN..].to_vec();
            Packet::Video {
                seq,
                timestamp_us,
                flags,
                rotation,
                payload: nal_data,
            }
        }
        TYPE_HEARTBEAT => Packet::Heartbeat { seq, timestamp_us },
        TYPE_CONTROL => {
            if payload.is_empty() {
                bail!("Control packet missing command byte");
            }
            let cmd = payload[0];
            let data = payload[1..].to_vec();
            Packet::Control { seq, cmd, data }
        }
        t => bail!("Unknown packet type: {t:#04x}"),
    };
    Ok(pkt)
}

/// Write a framed v2 packet with CRC32 trailer.
pub fn write_packet(
    w: &mut impl Write,
    packet_type: u8,
    seq: u32,
    timestamp_us: u64,
    payload: &[u8],
) -> Result<()> {
    if payload.len() > MAX_PAYLOAD_LEN {
        bail!("Payload length {} exceeds max {MAX_PAYLOAD_LEN}", payload.len());
    }
    let mut buf = Vec::with_capacity(HEADER_LEN + payload.len() + 4);
    buf.extend_from_slice(&MAGIC);
    buf.push(VERSION);
    buf.push(packet_type);
    buf.extend_from_slice(&seq.to_le_bytes());
    buf.extend_from_slice(&timestamp_us.to_le_bytes());
    buf.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    buf.extend_from_slice(payload);

    let mut hasher = Hasher::new();
    hasher.update(&buf);
    let crc = hasher.finalize();
    buf.extend_from_slice(&crc.to_le_bytes());

    w.write_all(&buf)?;
    w.flush()?;
    Ok(())
}

/// Build and write a heartbeat echo packet back to Android for RTT measurement.
pub fn write_heartbeat_echo(w: &mut impl Write, seq: u32, timestamp_us: u64) -> Result<()> {
    write_packet(w, TYPE_HEARTBEAT, seq, timestamp_us, &[])
}

/// Send a control command packet back to Android (e.g. CTRL_REQUEST_IDR).
pub fn write_control(w: &mut impl Write, seq: u32, cmd: u8, data: &[u8]) -> Result<()> {
    let mut payload = Vec::with_capacity(1 + data.len());
    payload.push(cmd);
    payload.extend_from_slice(data);
    write_packet(w, TYPE_CONTROL, seq, 0, &payload)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn roundtrip_audio_and_heartbeat() {
        let mut wire = Vec::new();
        write_packet(&mut wire, TYPE_AUDIO, 42, 123_456, &[1, 2, 3, 4]).unwrap();
        write_heartbeat_echo(&mut wire, 7, 999_000).unwrap();

        let mut cursor = Cursor::new(wire);
        assert_eq!(
            read_packet(&mut cursor).unwrap(),
            Packet::Audio {
                seq: 42,
                payload: vec![1, 2, 3, 4],
            }
        );
        assert_eq!(
            read_packet(&mut cursor).unwrap(),
            Packet::Heartbeat {
                seq: 7,
                timestamp_us: 999_000,
            }
        );
    }

    #[test]
    fn roundtrip_large_video_packet_over_64kb() {
        let nal = vec![0xABu8; 100_000];
        let mut payload = Vec::with_capacity(VIDEO_SUBHEADER_LEN + nal.len());
        payload.push(VIDEO_FLAG_KEYFRAME | VIDEO_FLAG_CONFIG);
        payload.push(1); // 90 deg
        payload.push(0);
        payload.push(0);
        payload.extend_from_slice(&nal);

        let mut wire = Vec::new();
        write_packet(&mut wire, TYPE_VIDEO, 9, 555_555, &payload).unwrap();

        let mut cursor = Cursor::new(wire);
        assert_eq!(
            read_packet(&mut cursor).unwrap(),
            Packet::Video {
                seq: 9,
                timestamp_us: 555_555,
                flags: VIDEO_FLAG_KEYFRAME | VIDEO_FLAG_CONFIG,
                rotation: 1,
                payload: nal,
            }
        );
    }

    #[test]
    fn roundtrip_control_request_idr() {
        let mut wire = Vec::new();
        write_control(&mut wire, 1, CTRL_REQUEST_IDR, &[]).unwrap();

        let mut cursor = Cursor::new(wire);
        assert_eq!(
            read_packet(&mut cursor).unwrap(),
            Packet::Control {
                seq: 1,
                cmd: CTRL_REQUEST_IDR,
                data: vec![],
            }
        );
    }

    #[test]
    fn rejects_corrupt_crc() {
        let mut wire = Vec::new();
        write_packet(&mut wire, TYPE_AUDIO, 1, 0, &[10, 20, 30]).unwrap();
        let last = wire.len() - 1;
        wire[last] ^= 0xFF;

        let mut cursor = Cursor::new(wire);
        assert!(read_packet(&mut cursor).is_err());
    }
}
