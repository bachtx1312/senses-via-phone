# senses-via-phone (svp)

Turn your Android phone into a low-latency **microphone and webcam** for Linux — no root required.

- **Microphone**: Captured on the phone, Opus-encoded, and exposed on Linux as **"Phone Microphone"** (PipeWire / PulseAudio).
- **Camera**: Captured via Camera2 directly into hardware H.264 (`MediaCodec`), decoded via FFmpeg (`libavcodec`/`libswscale`), and exposed on Linux as **"Phone Camera"** via `v4l2loopback` — works in OBS, Discord, Zoom, Chrome, Firefox, and any V4L2 app.

---

## Transport options

Three ways to connect — choose based on what's convenient:

| Mode | Command | Requires |
|---|---|---|
| **USB tethering** | `svp --tether` | Enable "USB tethering" in phone Settings |
| **Wi-Fi** | `svp --wifi <phone-ip>` | Phone and PC on the same network |
| **USB / ADB** | `svp --usb` | Developer Mode + USB Debugging enabled |

Add `--video` to stream the camera alongside audio (or `--no-audio --video` for camera only).

**USB tethering** is the easiest no-developer-mode option — just plug in the cable and toggle one setting.

---

## How it works

```
Phone mic    → Opus encode (JNI)       ┐
                                       ├→ TCP :12345 (Protocol v2)
Phone camera → H.264 encode (Surface)  ┘        ↕  (ADB forward | Wi-Fi | USB tether)
                                         Linux client
                                           ├→ libpulse  → "Phone Microphone"
                                           └→ libavcodec + v4l2loopback → "Phone Camera"
```

The Android app acts as a TCP server on port `12345`. The Linux client connects to it using whichever transport you choose.

---

## Requirements

### Phone
- Android 8.0+ (API 26)
- USB cable (for USB / tethering modes)

### Linux
- PipeWire (with `pipewire-pulse`) **or** PulseAudio (for microphone)
- `v4l2loopback` kernel module (for webcam / `--video` mode)
- `adb` — only needed for `--usb` mode
- Rust toolchain (stable) + C compiler (`gcc` / `clang`)
- System libraries: `libopus`, `libpulse`, FFmpeg (`libavcodec`, `libavutil`, `libswscale`), `pkg-config`

### Build tools (Android)
- Android Studio **or** command-line Gradle
- Android NDK (for JNI Opus build)
- CMake 3.22.1+

---

## Installation

### 1. Clone the repository

```bash
git clone --recurse-submodules <repo-url>
cd senses-via-phone
```

The `--recurse-submodules` flag pulls in the libopus source (`android/app/src/main/cpp/opus/`).

If you already cloned without it:
```bash
git submodule update --init
```

---

### 2. Build the Linux client

Install system dependencies:

```bash
# Arch / CachyOS / Manjaro
sudo pacman -S rust opus libpulse pipewire-pulse ffmpeg v4l2loopback-dkms android-tools pkg-config

# Ubuntu / Debian
sudo apt install cargo libopus-dev libpulse-dev libavcodec-dev libavutil-dev libswscale-dev v4l2loopback-dkms pipewire pipewire-pulse adb pkg-config
```

> `android-tools` / `adb` is only required for `--usb` mode. `v4l2loopback-dkms` is only required for `--video` mode.

Build:

```bash
cd linux
cargo build --release
# Binary: linux/target/release/svp
```

---

### 3. Build the Android APK

#### Option A — Android Studio

1. Open `android/` as a project in Android Studio.
2. Let Gradle sync finish.
3. **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install: `adb install app/build/outputs/apk/debug/app-debug.apk`

#### Option B — Command line

```bash
cd android
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

> **NDK**: Gradle downloads the NDK automatically. To set it manually: `export ANDROID_NDK_HOME=/path/to/ndk`.

---

## Running

### Step 1 — Load the virtual webcam module on Linux (for `--video`)

If you plan to stream the phone camera, load `v4l2loopback` once per boot:

```bash
sudo modprobe v4l2loopback devices=1 video_nr=10 card_label="Phone Camera" exclusive_caps=1
```

> `exclusive_caps=1` is required so browsers (Chrome/Firefox), Discord, and Zoom recognize the virtual device as a webcam.

### Step 2 — Start the app on your phone

1. Open **SVP** on your phone.
2. Select **Microphone**, **Camera**, or both.
3. Tap **Start** and grant the requested permissions.
4. The app shows connection hints for all three transport modes, including the phone's Wi-Fi IP.

### Step 3 — Connect on Linux

#### USB tethering (no Developer Mode required)
```bash
svp --tether              # Microphone only
svp --tether --video      # Microphone + Camera
svp --tether --no-audio --video  # Camera only
```

#### Wi-Fi (no Developer Mode required)
```bash
svp --wifi 192.168.1.42 --video
```

#### USB / ADB (requires Developer Mode)
```bash
svp --usb --video
```

`--usb` runs `adb forward tcp:12345 tcp:12345` automatically.

### Step 4 — Select your devices

- Microphone: select **Phone Microphone** in Discord, OBS, Zoom, etc.
- Webcam: select **Phone Camera** in OBS, Discord, Zoom, or browser settings.

---

## CLI reference

```
svp [OPTIONS]

