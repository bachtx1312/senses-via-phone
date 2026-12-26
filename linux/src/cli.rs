use clap::Parser;

#[derive(Parser, Debug, Clone)]
#[command(
    name = "svp",
    about = "Stream Android phone microphone and camera to Linux"
)]
pub struct Cli {
    // ── Streams ──────────────────────────────────────────────────────────────

    /// Disable audio (microphone) streaming
    #[arg(long, default_value_t = false)]
    pub no_audio: bool,

    /// Enable camera video streaming to a v4l2loopback virtual webcam
    #[arg(long, default_value_t = false)]
    pub video: bool,

    /// Explicit v4l2loopback device path (e.g. /dev/video10). Implies --video.
    #[arg(long, value_name = "PATH")]
    pub video_device: Option<String>,

    /// Extra clockwise rotation override in degrees (0, 90, 180, 270) applied on Linux
    #[arg(long, value_name = "DEG")]
    pub rotate: Option<u16>,

    // ── Transport (pick one) ─────────────────────────────────────────────────

    /// USB via ADB port-forward (requires Developer Mode on phone) [default]
    #[arg(long, conflicts_with_all = ["wifi", "tether"])]
    pub usb: bool,

    /// Wi-Fi: connect directly to the phone's IP shown in the SVP app
    /// Example: svp --wifi 192.168.1.42
    #[arg(long, value_name = "PHONE_IP", conflicts_with_all = ["usb", "tether"])]
    pub wifi: Option<String>,

    /// USB tethering: enable "USB tethering" in phone Settings → Hotspot.
    /// No Developer Mode required.
    #[arg(long, conflicts_with_all = ["usb", "wifi"])]
    pub tether: bool,

    // ── Common ───────────────────────────────────────────────────────────────

    /// TCP port the SVP Android app listens on
    #[arg(long, default_value_t = 12_345)]
    pub port: u16,

    /// Target audio jitter buffer depth in milliseconds
    #[arg(long, default_value_t = 60)]
    pub jitter_ms: u32,

    /// Skip running `adb forward` automatically (USB mode only)
    #[arg(long, default_value_t = false)]
    pub no_adb: bool,

    /// Verbose logging
    #[arg(short, long, default_value_t = false)]
    pub verbose: bool,
}

impl Cli {
    pub fn audio_enabled(&self) -> bool {
        !self.no_audio
    }

    pub fn video_enabled(&self) -> bool {
        self.video || self.video_device.is_some()
    }
}
