# Project: senses-via-phone (svp)

## Overview

A WO Mic equivalent that turns an Android phone into a low-latency USB microphone for Linux desktops. The Android app captures audio and streams Opus-encoded frames over a TCP socket (via ADB port forwarding). The Linux client receives, decodes, and exposes the audio as a virtual microphone device through PipeWire or PulseAudio.

## Tech Stack

### Android

| Concern | Choice |
|---|---|
| Language | Kotlin |
| Min SDK | 26 (Android 8.0) |
| UI | Jetpack Compose |
| Audio capture | `AudioRecord` API |
| Opus encoding | `libopus` via NDK/JNI — source at `app/src/main/cpp/opus/` (git submodule) |
| Transport | TCP server socket on port 12345 |
| Background | Foreground Service |
| Build | Gradle (Kotlin DSL) + CMake 3.22.1 |

### Linux

| Concern | Choice |
|---|---|
| Language | Rust (stable) |
| CLI | `clap` v4 |
| TCP client | `std::net::TcpStream` (blocking, dedicated thread) |
| Opus decode | `opus` crate (wraps `libopus` via pkg-config) |
| CRC | `crc32fast` |
| Jitter buffer | `ringbuf` v0.4 (lock-free ring buffer) |
| Virtual device | `pactl` shell-out (works on both PipeWire-pulse and native PulseAudio) |
| Audio write | `libpulse-simple-binding` v2 |
| ADB helper | `std::process::Command` |

> **PipeWire note**: the native `pipewire` Rust crate (0.9.x) has unstable APIs that lag system releases.
> Both backends use PipeWire's built-in PulseAudio compatibility layer (`pipewire-pulse`) via `pactl` and
> `libpulse-simple`. This is transparent to applications — they see "Phone Microphone" regardless.

---

## Wire Protocol

Every message on the TCP stream is a framed packet:

```
 0       1       2       3       4       5       6       7
┌───────────────┬───────┬───────┬───────────────────────────────┐
│  Magic "SV"   │  Ver  │  Type │          Sequence (u32 LE)    │
├───────────────┴───────┴───────┴───────────────────────────────┤
│               Timestamp (u64 LE, µs since stream start)       │
│                                                               │
├───────────────────────────────┬───────────────────────────────┤
│       Payload Length (u16 LE) │       Payload (N bytes)  ...  │
├───────────────────────────────┴───────────────────────────────┤
│                    CRC32 (u32 LE, covers header+payload)      │
└───────────────────────────────────────────────────────────────┘
```

- **Magic**: `0x53 0x56` ("SV")
- **Version**: `0x01`
- **Type**: `0x01` Audio · `0x02` Control · `0x03` Heartbeat
- **Header size**: 18 bytes; **CRC trailer**: 4 bytes; **min packet**: 22 bytes

**Audio payload**: Single Opus frame (20 ms, 48 kHz, mono, VOIP application mode).  
Raw PCM per frame: 960 samples × 2 bytes = 1920 bytes → compressed ~40–150 bytes.

**Heartbeat**: Sent every 500 ms with empty payload. Linux echoes it back for RTT measurement.  
**Control**: Reserved for future use (sample rate negotiation, codec change).

---

## Data Flow

```
Android
  AudioRecord (PCM 16-bit mono 48 kHz)
    → OpusEncoder (20 ms frames, JNI/libopus)
    → PacketFramer (magic + seq + timestamp + CRC32)
    → TCP ServerSocket :12345

  adb forward tcp:12345 tcp:12345  ← run automatically by Linux client

Linux
  TcpStream → 127.0.0.1:12345
    → ProtocolParser (magic, version, CRC32)
    → OpusDecoder (PLC on seq gap)
    → JitterBuffer (lock-free ring, ~60 ms depth)
    → libpulse-simple → pactl null-sink
      → "Phone Microphone" source (visible to Discord, OBS, Zoom, etc.)
```

---

## Project Structure

```
senses-via-phone/
├── spec.md
├── README.md
├── android/
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradle/
│   │   ├── libs.versions.toml
│   │   └── wrapper/gradle-wrapper.properties
│   └── app/
│       ├── build.gradle.kts
│       ├── proguard-rules.pro
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── cpp/
│           │   ├── CMakeLists.txt
│           │   ├── opus_jni.cpp
│           │   └── opus/              ← git submodule (xiph/opus)
│           └── kotlin/com/svp/
│               ├── MainActivity.kt
│               ├── data/
│               │   └── UserPreferences.kt
│               ├── service/
│               │   └── MicStreamService.kt
│               ├── audio/
│               │   ├── AudioCapture.kt
│               │   └── OpusEncoder.kt
│               ├── network/
│               │   ├── PacketFramer.kt
│               │   └── StreamServer.kt
│               └── ui/
│                   ├── MainScreen.kt
│                   ├── MainViewModel.kt
│                   ├── SettingsScreen.kt
│                   └── theme/Theme.kt
└── linux/
    ├── Cargo.toml
    └── src/
        ├── main.rs
        ├── cli.rs
        ├── adb.rs
        ├── connection.rs
        ├── protocol.rs
        ├── decoder.rs
        ├── jitter_buffer.rs
        └── audio/
            ├── mod.rs          ← AudioSink trait + backend auto-detect
            ├── pipewire.rs     ← pactl + libpulse-simple (via pipewire-pulse)
            └── pulseaudio.rs   ← pactl + libpulse-simple (native PA)
```

