/// PipeWire backend — uses PipeWire's built-in PulseAudio compatibility layer
/// (pipewire-pulse) so we can drive it with pactl and libpulse-simple without
/// depending on the unstable pipewire Rust crate.
///
/// A future version can swap this for a native PipeWire stream once the Rust
/// bindings stabilise.
use super::AudioSink;
use crate::jitter_buffer::JitterBuffer;
use anyhow::{Context, Result};
use libpulse_binding as pa;
use libpulse_simple_binding::Simple;
use pa::sample::{Format, Spec};
use pa::stream::Direction;
use std::process::Command;

const DEVICE_NAME: &str = "Phone Microphone";
const SINK_NAME: &str   = "svp_pw_sink";
const SOURCE_NAME: &str = "svp_pw_source";

pub struct PipeWireSink {
    null_sink_idx: Option<u32>,
    remap_src_idx: Option<u32>,
}

impl PipeWireSink {
    pub fn new() -> Self {
        Self { null_sink_idx: None, remap_src_idx: None }
    }

    fn load_module(module: &str, args: &str) -> Result<u32> {
        let out = Command::new("pactl")
            .args(["load-module", module, args])
            .output()
            .context("Failed to run pactl — is pipewire-pulse running?")?;
        if !out.status.success() {
            anyhow::bail!(
                "pactl load-module {} failed: {}",
                module,
                String::from_utf8_lossy(&out.stderr)
            );
        }
        let idx: u32 = String::from_utf8_lossy(&out.stdout)
            .trim()
            .parse()
            .context("pactl did not return a module index")?;
        Ok(idx)
    }

    fn unload_module(idx: u32) {
        let _ = Command::new("pactl")
            .args(["unload-module", &idx.to_string()])
            .output();
    }
}

impl Drop for PipeWireSink {
    fn drop(&mut self) {
        if let Some(idx) = self.remap_src_idx.take() { Self::unload_module(idx); }
        if let Some(idx) = self.null_sink_idx.take() { Self::unload_module(idx); }
    }
}

impl AudioSink for PipeWireSink {
    fn device_name(&self) -> &str { DEVICE_NAME }

    fn run(&mut self, buf: JitterBuffer) -> Result<()> {
        self.null_sink_idx = Some(Self::load_module(
            "module-null-sink",
            &format!("sink_name={SINK_NAME} sink_properties=device.description=\"{DEVICE_NAME}\""),
        )?);
        self.remap_src_idx = Some(Self::load_module(
            "module-remap-source",
            &format!(
                "source_name={SOURCE_NAME} master={SINK_NAME}.monitor \
                 source_properties=device.description=\"{DEVICE_NAME}\""
            ),
        )?);

        log::info!("PipeWire (pulse-compat) source '{DEVICE_NAME}' ready");

        let spec = Spec { format: Format::F32le, rate: crate::decoder::SAMPLE_RATE, channels: 1 };
        let pa = Simple::new(None, "svp", Direction::Playback, Some(SINK_NAME), "phone-mic", &spec, None, None)
            .context("libpulse-simple open failed")?;

        let mut frame = vec![0f32; crate::decoder::FRAME_SAMPLES];
        loop {
            buf.pull(&mut frame);
            let bytes = unsafe {
                std::slice::from_raw_parts(frame.as_ptr() as *const u8, frame.len() * 4)
            };
            pa.write(bytes).context("libpulse write failed")?;
        }
    }
}
