<p align="center">
  <img src="assets/samport-icon.png" width="136" alt="Samport Icon" />
</p>

<h1 align="center">Samport</h1>

<p align="center">
  <strong>Native Samsung Wireless DeX &amp; Phone Mirroring Client for macOS (One UI 7 / 8 / 9 &amp; Android 15–17)</strong><br/>
  Dual-Engine (<code>DeX</code> &amp; <code>Phone Mirror</code> like iPhone Mirroring) • Zero <code>scrcpy</code> • 1080p60 Hardware VideoToolbox • 48kHz Stereo Mac Audio • Native WFD UIBC Mouse &amp; Keyboard
</p>

<p align="center">
  <a href="https://github.com/lechaukha12/Samport/releases/latest"><strong>Download Latest Release (.dmg &amp; .apk)</strong></a> •
  <a href="docs/ARCHITECTURE_AND_PROTOCOL.md"><strong>Protocol &amp; Reverse-Engineering Docs</strong></a>
</p>

---

## Overview

Samsung discontinued the official **DeX for Mac** client years ago and completely stripped the legacy `DeXonPC` USB/daemon stack (`com.sec.android.app.dexonpc`) from **One UI 7, One UI 8, and One UI 9 (Android 17)** on modern flagships such as the **Galaxy Z Fold8 (`SM-F971B`)**.

**Samport** brings back a first-class, native **Samsung DeX** experience on macOS by implementing Samsung's proprietary **Wi-Fi Display (WFD) Wireless DeX Sink protocol** directly in Swift on macOS — paired with a companion **Samport Android APK** on the Galaxy device for instant, single-tap Wireless DeX launching without keeping ADB or Developer Options open.

### Key Highlights

- **Dual-Engine Mode (`DeX` | `Phone Mirror` — iPhone Mirroring Style)**:
  - **Samsung DeX Mode (`mode = 2`)**: Triggers the real system `WifiDisplayAdapter` / `libremotedisplay_wfd.so` Desktop display (`FLAG_WIRELESS_DEX = 0x04000000`) rather than `overlay_display_devices` or `scrcpy`. Your phone screen remains completely independent and off while macOS runs the full 16:9 Samsung DeX desktop.
  - **Phone Mirror Mode (`mode = 0`, `Điện thoại`) with 1-Click Fold Cover / Inner Screen Switcher (`Màn ngoài` | `Màn trong`) &amp; Physical Screen Power-Off**: Mirrors and controls your Galaxy phone's actual screen directly on macOS in a sleek vertical window (`468 × 740` for the Cover Screen `1248 × 1972`, or `860 × 649` for the Inner Tablet Screen `2448 × 1848`) — with zero pillarbox black bars, a **1-click `Màn ngoài` | `Màn trong` (`Cover` | `Inner`) switcher** right in the macOS window titlebar &amp; launcher (switching between the Fold8's outer and inner screens via `cmd device_state state 0 / 3` without physically unfolding the phone!), 60fps VideoToolbox hardware decoding, full-scale 48 kHz Mac audio, **complete physical AMOLED panel power-off (`SurfaceControl.setDisplayPowerMode(token, POWER_MODE_OFF)` — 0 nits pitch-black screen just like iPhone Mirroring)**, and 1-click live switching between **DeX** and **Phone** mode.
- **Hardware-Decoded 1080p60 H.264 Video (`VideoToolbox`)**:
  Receives Samsung's low-latency RTP-over-TCP (`RFC 4571`) MPEG-TS stream on port `19000` (PID `0x1011`) and renders directly through Apple `AVSampleBufferDisplayLayer` / `CMVideoFormatDescription` with zero frame buffering delay.
- **Native 48 kHz 16-bit Stereo Audio on Mac (`AudioToolbox`)**:
  Negotiates `wfd_audio_codecs: LPCM 00000002 00` during the WFD RTSP M3 handshake, automatically routing all Galaxy DeX audio away from the phone speakers to your Mac's speakers/headphones via MPEG-TS PID `0x1100`.
- **Full Mouse, PC Right-Click Context Menu, 2-Finger Trackpad Scroll/Pinch &amp; Hardware Keyboard Input (`UIBC` + Virtual USB HID)**:
  - Implements Samsung's native **User Input Back Channel (`libsecuibc.so`)** over TCP for zero-lag cursor movement, left click, drag-and-drop, **native PC Right-Click Context Menu** (`MotionEvent.BUTTON_SECONDARY` on the DeX display; `Cmd + [` or `Cmd + Right-Click` or `Middle-Click` for Android `BACK`), smooth **2-finger trackpad scrolling** (with native Android `OverScroller` inertial fling), and **2-finger Trackpad Pinch-to-Zoom** (`UIBC MultiTouch`).
  - Supports **Native macOS Full Screen Space** (`Ctrl + Cmd + F` or the green traffic-light button) so you can swipe with 3/4 fingers on your MacBook trackpad between macOS and a full-screen Samsung DeX desktop.
  - Registers a virtual kernel `/dev/uhid` USB keyboard (**`"DeX keyboard"`**) via `HIDC` (`inputCategory = 1`) and routes `InputMethodManagerService` IME policy locally to the DeX display (`touch_keyboard = 1`, `show_ime_with_hard_keyboard = 0`), ensuring your **phone screen never wakes up or pops up the on-screen soft keyboard** when typing on your Mac.