Streams:
      --no-audio               Disable audio (microphone) streaming
      --video                  Enable camera video streaming to a v4l2loopback virtual webcam
      --video-device <PATH>    Explicit v4l2loopback device path (e.g. /dev/video10). Implies --video
      --rotate <DEG>           Extra clockwise rotation override in degrees (0, 90, 180, 270) applied on Linux

Transport (pick one):
      --usb                    USB via ADB port-forward (requires Developer Mode) [default]
      --wifi <PHONE_IP>        Connect directly to phone's IP (same Wi-Fi network)
      --tether                 USB tethering — no Developer Mode required

Options:
      --port <PORT>            TCP port the SVP app listens on [default: 12345]
      --jitter-ms <MS>         Target audio jitter buffer depth in milliseconds [default: 60]
      --no-adb                 Skip `adb forward` (USB mode only)
  -v, --verbose                Enable verbose logging
  -h, --help                   Print help
```

---

## Android app settings

Open **Settings** (gear icon) in the app:

### Audio
| Setting | Default | Notes |
|---|---|---|
| Sample rate | 48 kHz | 16 / 24 / 48 kHz |
| Noise suppression | Off | Hardware-dependent |
| Automatic gain control | Off | Hardware-dependent |
| Echo cancellation | Off | Hardware-dependent |

### Video (Camera)
| Setting | Default | Notes |
|---|---|---|
| Camera | Back | Back / Front |
| Resolution | 720p (1280×720) | 480p / 720p / 1080p |
| Frame rate | 30 fps | 15 / 30 / 60 fps |
| Bitrate | 3 Mbps | 1 / 2 / 3 / 5 / 8 Mbps |
| Rotation | Auto | Auto (sensor) / 0° / 90° / 180° / 270° |

Changes take effect on the next **Start**.

---

## Troubleshooting

### "No v4l2loopback virtual webcam device found"

Load the kernel module:
```bash
sudo modprobe v4l2loopback devices=1 video_nr=10 card_label="Phone Camera" exclusive_caps=1
```

If `/dev/video10` exists but cannot be opened, verify your user is in the `video` group (`groups`) or pass `--video-device /dev/video10`.

### Camera appears sideways or upside-down

Either change **Rotation** in the Android app Settings (e.g. `0°`, `90°`, `180°`, `270°`), or override it immediately on Linux:
```bash
svp --usb --video --rotate 90
```

### "Phone Camera" doesn't show up in Chrome / Discord

Make sure `v4l2loopback` was loaded with `exclusive_caps=1` and that `svp --video` is running (and has received at least one frame from the phone so the V4L2 format is configured).

### USB tethering — can't connect

```bash
ip link show   # look for usb0, rndis0, enp*u*, etc.
ping 192.168.42.129
```

- Make sure "USB tethering" is **on**, not just "Hotspot".
- If auto-detection picks the wrong IP, check `ip route` and run `svp --wifi <gateway-ip>`.

### "Phone Microphone" not appearing in applications

```bash
pactl list sources short | grep svp
```

If empty, run `svp --verbose` to see `pactl` errors.

### Audio is choppy

Increase the jitter buffer:
```bash
svp --tether --jitter-ms 120
```

### Build error: FFmpeg or libopus not found (Linux)

```bash
pkg-config --modversion opus libavcodec libavutil libswscale
```

Install the missing development packages for your distro.

---

## Architecture notes

- **Transport**: Single TCP socket on port `12345` (Android is the server) with a priority outbound queue (`Heartbeat/Control > Audio > Video`) and stale-P-frame dropping under congestion so video never stalls audio.
- **Protocol v2**: 20-byte header (`SV`, version `0x02`, type, per-stream `seq`, timestamp µs, `u32` payload length) + payload + CRC32. Supports frames up to 4 MiB.
- **Audio codec**: Opus VOIP mode, 20 ms frames, 32 kbps mono; sequence gaps trigger Opus PLC.
- **Video codec**: Camera2 → `MediaCodec` hardware H.264 (`video/avc`) via zero-copy input `Surface`, low-latency mode (no B-frames), SPS/PPS prepended to IDR frames, and on-demand `CTRL_REQUEST_IDR` when Linux connects or recovers from errors.
- **Virtual mic**: `pactl module-null-sink` + `module-remap-source` (PipeWire-pulse & PulseAudio).
- **Virtual webcam**: FFmpeg `libavcodec` + `libswscale` (with YUV420P rotation) → `YUYV422` → `v4l2loopback`.

---

## License

MIT
