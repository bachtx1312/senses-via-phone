# senses-via-phone (svp)

Turn your Android phone into a low-latency USB microphone for Linux. Similar to WO Mic — no root required.

Audio is captured on the phone, Opus-encoded, and streamed over TCP. Linux receives it and exposes a **"Phone Microphone"** virtual device that works in Discord, OBS, Zoom, Audacity, and any PipeWire / PulseAudio application.

---

## Transport options

Three ways to connect — choose based on what's convenient:

| Mode | Command | Requires |
|---|---|---|
| **USB tethering** | `svp --tether` | Enable "USB tethering" in phone Settings |
| **Wi-Fi** | `svp --wifi <phone-ip>` | Phone and PC on the same network |
| **USB / ADB** | `svp --usb` | Developer Mode + USB Debugging enabled |

**USB tethering** is the easiest no-developer-mode option — just plug in the cable and toggle one setting.

---

## How it works

```
Phone mic → Opus encode → TCP :12345
                               ↕  (ADB forward  |  Wi-Fi  |  USB tether)
                         Linux client → libpulse → "Phone Microphone"
```

The Android app acts as a TCP server on port 12345. The Linux client connects to it using whichever transport you choose.

---

## Requirements

### Phone
- Android 8.0+ (API 26)
- USB cable (for USB / tethering modes)

### Linux
- PipeWire (with `pipewire-pulse`) **or** PulseAudio
- `adb` — only needed for `--usb` mode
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

Install system dependencies:

```bash
# Arch / CachyOS / Manjaro
sudo pacman -S rust opus libpulse pipewire-pulse android-tools pkg-config

# Ubuntu / Debian
sudo apt install cargo libopus-dev libpulse-dev pipewire pipewire-pulse adb pkg-config
```

> `android-tools` / `adb` is only required if you plan to use `--usb` mode.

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

### Step 1 — Start the app on your phone

1. Open **SVP** on your phone.
2. Tap **Start**.
3. Grant the microphone permission when prompted.
4. The app shows connection hints for all three transport modes, including the phone's Wi-Fi IP.

### Step 2 — Connect on Linux (pick one transport)

---

#### USB tethering (no Developer Mode required)

1. Plug the phone into the PC with a USB cable.
2. On the phone: **Settings → Hotspot & tethering → USB tethering** → enable.
3. Run:
```bash
svp --tether
```

`--tether` auto-detects the phone's IP by parsing `ip route` and checking which default gateway belongs to a USB network interface (via sysfs). This works regardless of what subnet your phone assigns — `192.168.42.x`, `10.x.x.x`, or otherwise. If auto-detection fails, it falls back to `192.168.42.129` with a warning; you can always use `svp --wifi <phone-ip>` instead.

---

#### Wi-Fi (no Developer Mode required)

1. Make sure phone and PC are on the same Wi-Fi network.
2. The phone's IP is shown in the SVP app after tapping **Start**.
3. Run:
```bash
svp --wifi 192.168.1.42   # use the IP shown in the app
```

---

#### USB / ADB (requires Developer Mode)

1. Enable **Developer Options** on the phone (`Settings → About phone` → tap Build number 7×).
2. Enable **USB Debugging** inside Developer Options.
3. Plug in the USB cable and accept the authorization prompt on the phone.
4. Run:
```bash
svp --usb
```

The client runs `adb forward tcp:12345 tcp:12345` automatically.

---

### Step 3 — Select the microphone

In your application (Discord, OBS, etc.) select **Phone Microphone** as the input device.

---

## CLI reference

```
svp [OPTIONS]

Transport (pick one):
      --usb              USB via ADB port-forward (requires Developer Mode) [default]
      --wifi <PHONE_IP>  Connect directly to phone's IP (same Wi-Fi network)
      --tether           USB tethering — no Developer Mode required

Options:
      --port <PORT>        TCP port the SVP app listens on [default: 12345]
      --jitter-ms <MS>     Jitter buffer depth in milliseconds [default: 60]
      --no-adb             Skip `adb forward` (USB mode only)
  -v, --verbose            Enable verbose logging
  -h, --help               Print help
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

### USB tethering — can't connect

```bash
# Check the tether interface appeared
ip link show   # look for usb0, enp0sXX, or similar

# Verify the phone's address is reachable
ping 192.168.42.129
```

- Make sure "USB tethering" is **on**, not just "Hotspot".
- Try a different USB cable or port.
- If the auto-detected IP is wrong, run `ip route` and look for a route via a USB interface (e.g. `usb0`, `rndis0`, `enp*u*`); use `svp --wifi <gateway-ip>` as a fallback.

### Wi-Fi — can't connect

- Confirm phone and PC are on the **same** network (not guest vs main).
- Check phone firewall / VPN isn't blocking port 12345.
- Try pinging the phone IP from the PC first: `ping <phone-ip>`.

### USB/ADB — "adb forward failed"

```bash
adb devices   # should show your device, not "unauthorized"
```

- Make sure USB Debugging is enabled and you accepted the authorization prompt.
- Try: `adb kill-server && adb start-server`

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

For Wi-Fi specifically, a 120–160 ms buffer is recommended.

### Build error: "libopus not found" (Linux)

```bash
pkg-config --modversion opus   # should print a version
```

Install `libopus-dev` (Debian/Ubuntu) or `opus` (Arch).

### Build error: opus submodule missing (Android)

```bash
git submodule update --init
ls android/app/src/main/cpp/opus/include/opus.h   # should exist
```

---

## Architecture notes

- **Transport**: TCP socket. Android is the server (port 12345).
- **Codec**: Opus VOIP mode, 20 ms frames, 32 kbps, 48 kHz mono.
- **Packet format**: 18-byte header (magic `SV`, version, type, seq, timestamp µs, length) + payload + CRC32.
- **Packet loss**: detected by sequence number gaps → Opus PLC fills in concealment frames.
- **Virtual mic**: `pactl module-null-sink` + `module-remap-source`. Works with PipeWire (via `pipewire-pulse`) and native PulseAudio. Stale modules from a previous crash are cleaned up automatically on next launch.
- **Backend detection**: checks `$XDG_RUNTIME_DIR/pipewire-0` at startup.

---

## License

MIT
