# senses-via-phone (svp)

Turn your Android phone into a low-latency USB microphone for Linux. Similar to WO Mic — no root, no Wi-Fi required.

Audio is captured on the phone, Opus-encoded, and streamed over USB via ADB port forwarding. Linux receives it and exposes a **"Phone Microphone"** virtual device that works in Discord, OBS, Zoom, Audacity, and any PipeWire/PulseAudio application.

---

## How it works

```
Phone mic → Opus encode → TCP :12345
                               ↕ ADB USB forward
                         Linux client → libpulse → "Phone Microphone"
```

The Android app acts as a TCP server. The Linux client runs `adb forward` automatically, then connects to `localhost:12345` through the USB cable.

---

## Requirements

### Phone
- Android 8.0+ (API 26)
- USB debugging enabled (`Settings → Developer Options → USB Debugging`)
- Connected to PC via USB cable

### Linux
- PipeWire (with `pipewire-pulse`) **or** PulseAudio
- `adb` (Android Platform Tools)
- Rust toolchain (stable)
- System libraries: `libopus`, `libpulse`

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

Install system dependencies first:

```bash
# Arch / CachyOS / Manjaro
sudo pacman -S rust opus libpulse pipewire-pulse android-tools pkg-config

# Ubuntu / Debian
sudo apt install cargo libopus-dev libpulse-dev pipewire pipewire-pulse adb pkg-config
```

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

# First time only: generate the Gradle wrapper
gradle wrapper

./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

> **NDK requirement**: Gradle will download the NDK automatically if `ANDROID_NDK_HOME` is not set.
> If you prefer to set it manually: `export ANDROID_NDK_HOME=/path/to/ndk`.

---

## Running

### Step 1 — Start the app on your phone

1. Open **SVP** on your phone.
2. Tap **Start**.
3. Grant the microphone permission when prompted.
4. The app shows "Waiting for client…" — this is normal.

### Step 2 — Connect on Linux

```bash
# Plug in USB cable, then:
./linux/target/release/svp --audio --usb
```

The client:
1. Runs `adb forward tcp:12345 tcp:12345` automatically.
2. Connects to the phone.
3. Creates a **"Phone Microphone"** virtual device.
4. Prints a stats line every 5 seconds.

The phone's status chip changes to **Connected**.

### Step 3 — Select the microphone

In your application (Discord, OBS, etc.) select **Phone Microphone** as the input device. It appears as a regular microphone source.

---

## CLI reference

```
svp [OPTIONS]

Options:
  --usb              Use USB/ADB transport (default: true)
  --port <PORT>      TCP port to forward and connect to [default: 12345]
  --jitter-ms <MS>   Jitter buffer depth in milliseconds [default: 60]
  --no-adb           Skip running `adb forward` automatically
  -v, --verbose      Enable verbose logging
  -h, --help         Print help
```

Examples:

```bash
# Standard USB connection
svp --audio --usb

# Higher jitter buffer for unstable connections
svp --audio --usb --jitter-ms 120

# Skip auto-forward if you ran `adb forward` manually
svp --audio --usb --no-adb

# Verbose output for debugging
svp --audio --usb --verbose
```

---

## Android app settings

Open **Settings** (gear icon) in the app:

| Setting | Default | Notes |
|---|---|---|
| Sample rate | 48 kHz | 16 / 44.1 / 48 kHz — restart required |
| Noise suppression | Off | Hardware-dependent |
| Automatic gain control | Off | Hardware-dependent |
| Echo cancellation | Off | Hardware-dependent |

Changes take effect on the next **Start**.

---

## Troubleshooting

### "adb forward failed" on Linux

```bash
# Check device is visible
adb devices

# Should show something like:
# List of devices attached
# R58Nxxxxxxx    device
```

- Make sure USB Debugging is enabled on the phone.
- Try a different USB cable or port.
- On some distros you may need to add udev rules: `sudo apt install android-sdk-platform-tools-common`

### Phone shows "Waiting for client…" but Linux can't connect

Run `adb forward` manually and retry with `--no-adb`:
```bash
adb forward tcp:12345 tcp:12345
svp --audio --usb --no-adb
```

### "Phone Microphone" not appearing in application

Check that the virtual device was created:
```bash
pactl list sources short | grep svp
```

If nothing shows, run `svp --verbose` to see any `pactl` errors.

### Audio is choppy or crackles

Increase the jitter buffer:
```bash
svp --audio --usb --jitter-ms 120
```

If it persists, check USB connection quality — a direct port (not a hub) is recommended.

### Build error: "libopus not found"

On the Linux side:
```bash
pkg-config --modversion opus   # should print a version number
```
Install `libopus-dev` (Debian/Ubuntu) or `opus` (Arch) if missing.

On Android — make sure the submodule is initialised:
```bash
git submodule update --init
ls android/app/src/main/cpp/opus/include/opus.h   # should exist
```

---

## Architecture notes

- **Transport**: TCP socket. Android is the server (port 12345), Linux connects through `adb forward`.
- **Codec**: Opus, VOIP application mode, 20 ms frames, 32 kbps, 48 kHz mono.
- **Packet format**: 18-byte header (magic, version, type, seq, timestamp, length) + payload + CRC32 trailer.
- **Packet loss**: detected via sequence number gaps → Opus PLC (forward error correction) fills the gap.
- **Virtual mic**: created with `pactl module-null-sink` + `module-remap-source`. Works with both PipeWire (via `pipewire-pulse`) and native PulseAudio.
- **Backend detection**: checks for `$XDG_RUNTIME_DIR/pipewire-0` at startup.

---

## License

MIT
