use clap::Parser;

#[derive(Parser, Debug, Clone)]
#[command(name = "svp", about = "Stream phone microphone to Linux over USB (ADB)")]
pub struct Cli {
    /// Stream audio (the only mode in v1; reserved for future video support)
    #[arg(long, default_value_t = true)]
    pub audio: bool,

    // ── Transport (pick one) ─────────────────────────────────────────────────

    /// USB via ADB port-forward (requires Developer Mode on phone) [default]
    #[arg(long, conflicts_with_all = ["wifi", "tether"])]
    pub usb: bool,

    /// Wi-Fi: connect directly to the phone's IP shown in the SVP app
    /// Example: svp --wifi 192.168.1.42
    #[arg(long, value_name = "PHONE_IP", conflicts_with_all = ["usb", "tether"])]
    pub wifi: Option<String>,

    /// USB tethering: enable "USB tethering" in phone Settings → Hotspot.
    /// No Developer Mode required. Connects to Android's fixed tether IP
    /// (192.168.42.129) automatically.
    #[arg(long, conflicts_with_all = ["usb", "wifi"])]
    pub tether: bool,

    // ── Common ───────────────────────────────────────────────────────────────

    /// TCP port the SVP Android app listens on
    #[arg(long, default_value_t = 12_345)]
    pub port: u16,

    /// Target jitter buffer depth in milliseconds
    #[arg(long, default_value_t = 60)]
    pub jitter_ms: u32,

    /// Skip running `adb forward` automatically (USB mode only)
    #[arg(long, default_value_t = false)]
    pub no_adb: bool,

    /// Verbose logging
    #[arg(short, long, default_value_t = false)]
    pub verbose: bool,
}
