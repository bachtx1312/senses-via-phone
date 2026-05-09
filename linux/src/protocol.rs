use anyhow::{bail, Result};
use crc32fast::Hasher;
use std::io::Read;

pub const MAGIC: [u8; 2] = [0x53, 0x56]; // "SV"
pub const VERSION: u8 = 0x01;

pub const TYPE_AUDIO:     u8 = 0x01;
pub const TYPE_CONTROL:   u8 = 0x02;
pub const TYPE_HEARTBEAT: u8 = 0x03;

#[derive(Debug)]
pub enum Packet {
    Audio     { seq: u32, payload: Vec<u8> },
    Heartbeat { seq: u32, timestamp_us: u64 },
    Control   { _seq: u32 },
}

/// Read one complete packet from `r`, validate magic, version, and CRC32.
pub fn read_packet(r: &mut impl Read) -> Result<Packet> {
    // --- Fixed header (18 bytes) ---
    let mut hdr = [0u8; 18];
    r.read_exact(&mut hdr)?;

    if hdr[0] != MAGIC[0] || hdr[1] != MAGIC[1] {
        bail!("Bad magic: {:02x} {:02x}", hdr[0], hdr[1]);
    }
    if hdr[2] != VERSION {
        bail!("Unsupported version: {}", hdr[2]);
    }

    let packet_type  = hdr[3];
    let seq          = u32::from_le_bytes(hdr[4..8].try_into().unwrap());
    let timestamp_us = u64::from_le_bytes(hdr[8..16].try_into().unwrap());
    let payload_len  = u16::from_le_bytes(hdr[16..18].try_into().unwrap()) as usize;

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
        TYPE_AUDIO     => Packet::Audio     { seq, payload },
        TYPE_HEARTBEAT => Packet::Heartbeat { seq, timestamp_us },
        TYPE_CONTROL   => Packet::Control   { _seq: seq },
        t              => bail!("Unknown packet type: {t:#04x}"),
    };
    Ok(pkt)
}

/// Build and write a heartbeat echo packet back to Android for RTT measurement.
pub fn write_heartbeat_echo(w: &mut impl std::io::Write, seq: u32, timestamp_us: u64) -> Result<()> {
    let mut buf = Vec::with_capacity(22);
    buf.extend_from_slice(&MAGIC);
    buf.push(VERSION);
    buf.push(TYPE_HEARTBEAT);
    buf.extend_from_slice(&seq.to_le_bytes());
    buf.extend_from_slice(&timestamp_us.to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes()); // payload_len = 0

    let mut hasher = Hasher::new();
    hasher.update(&buf);
    let crc = hasher.finalize();
    buf.extend_from_slice(&crc.to_le_bytes());

    w.write_all(&buf)?;
    Ok(())
}
