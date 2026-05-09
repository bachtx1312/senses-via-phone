mod adb;
mod audio;
mod cli;
mod connection;
mod decoder;
mod jitter_buffer;
mod protocol;
mod tether;

use anyhow::Result;
use clap::Parser;
use cli::Cli;
use decoder::OpusDecoder;
use jitter_buffer::JitterBuffer;
use std::{
    process::Command,
    sync::{
        OnceLock,
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

// Stored once so the async-signal-safe handler can reach it without heap allocation.
static SHUTDOWN: OnceLock<Arc<AtomicBool>> = OnceLock::new();

fn main() -> Result<()> {
    let args = Cli::parse();

    let log_level = if args.verbose { "debug" } else { "info" };
    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or(log_level)).init();

    // Clean up any stale modules left by a previous crashed session.
    cleanup_pa_modules();

    // Resolve transport → (remote address, whether to run adb forward)
    let (addr, run_adb) = if let Some(ref ip) = args.wifi {
        log::info!("Transport: Wi-Fi → {ip}:{}", args.port);
        (format!("{ip}:{}", args.port), false)
    } else if args.tether {
        let ip = tether::detect_phone_ip().unwrap_or_else(|| {
            log::warn!("Could not auto-detect tether IP; falling back to 192.168.42.129");
            log::warn!("If connection fails, use: svp --wifi <phone-ip>");
            "192.168.42.129".to_string()
        });
        log::info!("Transport: USB tethering → {ip}:{}", args.port);
        log::info!("Make sure 'USB tethering' is enabled in phone Settings → Hotspot.");
        (format!("{ip}:{}", args.port), false)
    } else {
        log::info!("Transport: USB/ADB → 127.0.0.1:{}", args.port);
        (format!("127.0.0.1:{}", args.port), !args.no_adb)
    };

    if run_adb {
        match adb::forward(args.port) {
            Ok(_)  => {}
            Err(e) => {
                log::warn!("ADB forward skipped: {e}");
                log::warn!("Tip: use --wifi <phone-ip> or --tether to connect without Developer Mode.");
            }
        }
    }
    let shutdown = Arc::new(AtomicBool::new(false));

    // Store a clone in the global so the signal handler can set it.
    SHUTDOWN.set(Arc::clone(&shutdown)).ok();
    unsafe {
        libc::signal(libc::SIGINT,  handle_signal as *const () as libc::sighandler_t);
        libc::signal(libc::SIGTERM, handle_signal as *const () as libc::sighandler_t);
    }

    // Jitter buffer
    let cap_frames = ((args.jitter_ms as usize / 20) + 2).max(4);
    let jitter_buf = JitterBuffer::new(cap_frames);
    let jitter_net = jitter_buf.clone();

    // Audio backend — owns the pactl modules; Drop unloads them.
    let mut backend = audio::detect_backend();
    log::info!("Virtual microphone: '{}'", backend.device_name());

    let audio_buf    = jitter_buf.clone();
    let _audio_thread = std::thread::Builder::new()
        .name("svp-audio".into())
        .spawn(move || {
            if let Err(e) = backend.run(audio_buf) {
                log::error!("Audio backend error: {e:#}");
            }
        })?;

    // Stats
    let mut last_stats = Instant::now();
    let mut total_sent = 0u64;
    let mut lost_total = 0u64;
    let mut decoder    = OpusDecoder::new()?;

    // Network receive loop — exits when shutdown is set (read timeout ≤ 5 s).
    connection::run(&addr, Arc::clone(&shutdown), |pkt, stream| {
        use protocol::Packet;
        match pkt {
            Packet::Audio { seq, payload } => {
                let mut frames = Vec::new();
                if let Err(e) = decoder.decode(seq, &payload, &mut frames) {
                    log::debug!("Decode error (seq {seq}): {e}");
                    return;
                }
                for frame in frames {
                    jitter_net.push_frame(&frame);
                }
                total_sent += 1;
                lost_total  = decoder.lost_packets;
            }
            Packet::Heartbeat { seq, timestamp_us } => {
                if let Err(e) = protocol::write_heartbeat_echo(stream, seq, timestamp_us) {
                    log::debug!("Heartbeat echo failed: {e}");
                }
            }
            Packet::Control { .. } => {}
        }

        if last_stats.elapsed() >= Duration::from_secs(5) {
            let loss_pct = if total_sent > 0 {
                lost_total as f64 / (total_sent + lost_total) as f64 * 100.0
            } else {
                0.0
            };
            log::info!(
                "Stats — received: {total_sent}  lost: {lost_total}  loss: {loss_pct:.1}%  \
                 buffer: {} frames",
                jitter_net.len_frames()
            );
            last_stats = Instant::now();
        }
    });

    // Explicit named cleanup — covers the case where the audio thread's Drop
    // hasn't run yet (e.g. the thread is blocked in pa.write).
    cleanup_pa_modules();

    if run_adb {
        adb::remove_forward(args.port);
    }

    log::info!("Shutting down.");
    Ok(())
}

/// Signal handler: only sets an atomic flag — no heap allocation, no system calls.
/// The connection loop exits within its read timeout (≤ 5 s) after this is set.
extern "C" fn handle_signal(_: libc::c_int) {
    if let Some(s) = SHUTDOWN.get() {
        s.store(true, Ordering::Relaxed);
    }
}

/// Remove any svp virtual audio modules by scanning pactl's module list.
/// Safe to call when no modules are loaded (pactl will simply find nothing).
fn cleanup_pa_modules() {
    let Ok(out) = Command::new("pactl").args(["list", "modules", "short"]).output() else {
        return;
    };
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        let is_svp = line.contains("svp_pw_sink")
            || line.contains("svp_pw_source")
            || line.contains("svp_sink")
            || line.contains("svp_source");
        if is_svp {
            if let Some(idx) = line.split_whitespace().next() {
                let _ = Command::new("pactl").args(["unload-module", idx]).output();
                log::debug!("Unloaded stale module {idx}");
            }
        }
    }
}