- **Universal Clipboard (`Cmd+C` / `Cmd+V` / `Cmd+X` / `Cmd+A` / `Cmd+Z`), Native Vietnamese IME &amp; Drag-and-Drop File Transfer**:
  - **Universal Clipboard &amp; macOS Command Shortcuts**: Press `Cmd+C` or `Cmd+X` in DeX (or copy text in any DeX app and click back to macOS) to immediately paste on your Mac, and press `Cmd+V` in DeX to paste any UTF-8 text from your Mac clipboard directly into DeX (`Cmd+A` Select All and `Cmd+Z` / `Cmd+Shift+Z` Undo/Redo also work natively).
  - **Native Vietnamese (Telex / VNI / OpenKey / EVKey) &amp; Unicode Input**: Implements macOS `NSTextInputClient` with real-time prefix-diff composition sync so you can type Vietnamese with full diacritics or macOS emojis directly from your Mac keyboard.
  - **Drag &amp; Drop Files from Finder**: Drag any file(s) from macOS Finder and drop them onto the Samport DeX window to stream them directly into `/sdcard/Download/` on your Galaxy phone (auto-indexed by Android MediaScanner).
- **Automatic Wireless (Wi-Fi LAN) ↔ Wired (USB-C Cable) Switching**:
  - Runs wirelessly over Wi-Fi LAN by default, and **automatically switches to a zero-latency wired USB-C tunnel (`127.0.0.1`)** the moment you plug a USB-C cable into your MacBook (and seamlessly hands back over to wireless when you unplug the cable).
- **One-Button Minimalist UI with Auto English / Vietnamese Localization (Survives Phone Reboots)**:
  Both `Samport.app` (macOS) and `Samport.apk` (Android) feature a single **Turn On / Turn Off (`Bật / Tắt`)** button (automatically localized to English or Vietnamese based on your system language, plus an Android Quick Settings Tile **"Samport DeX"**). After a one-time USB setup that grants `android.permission.WRITE_SECURE_SETTINGS`, you never need to plug in a cable, open Developer Options, or type an IP/port again — even after rebooting your phone.

---

## Screenshots

| Samsung Wireless DeX Lock Screen (1080p60) | Full Samsung Wireless DeX Desktop on macOS |
| :---: | :---: |
| ![DeX Lock Screen](assets/dex-lockscreen.png) | ![DeX Desktop](assets/dex-desktop-1080p60.png) |

---

## How It Works

```mermaid
sequenceDiagram
    participant Phone as Galaxy Phone (Samport.apk)
    participant Daemon as Fold8DeXDaemon (UID 2000)
    participant WFD as One UI 9 WFD Source (7236)
    participant Mac as macOS (Samport.app)

    Note over Phone,Mac: Daily Use (Zero ADB / Zero Cable)
    Phone->>Daemon: Tap "Bật" (UDP 127.0.0.1:7239 START_WFD_DEX)
    Daemon->>WFD: IDisplayManager Transaction 33 (connectionType=2, mode=2)
    Phone->>Mac: UDP Broadcast FOLD8_WFD_READY:<phoneIP>:7236 (Port 7237)
    Mac->>WFD: TCP Connect RTSP :7236 (M1 -> M7 Handshake)
    WFD->>Mac: RTP-over-TCP :19000 (MPEG-TS H.264 1080p60 + LPCM 48kHz)
    Mac->>WFD: UIBC TCP Channel (Touch / Mouse / Scroll / Keyboard)
```

### Post-Reboot Self-Healing Architecture

Why do ordinary Android apps fail to launch Wireless DeX over a local Wi-Fi LAN (`connectionType = 2`)?
1. On One UI 9, the phone's built-in Wireless DeX menu (`TouchWizHome_2017.apk` -> `ar.c0`) strictly scans **Wi-Fi Direct (802.11 P2P)** (`connectionType = 1`), which Apple blocks on macOS Wi-Fi chipsets (reserved for AWDL / AirDrop).
2. Meanwhile, Samsung's Smart View app (`SmartMirroring.apk` -> `a5.o`) supports Wi-Fi LAN AP connections (`connectionType = 2`), but hardcodes `mode = 0` (Screen Mirroring instead of DeX `mode = 2`).
3. Calling `IDisplayManager.connectWifiDisplayWithConfig` with `connectionType = 2` (Wi-Fi LAN) **and** `mode = 2` (`MODE_WIRELESS_DEX`) requires `android.permission.CONFIGURE_WIFI_DISPLAY` (`signature|privileged`, granted to `shell` UID 2000).

