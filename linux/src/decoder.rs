use anyhow::{Context, Result};
use opus::{Channels, Decoder};

pub const SAMPLE_RATE: u32 = 48_000;
pub const FRAME_SAMPLES: usize = 960; // 20 ms at 48 kHz

pub struct OpusDecoder {
    inner: Decoder,
    last_seq: Option<u32>,
    pub lost_packets: u64,
}

impl OpusDecoder {
    pub fn new() -> Result<Self> {
        let inner = Decoder::new(SAMPLE_RATE, Channels::Mono)
            .context("Failed to create Opus decoder")?;
        Ok(Self { inner, last_seq: None, lost_packets: 0 })
    }

    /// Reset sequence tracking when a new TCP session begins so reconnection
    /// does not trigger spurious PLC frames.
    pub fn reset_sequence(&mut self) {
        self.last_seq = None;
    }

    /// Decode one Opus packet into `out_pcm` (f32 mono, FRAME_SAMPLES long).
    /// If a gap in sequence numbers is detected, inserts PLC frames first.
    pub fn decode(&mut self, seq: u32, opus_data: &[u8], out_pcm: &mut Vec<Vec<f32>>) -> Result<()> {
        // Detect and conceal lost packets
        if let Some(last) = self.last_seq {
            let gap = seq.wrapping_sub(last).wrapping_sub(1);
            if gap > 0 && gap < 64 {
                self.lost_packets += gap as u64;
                for _ in 0..gap {
                    out_pcm.push(self.plc_frame()?);
                }
            }
        }
        self.last_seq = Some(seq);

        let mut buf = vec![0f32; FRAME_SAMPLES];
        self.inner
            .decode_float(opus_data, &mut buf, false)
            .context("opus decode_float failed")?;
        out_pcm.push(buf);
        Ok(())
    }

    fn plc_frame(&mut self) -> Result<Vec<f32>> {
        // Pass None to trigger PLC (forward error correction)
        let mut buf = vec![0f32; FRAME_SAMPLES];
        self.inner
            .decode_float(&[], &mut buf, true)
            .context("opus PLC failed")?;
        Ok(buf)
    }
}
