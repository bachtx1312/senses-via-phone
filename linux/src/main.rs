mod adb;
mod audio;
mod cli;
mod connection;
mod decoder;
mod jitter_buffer;
mod protocol;
mod tether;
mod video;

use anyhow::{bail, Result};
use clap::Parser;
use cli::Cli;
use decoder::OpusDecoder;
use jitter_buffer::JitterBuffer;
use std::{
    process::Command,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, OnceLock,
    },
    time::{Duration, Instant},
};
use video::{decoder::H264Decoder, v4l2::V4l2Sink, VideoQueue};

// Stored once so the async-signal-safe handler can reach it without heap allocation.
static SHUTDOWN: OnceLock<Arc<AtomicBool>> = OnceLock::new();

fn main() -> Result<()> {
    let args = Cli::parse();

    let log_level = if args.verbose { "debug" } else { "info" };
    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or(log_level)).init();

    let audio_enabled = args.audio_enabled();
    let video_enabled = args.video_enabled();

    if !audio_enabled && !video_enabled {
        bail!("Both audio and video are disabled. Remove --no-audio or pass --video.");
    }

    let extra_rot_quarters: Option<u8> = match args.rotate {
        None => None,
        Some(0) => Some(0),
        Some(90) => Some(1),
        Some(180) => Some(2),
        Some(270) => Some(3),
        Some(other) => bail!("Invalid --rotate value {other}; expected 0, 90, 180, or 270"),
    };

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
            Ok(_) => {}
            Err(e) => {
                log::warn!("ADB forward skipped: {e}");
                log::warn!("Tip: use --wifi <phone-ip> or --tether to connect without Developer Mode.");
            }
        }
    }

    let shutdown = Arc::new(AtomicBool::new(false));
    SHUTDOWN.set(Arc::clone(&shutdown)).ok();
    unsafe {
        libc::signal(libc::SIGINT, handle_signal as *const () as libc::sighandler_t);
        libc::signal(libc::SIGTERM, handle_signal as *const () as libc::sighandler_t);
    }

    // ── Audio pipeline (optional) ────────────────────────────────────────────
    let mut jitter_net: Option<JitterBuffer> = None;
    let mut opus_decoder: Option<OpusDecoder> = None;
    let mut _audio_thread = None;

    if audio_enabled {
        cleanup_pa_modules();

        let cap_frames = ((args.jitter_ms as usize / 20) + 2).max(4);
        let jitter_buf = JitterBuffer::new(cap_frames);
        jitter_net = Some(jitter_buf.clone());
        opus_decoder = Some(OpusDecoder::new()?);

        let mut backend = audio::detect_backend();
        log::info!("Virtual microphone: '{}'", backend.device_name());

        let audio_buf = jitter_buf;
        _audio_thread = Some(
            std::thread::Builder::new()
                .name("svp-audio".into())
                .spawn(move || {
                    if let Err(e) = backend.run(audio_buf) {
                        log::error!("Audio backend error: {e:#}");
                    }
                })?,
        );
    }

    // ── Video pipeline (optional) ────────────────────────────────────────────
    let mut video_queue_net: Option<VideoQueue> = None;
    let mut h264_decoder: Option<H264Decoder> = None;
    let mut video_thread = None;

    if video_enabled {
        let mut sink = V4l2Sink::open(args.video_device.as_deref())?;
        log::info!("Virtual webcam: '{}'", sink.device_path());

        let queue = VideoQueue::new();
        video_queue_net = Some(queue.clone());
        h264_decoder = Some(H264Decoder::new()?);

        let video_shutdown = Arc::clone(&shutdown);
        video_thread = Some(
            std::thread::Builder::new()
                .name("svp-video".into())
                .spawn(move || {
                    if let Err(e) = sink.run(queue, video_shutdown) {
                        log::error!("Video sink error: {e:#}");
                    }
                })?,
        );
    }

    // ── Stats ────────────────────────────────────────────────────────────────
    let mut last_stats = Instant::now();
    let mut audio_received = 0u64;
    let mut audio_lost = 0u64;

    let mut video_frames_total = 0u64;
    let mut video_frames_window = 0u64;
    let mut video_bytes_window = 0u64;
    let mut last_video_size: Option<(u32, u32)> = None;
    let mut awaiting_video_keyframe = true;
    let mut ctrl_seq = 0u32;

    // ── Network receive loop ─────────────────────────────────────────────────
    connection::run(&addr, Arc::clone(&shutdown), |event, stream| {
        use connection::ConnectionEvent;
        use protocol::Packet;

        match event {
            ConnectionEvent::Connected => {
                if let Some(dec) = opus_decoder.as_mut() {
                    dec.reset_sequence();
                }
                if let Some(vdec) = h264_decoder.as_mut() {
                    vdec.flush();
                    awaiting_video_keyframe = true;
                    ctrl_seq = ctrl_seq.wrapping_add(1);
                    if let Err(e) =
                        protocol::write_control(stream, ctrl_seq, protocol::CTRL_REQUEST_IDR, &[])
                    {
                        log::debug!("Initial IDR request failed: {e}");
                    }
                }
                return;
            }
            ConnectionEvent::Packet(pkt) => match pkt {
                Packet::Audio { seq, payload } => {
                    if let (Some(dec), Some(jbuf)) = (opus_decoder.as_mut(), jitter_net.as_ref()) {
                        let mut frames = Vec::new();
                        if let Err(e) = dec.decode(seq, &payload, &mut frames) {
                            log::debug!("Opus decode error (seq {seq}): {e}");
                            return;
                        }
                        for frame in frames {
                            jbuf.push_frame(&frame);
                        }
                        audio_received += 1;
                        audio_lost = dec.lost_packets;
                    }
                }
                Packet::Video {
                    seq,
                    flags,
                    rotation,
                    payload,
                    ..
                } => {
                    if let (Some(vdec), Some(vqueue)) =
                        (h264_decoder.as_mut(), video_queue_net.as_ref())
                    {
                        let is_keyframe = (flags & protocol::VIDEO_FLAG_KEYFRAME) != 0;
                        let is_config = (flags & protocol::VIDEO_FLAG_CONFIG) != 0;

                        if awaiting_video_keyframe {
                            if is_keyframe {
                                awaiting_video_keyframe = false;
                            } else if !is_config {
                                // Skip P-frames until an IDR keyframe arrives to avoid visual corruption.
                                return;
                            }
                        }

                        video_bytes_window += payload.len() as u64;
                        let rot = extra_rot_quarters.unwrap_or(rotation);
                        match vdec.decode(&payload, rot) {
                            Ok(Some(frame)) => {
                                last_video_size = Some((frame.width, frame.height));
                                vqueue.push_latest(frame);
                                video_frames_total += 1;
                                video_frames_window += 1;
                            }
                            Ok(None) => {}
                            Err(e) => {
                                log::debug!("H.264 decode error (seq {seq}): {e}");
                                awaiting_video_keyframe = true;
                                ctrl_seq = ctrl_seq.wrapping_add(1);
                                let _ = protocol::write_control(
                                    stream,
                                    ctrl_seq,
                                    protocol::CTRL_REQUEST_IDR,
                                    &[],
                                );
                            }
                        }
                    }
                }
                Packet::Heartbeat { seq, timestamp_us } => {
                    if let Err(e) = protocol::write_heartbeat_echo(stream, seq, timestamp_us) {
                        log::debug!("Heartbeat echo failed: {e}");
                    }
                }
                Packet::Control { .. } => {}
            },
        }

        let elapsed = last_stats.elapsed();
        if elapsed >= Duration::from_secs(5) {
            let secs = elapsed.as_secs_f64();
            let mut parts = Vec::new();

            if let Some(jbuf) = jitter_net.as_ref() {
                let loss_pct = if audio_received > 0 {
                    audio_lost as f64 / (audio_received + audio_lost) as f64 * 100.0
                } else {
                    0.0
                };
                parts.push(format!(
                    "audio: {audio_received} pkts (lost {audio_lost}, {loss_pct:.1}%, buf {} fr)",
                    jbuf.len_frames()
                ));
            }

            if let Some(vqueue) = video_queue_net.as_ref() {
                let fps = video_frames_window as f64 / secs;
                let kbps = (video_bytes_window as f64 * 8.0) / (secs * 1000.0);
                let res = match last_video_size {
                    Some((w, h)) => format!("{w}x{h}"),
                    None => "waiting".to_string(),
                };
                parts.push(format!(
                    "video: {video_frames_total} fr ({res}, {fps:.1} fps, {kbps:.0} kbps, drop {})",
                    vqueue.dropped_frames()
                ));
                video_frames_window = 0;
                video_bytes_window = 0;
            }

            if !parts.is_empty() {
                log::info!("Stats — {}", parts.join("  |  "));
            }
            last_stats = Instant::now();
        }
    });

    // Wake and join the video thread so V4L2 fd closes cleanly.
    if let Some(vq) = video_queue_net {
        vq.wake_all();
    }
    if let Some(vt) = video_thread {
        let _ = vt.join();
    }

    if audio_enabled {
        cleanup_pa_modules();
    }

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
    let Ok(out) = Command::new("pactl")
        .args(["list", "modules", "short"])
        .output()
    else {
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