**Samport** solves this permanently across reboots with a two-tier design:
- **Fast Path (0 ms)**: A tiny 17 KB Java daemon (`Fold8DeXDaemon`, running under `uid=2000` with `PPID=1` on `127.0.0.1:7239`) triggers `IDisplayManager` Transaction 33 (`mode = 2`) and Transaction 15 (disconnect) locally on the phone while Wireless Debugging (`adb_wifi_enabled`) remains **OFF (`0`)**.
- **Post-Reboot Bootstrap Path**: When you install `Samport.apk` once via USB, `Samport.app` grants `android.permission.WRITE_SECURE_SETTINGS` to `com.fold8.dex`. Unlike a RAM daemon, Android persists `WRITE_SECURE_SETTINGS` across all device reboots forever. If the phone was recently restarted, tapping **Turn On** in `Samport.apk` temporarily enables `adb_wifi_enabled = 1` for ~1.5 seconds, resolves the local TLS port via Android `NsdManager`, signals `Samport.app` on macOS over UDP port `7237` to respawn `Fold8DeXDaemon` and launch DeX, and immediately sets `adb_wifi_enabled = 0` again.

For full binary-level reverse-engineering details, see **[docs/ARCHITECTURE_AND_PROTOCOL.md](docs/ARCHITECTURE_AND_PROTOCOL.md)**.

---

## Quick Start (Installation)

1. **Download the latest release** from the [**Releases**](https://github.com/lechaukha12/Samport/releases/latest) page:
   - **`Samport.dmg`** (for macOS 13.0+ Apple Silicon &amp; Intel)
   - **`Samport.apk`** (bundled inside `Samport.app`, or installable directly on your Galaxy phone)
2. **On macOS**:
   - Open `Samport.dmg` and drag **`Samport.app`** to `/Applications`.
   - Launch **`Samport.app`**. (If macOS Gatekeeper prompts on first launch, run `xattr -cr /Applications/Samport.app` once).
3. **One-Time Phone Provisioning (USB)**:
   - Enable **USB Debugging** in *Developer Options* on your Samsung Galaxy phone and plug it into your Mac **one time**.
   - `Samport.app` will automatically detect your phone within 4 seconds, install `Samport.apk`, grant the permanent `WRITE_SECURE_SETTINGS` permission, start the internal DeX engine, and launch **Samport** on your phone.
   - **Unplug the USB cable** — you can now turn USB Debugging off.
4. **Daily Wireless Usage**:
   - Connect your Galaxy phone and MacBook to the same Wi-Fi network.
   - Open **Samport** on either your phone or your MacBook (or tap the **Samport DeX** Quick Settings Tile on your phone) and press **Bật (Turn On)**.
   - A 1080p60 Samsung DeX window with full Mac audio and mouse/keyboard control will open on your MacBook within 2 seconds.

---

## Repository Structure

```text
Samport/
├── macos/
│   ├── SamportApp.swift      # Native macOS WFD RTSP/RTP/MPEG-TS/VideoToolbox/CoreAudio/UIBC Sink
│   ├── Info.plist            # macOS App Bundle metadata
│   ├── AppIcon.icns          # macOS iconset
│   └── build_macos.sh        # Builds and signs dist/Samport.app
├── android/
│   ├── AndroidManifest.xml   # Android manifest (MainActivity, DeXBridgeService, DeXTileService, BootReceiver)
│   ├── res/                  # One UI Adaptive Icons & drawable resources
│   ├── src/com/fold8/dex/
│   │   ├── MainActivity.java       # Minimalist single-button Android UI
│   │   ├── DeXController.java      # Local daemon client + NsdManager post-reboot bootstrap
│   │   ├── DeXBridgeService.java   # UDP LAN discovery & remote wake service (Port 7238)
│   │   ├── DeXTileService.java     # Quick Settings Tile ("Samport DeX")
│   │   ├── BootReceiver.java       # Auto-starts bridge listener on device boot
│   │   └── Fold8DeXDaemon.java     # Lightweight UID 2000 localhost DeX trigger daemon (Port 7239)
│   └── build_android.sh      # Compiles and signs dist/Samport.apk + dist/fold8-dex-daemon.jar
├── cli/
│   └── samport-dex.py        # Standalone Python WFD Sink & diagnostic CLI controller
├── docs/
│   └── ARCHITECTURE_AND_PROTOCOL.md # Deep-dive reverse engineering of One UI 9 Wireless DeX
└── assets/
    ├── samport-icon.png
    ├── dex-desktop-1080p60.png
    └── dex-lockscreen.png
```

---

## Building from Source

### Prerequisites
- **macOS 13.0+** with Xcode Command Line Tools (`swiftc`, `iconutil`, `codesign`, `hdiutil`)
- **Android Command Line Tools** (`build-tools;35.0.0` and `platforms;android-35`) &amp; JDK 11+

### Build Commands
```bash
# 1. Build Android APK (dist/Samport.apk) and internal daemon (dist/fold8-dex-daemon.jar)
chmod +x android/build_android.sh macos/build_macos.sh
./android/build_android.sh

# 2. Build macOS App Bundle (dist/Samport.app) with bundled APK & daemon
./macos/build_macos.sh
```

---

## License

Released under the [MIT License](LICENSE).