---

## Key Design Decisions

- **Android is the TCP server.** Linux connects to it via ADB forward. This matches ADB's forwarding direction (`local → remote`) and requires no NAT traversal.
- **Opus VOIP mode** at 20 ms frames. Balances latency, compression efficiency, and PLC quality.
- **Jitter buffer**: 60 ms target depth (3 frames), configurable via `--jitter-ms`. On overflow the oldest frame is dropped.
- **Packet loss detection**: gap in `seq` triggers Opus PLC (forward error correction) rather than silence insertion.
- **CRC32 failure**: packet is silently dropped; decoder produces a PLC concealment frame.
- **PipeWire via PulseAudio compat**: both backends use `pactl` + `libpulse-simple`. PipeWire ships `pipewire-pulse` so `pactl` works identically. Native PipeWire stream API is a future enhancement once the Rust bindings stabilise.
- **Backend auto-detect**: probe `$XDG_RUNTIME_DIR/pipewire-0` socket. If present → PipeWire path; else → PulseAudio path. Both paths produce the same result.

---

## Implementation Checklist

### Android

- [x] **Task 1** — Android project skeleton: Gradle KTS, Jetpack Compose, `minSdk 26`, CMake wired for NDK
- [x] **Task 2** — `AndroidManifest.xml`: `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`; service declaration
- [x] **Task 3** — `AudioCapture`: `AudioRecord` PCM 16-bit mono 48 kHz; blocking frame loop emitting 960-sample (1920-byte) chunks
- [x] **Task 4** — `OpusEncoder`: JNI wrapper (`opus_jni.cpp` + `CMakeLists.txt`), VOIP mode, 20 ms frames; libopus built from source as git submodule
- [x] **Task 5** — `PacketFramer`: builds framed packets per protocol spec with CRC32
- [x] **Task 6** — `StreamServer`: TCP `ServerSocket` :12345, one-client model, synchronized frame writes, heartbeat thread every 500 ms
- [x] **Task 7** — `MicStreamService`: foreground service wiring AudioCapture → OpusEncoder → StreamServer on daemon threads; notification with Stop action
- [x] **Task 8** — Auto-reconnect: on client disconnect `ServerSocket` loops back to `accept()` without restarting capture
- [x] **Task 9** — `MainScreen`: connection state chip, packets-sent counter, RTT display, Start/Stop FAB, Settings navigation
- [x] **Task 10** — `SettingsScreen` + `UserPreferences`: sample rate (16/44.1/48 kHz), noise suppression, AGC, echo cancellation toggles; persisted via DataStore
- [x] **Task 11** — Stats: `MicStreamService` companion `StateFlow`s for service state and `ServerStats`; RTT measured by echoing heartbeat packets

### Linux

- [x] **Task 12** — `Cargo.toml`: `clap`, `opus`, `crc32fast`, `ringbuf`, `libpulse-binding`, `libpulse-simple-binding`, `anyhow`, `log`, `env_logger`, `libc`
- [x] **Task 13** — `cli.rs`: `--usb`, `--port` (default 12345), `--jitter-ms` (default 60), `--no-adb`, `--verbose`
- [x] **Task 14** — `adb.rs`: `adb forward tcp:{port} tcp:{port}`; `remove_forward` on exit; graceful skip if adb not found
- [x] **Task 15** — `connection.rs`: blocking TCP connect with 1 s retry loop; hands `TcpStream` to packet callback
- [x] **Task 16** — `protocol.rs`: reads fixed 18-byte header + variable payload + 4-byte CRC32; returns typed `Packet` enum; writes heartbeat echo
- [x] **Task 17** — `decoder.rs`: `opus::Decoder` (48 kHz mono); detects seq gaps and inserts PLC frames; tracks `lost_packets` counter
- [x] **Task 18** — `jitter_buffer.rs`: `ringbuf::HeapRb` split into `Arc<Mutex<Producer>>` / `Arc<Mutex<Consumer>>`; `push_frame` drops oldest on overflow; `pull` fills silence on underrun
- [x] **Task 19** — `audio/mod.rs`: `AudioSink` trait (`device_name`, `run`); `detect_backend` probes PipeWire socket
- [x] **Task 20** — `audio/pipewire.rs`: `pactl module-null-sink` + `module-remap-source` via `pipewire-pulse`; writes f32 PCM via `libpulse-simple`; cleans up modules on drop *(originally planned as native PipeWire stream — changed due to unstable 0.9.x Rust API)*
- [x] **Task 21** — `audio/pulseaudio.rs`: same pactl + libpulse-simple approach for native PulseAudio
- [x] **Task 22** — `main.rs`: auto-detects backend; spawns audio thread; network loop decodes packets → jitter buffer; prints stats every 5 s; echoes heartbeats for RTT
