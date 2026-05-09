use clap::Parser;

#[derive(Parser, Debug, Clone)]
#[command(name = "svp", about = "Stream phone microphone to Linux over USB (ADB)")]
pub struct Cli {
    /// Stream audio (the only mode in v1; reserved for future video support)
    #[arg(long, default_value_t = true)]
    pub audio: bool,

    /// Use USB/ADB transport (default)
    #[arg(long, default_value_t = true)]
    pub usb: bool,

    /// TCP port to forward / connect to
    #[arg(long, default_value_t = 12_345)]
    pub port: u16,

    /// Target jitter buffer depth in milliseconds
    #[arg(long, default_value_t = 60)]
    pub jitter_ms: u32,

    /// Skip running `adb forward` automatically
    #[arg(long, default_value_t = false)]
    pub no_adb: bool,

    /// Verbose logging (set RUST_LOG=debug for full output)
    #[arg(short, long, default_value_t = false)]
    pub verbose: bool,
}
