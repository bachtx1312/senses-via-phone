# Project: senses-via-phone (svp)

## Overview

Turns an Android phone into a low-latency **microphone and webcam** for Linux desktops without root. The Android app captures microphone audio (Opus-encoded) and/or camera video (hardware H.264 via Camera2 + `MediaCodec`) and streams both over a framed TCP protocol (ADB port-forward, USB tethering, or Wi-Fi). The Linux client decodes and exposes them as **"Phone Microphone"** (PipeWire / PulseAudio) and **"Phone Camera"** (`v4l2loopback`).

## Tech Stack

### Android

| Concern | Choice |
|---|---|
| Language | Kotlin |
| Min / Compile SDK | 26 (Android 8.0) / 36 |
| UI | Jetpack Compose (Material 3) |
| Audio capture | `AudioRecord` API (`VOICE_COMMUNICATION`, 16/24/48 kHz mono) |
| Opus encoding | `libopus` via NDK/JNI — source at `app/src/main/cpp/opus/` (git submodule) |
| Camera capture | Camera2 API (`TEMPLATE_RECORD` → `MediaCodec` input `Surface`, zero-copy) |
| Video encoding | `MediaCodec` hardware H.264 (`video/avc`, low-latency, 0 B-frames) |
| Transport | TCP server socket on port `12345` with priority outbound queue |
| Background | Foreground Service (`microphone|camera`) + partial `WakeLock` |
| Build | Gradle 8.14.3 (Kotlin DSL, AGP 8.11.0) + CMake 3.22.1 |

### Linux

| Concern | Choice |
|---|---|
| Language | Rust (stable, edition 2021) + minimal C FFI shims (`build.rs`) |
| CLI | `clap` v4 |
| TCP client | `std::net::TcpStream` (blocking, auto-reconnect) |
| Opus decode | `opus` crate (wraps `libopus` via pkg-config) |
| H.264 decode & color/rotation | FFmpeg `libavcodec` + `libavutil` + `libswscale` via `csrc/h264_decoder.c` |
| CRC | `crc32fast` |
| Audio jitter buffer | `ringbuf` v0.4 (ring buffer) |
| Virtual microphone | `pactl` + `libpulse-simple-binding` v2 (PipeWire-pulse & PulseAudio) |
| Virtual webcam | `v4l2loopback` (`V4L2_PIX_FMT_YUYV`) via `csrc/v4l2_output.c` |
| ADB / Tether helpers | `std::process::Command` + Linux sysfs |

---

## Wire Protocol (v2)

Every message on the TCP stream is a framed packet (all multi-byte integers little-endian):

```
 0       1       2       3       4       5       6       7
┌───────────────┬───────┬───────┬───────────────────────────────┐
│  Magic "SV"   │  Ver  │  Type │          Sequence (u32 LE)    │
├───────────────┴───────┴───────┴───────────────────────────────┤
│               Timestamp (u64 LE, µs since stream start)       │
├───────────────────────────────┬───────────────────────────────┤
│     Payload Length (u32 LE)   │       Payload (N bytes)  ...  │
├───────────────────────────────┴───────────────────────────────┤
│                    CRC32 (u32 LE, covers header+payload)      │
└───────────────────────────────────────────────────────────────┘
```

- **Magic**: `0x53 0x56` (`"SV"`)
- **Version**: `0x02`
- **Type**:
  - `0x01` **Audio** — single 20 ms Opus frame (dedicated `audioSeq` counter)
  - `0x02` **Control** — byte 0 = command ID (`0x01` = `CTRL_REQUEST_IDR`, Linux → Android)
  - `0x03` **Heartbeat** — empty payload, sent every 500 ms; Linux echoes it back for RTT (dedicated `heartbeatSeq` counter)
  - `0x04` **Video** — 4-byte video subheader `[flags, rotation_quarters, 0, 0]` + Annex-B H.264 NAL units (dedicated `videoSeq` counter)
    - `flags`: bit 0 = `KEYFRAME` (IDR), bit 1 = `CONFIG` (SPS/PPS)
    - `rotation_quarters`: `0..=3` clockwise 90° rotation steps
- **Header size**: 20 bytes · **CRC trailer**: 4 bytes · **Max payload**: 4 MiB

