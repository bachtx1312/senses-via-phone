pub mod pipewire;
pub mod pulseaudio;

use anyhow::Result;
use crate::jitter_buffer::JitterBuffer;

pub trait AudioSink: Send {
    fn device_name(&self) -> &str;
    fn run(&mut self, buf: JitterBuffer) -> Result<()>;
}

pub fn detect_backend() -> Box<dyn AudioSink> {
    if is_pipewire_running() {
        log::info!("Detected PipeWire — using PipeWire backend (via pipewire-pulse)");
        Box::new(pipewire::PipeWireSink::new())
    } else {
        log::info!("PipeWire not found — using PulseAudio backend");
        Box::new(pulseaudio::PulseAudioSink::new())
    }
}

fn is_pipewire_running() -> bool {
    let runtime = std::env::var("XDG_RUNTIME_DIR")
        .unwrap_or_else(|_| format!("/run/user/{}", unsafe { libc::getuid() }));
    std::path::Path::new(&runtime).join("pipewire-0").exists()
}