---

## Data Flow

```
Android
  AudioRecord (PCM 16-bit mono) → OpusEncoder (20 ms, JNI/libopus) ──┐
                                                                     ├→ StreamServer (priority queue) → TCP :12345
  Camera2 → MediaCodec H.264 Surface (Annex-B + SPS/PPS on IDR)   ───┘

  ADB forward / USB tether / Wi-Fi

Linux
  TcpStream → ProtocolParser (v2 header + CRC32)
    ├→ Audio: OpusDecoder (PLC on seq gap) → JitterBuffer → libpulse-simple → "Phone Microphone"
    ├→ Video: H264Decoder (libavcodec + I420 rotate + swscale YUYV) → VideoQueue (latest frame) → v4l2loopback ("Phone Camera")
    └→ Heartbeat echo (RTT) & Control (CTRL_REQUEST_IDR on connect / decode error)
```

---

## Project Structure

```
senses-via-phone/
├── spec.md
├── README.md
├── android/
│   └── app/src/main/
│       ├── AndroidManifest.xml
│       ├── cpp/
│       │   ├── CMakeLists.txt
│       │   ├── opus_jni.cpp
│       │   └── opus/                  ← git submodule (xiph/opus)
│       └── kotlin/com/svp/
│           ├── MainActivity.kt
│           ├── audio/
│           │   ├── AudioCapture.kt
│           │   └── OpusEncoder.kt
│           ├── video/
│           │   └── VideoCapture.kt    ← Camera2 + MediaCodec H.264 encoder
│           ├── data/
│           │   └── UserPreferences.kt
│           ├── network/
│           │   ├── PacketFramer.kt    ← Protocol v2 framing + CRC32
│           │   └── StreamServer.kt    ← Priority sender + heartbeat/control loop
│           ├── service/
│           │   └── MicStreamService.kt ← Foreground service (mic | camera)
│           └── ui/
│               ├── MainScreen.kt
│               ├── MainViewModel.kt
│               ├── SettingsScreen.kt
│               └── theme/Theme.kt
└── linux/
    ├── Cargo.toml
    ├── build.rs                       ← Compiles C shims & links libavcodec/libavutil/libswscale
    ├── csrc/
    │   ├── h264_decoder.c             ← FFmpeg H.264 decode, I420 rotation, YUYV422 conversion
    │   └── v4l2_output.c              ← v4l2loopback discovery & VIDIOC_S_FMT/write
    └── src/
        ├── main.rs
        ├── cli.rs
        ├── adb.rs
        ├── tether.rs
        ├── connection.rs
        ├── protocol.rs
        ├── decoder.rs
        ├── jitter_buffer.rs
        ├── audio/
        │   ├── mod.rs
        │   ├── pipewire.rs
        │   └── pulseaudio.rs
        └── video/
            ├── mod.rs                 ← VideoFrame + latest-frame VideoQueue
            ├── decoder.rs             ← Safe Rust wrapper around h264_decoder.c
            └── v4l2.rs                ← Safe Rust wrapper around v4l2_output.c
```

---

## Key Design Decisions

- **Single TCP port with priority scheduling**: Keeps setup simple (one `adb forward` / firewall port) while using a dedicated sender thread with priority `Control/Heartbeat > Audio > Video`. Under congestion, non-keyframe video frames are dropped and an IDR is requested so audio is never stalled and video latency stays bounded.
- **Hardware zero-copy H.264 on Android**: Camera2 writes directly to `MediaCodec.createInputSurface()`, avoiding CPU YUV conversion and minimizing battery/thermal load.
- **FFmpeg (`libavcodec`) on Linux**: Decodes all H.264 profiles emitted by Android hardware encoders (Baseline, Main, High) with `AV_CODEC_FLAG_LOW_DELAY` and `thread_count = 1` for 0-frame decode buffering.
- **V4L2 loopback (`YUYV`)**: Universally supported by OBS, Discord, Zoom, Chrome, and Firefox when loaded with `exclusive_caps=1`.
- **Self-healing video stream**: Linux requests an immediate IDR (`CTRL_REQUEST_IDR`) on connect/reconnect and after any decode error, while skipping P-frames until an IDR arrives so no corrupted frames are displayed.
