<p align="center">
  <img src="assets/samport-icon.png" width="136" alt="Samport Icon" />
</p>

<h1 align="center">Samport</h1>

<p align="center">
  <strong>Native Samsung Wireless &amp; Wired DeX + Phone Mirroring + Ecosystem Continuity Suite for macOS, Windows &amp; Linux (One UI 7 / 8 / 9 &amp; Android 15–17)</strong><br/>
  Dual-Engine (<code>DeX</code> &amp; <code>Phone Mirror</code> like iPhone Mirroring) • 1-Click Fold <code>Cover | Inner</code> Screen Switcher • Physical AMOLED Screen Power-Off (0 nits) • 1080p60 High-Bitrate Hardware Decoding • 48kHz Stereo Desktop Audio • Menu Bar / System Tray Continuity Suite (Live Battery, 1-Click 5G Hotspot, DND, Find My Fold8, Media Control, Proximity Lock) • Real-Time Notification Sync &amp; Auto-OTP Clipboard Extractor • 2-Way Text &amp; Image Clipboard + 1-Click Native Screenshot (<code>Cmd/Ctrl+Shift+S</code>) • Incoming Call Popup &amp; 2-Way Web Handoff
</p>

<p align="center">
  <a href="https://github.com/lechaukha12/Samport/releases/latest"><strong>Download Latest Release (.dmg, .apk, Windows &amp; Linux)</strong></a> •
  <a href="docs/ARCHITECTURE_AND_PROTOCOL.md"><strong>Protocol &amp; Reverse-Engineering Docs</strong></a>
</p>

---

## Overview

Samsung discontinued the official **DeX for Mac** client years ago, never released a **DeX for Linux** client, and starting with **One UI 7, One UI 8, and One UI 9 (Android 15–17)** on modern flagships such as the **Galaxy Z Fold8 (`SM-F971B`)**, completely stripped the legacy `DeXonPC` USB/daemon stack (`com.sec.android.app.dexonpc`) on **Windows** as well.

**Samport** brings back a first-class, native **Samsung DeX** (`mode = 2`) and **iPhone-Mirroring-style Phone Mirroring** (`mode = 0`) experience across **macOS, Windows, and Linux** by implementing Samsung's proprietary **Wi-Fi Display (WFD) Sink &amp; UIBC protocol** directly on the desktop — paired with a companion **Samport Android APK** and lightweight `UID 2000` in-memory daemon on the Galaxy device for instant, single-tap Wireless or Wired USB-C launching without keeping ADB or Developer Options open.

---

## Complete Feature Matrix

| Feature | Description |
| :--- | :--- |
| **Dual-Engine Mode (`DeX` \| `Phone Mirror`)** | Switch live with 1 click between **Samsung DeX Desktop (`mode = 2`, 1920×1080 16:9)** and **Phone Mirror (`mode = 0`, vertical iPhone Mirroring style)** from either the desktop app or the Android app. |
| **1-Click Fold `Cover \| Inner` Screen Switcher** | On Galaxy Z Fold devices (`SM-F971B`), switch between the **Outer Cover Screen (`1248 × 1972`, `468 × 740` window)** and the **Inner Main Tablet Screen (`2448 × 1848`, `860 × 649` window)** via `cmd device_state state 0 / 3` right from the desktop window titlebar — **without physically unfolding the phone on your desk**. Also auto-morphs when you physically fold/unfold the device. |
| **Hardware Physical AMOLED Screen Power-Off (0 nits)** | During **Phone Mirror (`mode = 0`)**, `Fold8DeXDaemon` calls `SurfaceControl.setDisplayPowerMode(physicalDisplayToken, POWER_MODE_OFF = 0)` via `DisplayControl` (`libandroid_servers.so`), turning the phone's physical AMOLED panels **100% OFF (0 nits pitch-black, just like iPhone Mirroring)** while `SurfaceFlinger` and `WifiDisplaySource` continue streaming `Display 0` at 60fps. |
| **Automatic Wireless (Wi-Fi LAN) ↔ Wired (USB-C) Handover** | Streams wirelessly over Wi-Fi LAN by default, and **automatically switches to a zero-latency wired USB-C tunnel (`127.0.0.1`)** the moment you plug in a USB-C cable (and seamlessly hands back over to wireless Wi-Fi LAN if unplugged mid-session). |
| **1080p60 Hardware H.264 Video Decoding** | Receives Samsung's RFC 4571 RTP-over-TCP MPEG-TS stream on port `19000` (PID `0x1011`) and decodes via Apple **`VideoToolbox` / `AVSampleBufferDisplayLayer`** on macOS and **FFmpeg / PyAV (`D3D11VA` / `VAAPI` / `NVDEC`)** on Windows &amp; Linux with zero frame buffering latency. |
| **Full-Scale 48 kHz 16-bit Stereo Audio on Desktop** | Negotiates `wfd_audio_codecs: LPCM 00000002 00` (MPEG-TS PID `0x1100`), forces non-attenuated 0 dB `r_submix` routing (`forceRemoteSubmixFullVolume` + `l_dex_key;path=dex`), and plays through **macOS `AudioToolbox`**, **Windows `WASAPI`**, or **Linux `PipeWire / PulseAudio`** (`Qt6 QAudioSink`). |
| **Native UIBC Mouse, PC Right-Click, 2-Finger Scroll &amp; Pinch-to-Zoom** | Zero-lag cursor movement, left-click, drag, **native PC Right-Click Context Menu** in DeX (`MotionEvent.BUTTON_SECONDARY`; right-click acts as Android `BACK` in Phone Mirror mode, or `Cmd/Ctrl + [`), smooth **2-finger trackpad scrolling** with native Android `OverScroller` fling, and **2-finger Trackpad Pinch-to-Zoom** (`UIBC MultiTouch`). |
| **Virtual USB HID Keyboard (`"DeX keyboard"`) &amp; Local IME Policy** | Registers a real kernel `/dev/uhid` USB keyboard via `HIDC` (`inputCategory = 1`) and sets `touch_keyboard = 1`, `keyboard_dex = 1`, `show_ime_with_hard_keyboard = 0` so **your phone screen never wakes up or pops up the on-screen soft keyboard** when typing on your computer. |
| **2-Way Universal Text &amp; Image Clipboard (`Cmd/Ctrl + C/V/X/A/Z`)** | Copy/Paste UTF-8 text OR **images (`PNG` / `TIFF`)** bi-directionally between your computer and your Galaxy phone. Press `Cmd/Ctrl + V` while an image is in your Mac/PC clipboard to save it straight into the phone's Gallery (`Pictures/Samport`), or press `Cmd/Ctrl + Shift + C` to pull the latest phone photo/screenshot directly into your desktop clipboard. |
| **1-Click Native Lossless Screenshot to Clipboard (`Cmd/Ctrl + Shift + S`)** | Press `Cmd + Shift + S` (macOS) or `Ctrl + Shift + S` (Windows/Linux) to capture a raw lossless PNG screenshot directly from the active Fold8 / DeX display (`/system/bin/screencap -p`) straight into your computer's Clipboard — ready to `Cmd/Ctrl + V` paste into Slack, Zalo, Messenger, Figma, or Word in under 0.5s. |
| **Real-Time Notification Sync &amp; Auto-OTP Extractor** | Zero-config `NotificationListenerService` (auto-authorized by `Fold8DeXDaemon` UID 2000) pushes phone notifications to macOS / Desktop with a floating HUD toast banner. Automatically extracts **4–8 digit SMS/App OTP codes** (`OTP`, `code`, `mã xác thực`, `PIN`) and **auto-copies the OTP directly to your Mac/PC Clipboard** so you just press `Cmd/Ctrl + V`! |
| **Menu Bar / System Tray Continuity Center** | Persistent macOS Menu Bar Extra (`NSStatusItem`) &amp; Windows/Linux System Tray showing **Live Phone Battery % &amp; Charging (`📱 95% ⚡`)**, **1-Click 5G Wi-Fi Hotspot Toggle**, **1-Click Do Not Disturb (DND) Sync**, **Find My Fold8 (Max-Volume Ring)**, **Now Playing Media Controller (`⏯ / ⏭ / ⏮`)**, and **Proximity Auto-Lock** (automatically locks your Mac/PC screen 30s after you walk away with your phone). |
| **Incoming Call Popup &amp; Quick Call Actions** | Displays an instant incoming call alert on your Mac/PC with caller ID and 3 actions — **📞 Answer on Speakerphone**, **📵 Reject Call**, or **💬 Reject &amp; Send Busy SMS** — even when the DeX/Mirror window is closed. |
| **2-Way Browser &amp; Link Handoff (`Cmd/Ctrl + Shift + U`)** | Press `Cmd/Ctrl + Shift + U` on Mac/PC to open your active **Safari / Chrome tab** immediately on your Galaxy phone. On your phone, share any link from Samsung Internet, Chrome, YouTube, or TikTok to **"Mở trên Mac / PC (Samport)"** (or click *"Open Active Fold8 Web Page on Mac"* in the Menu Bar) to open it instantly in your computer's default browser. |
| **Native Vietnamese (Telex / VNI / OpenKey / EVKey) &amp; Unicode IME** | Full `NSTextInputClient` (macOS) &amp; `QInputMethodEvent` (Windows/Linux) integration with real-time longest-common-prefix diff composition (`COMMIT_TEXT`) so you can type Vietnamese with full diacritics and emojis seamlessly. |
| **Drag &amp; Drop File Transfer to `/sdcard/Download/`** | Drag any file(s) from macOS Finder, Windows Explorer, or Linux File Manager and drop them onto the Samport window to stream them directly into `/sdcard/Download/` (auto-indexed by Android MediaScanner). |
| **Auto English / Vietnamese UI &amp; Post-Reboot Self-Healing** | Minimalist dark-navy UI (`#060A2E`) automatically localized to English or Vietnamese, plus an Android Quick Settings Tile (**"Samport DeX"**). Survives phone reboots permanently via `WRITE_SECURE_SETTINGS`. |

---

## Screenshots

| Samsung Wireless DeX Lock Screen (1080p60) | Full Samsung Wireless DeX Desktop on macOS / PC |
| :---: | :---: |
| ![DeX Lock Screen](assets/dex-lockscreen.png) | ![DeX Desktop](assets/dex-desktop-1080p60.png) |

---

## Architecture & How It Works

```mermaid
sequenceDiagram
    participant Phone as Galaxy Phone (Samport.apk)
    participant Daemon as Fold8DeXDaemon (UID 2000)
    participant WFD as One UI 9 WFD Source (:7236)
    participant Desktop as macOS / Windows / Linux (Samport)

    Note over Phone,Desktop: Daily Wireless or USB-C Use (Zero Manual ADB)
    Phone->>Daemon: Tap "Bật / Turn On" (START_WFD_DEX:<ip>:<mode>:<INNER|OUTER>)
    Daemon->>WFD: IDisplayManager Transaction 33 (connectionType=2, mode=2 DeX or mode=0 Phone)
    Daemon->>Daemon: If mode=0: SurfaceControl.setDisplayPowerMode(POWER_MODE_OFF=0) + unmute r_submix
    Phone->>Desktop: UDP Broadcast FOLD8_WFD_READY:<phoneIP>:7236:<mode> (Port 7237)
    Desktop->>WFD: TCP Connect RTSP :7236 (M1 -> M7 Handshake)
    WFD->>Desktop: RTP-over-TCP :19000 (MPEG-TS H.264 1080p60 PID 0x1011 + LPCM 48kHz PID 0x1100)
    Desktop->>WFD: UIBC TCP Channel (Touch / Mouse / Scroll / Pinch / HIDC /dev/uhid Keyboard)
    Desktop->>Daemon: TCP :7240 (Universal Clipboard, Vietnamese IME, Drag & Drop Files, Fold Screen Switch)
```

For full binary-level reverse-engineering details (Binder parcel layouts, RTSP M1–M7 headers, MPEG-TS LPCM sub-headers, UIBC & `/dev/uhid` packets, `WFDMode` pillarbox coordinate math, and `SurfaceControl` display power-off), see **[docs/ARCHITECTURE_AND_PROTOCOL.md](docs/ARCHITECTURE_AND_PROTOCOL.md)**.

---

## Quick Start (Installation)

### 1. macOS (Apple Silicon &amp; Intel, macOS 13.0+)
1. Download **`Samport.dmg`** and **`Samport.apk`** from the [**Latest Release**](https://github.com/lechaukha12/Samport/releases/latest).
2. Open `Samport.dmg`, drag **`Samport.app`** to `/Applications`, and launch it. *(If Gatekeeper prompts on first launch, run `xattr -cr /Applications/Samport.app` once).*
3. **One-Time USB Setup**: Plug your Galaxy phone into your Mac with USB Debugging enabled **one time**. `Samport.app` automatically installs `Samport.apk`, grants `android.permission.WRITE_SECURE_SETTINGS`, starts `Fold8DeXDaemon`, and launches **Samport** on your phone.
4. **Unplug the cable** — you can now use **Samport** wirelessly over Wi-Fi (or plug in USB-C anytime for automatic zero-latency wired handover).

### 2. Windows 10 / 11 &amp; Linux (Ubuntu / Debian / Fedora / Arch)
1. Ensure **Python 3.10+** and **ADB (`platform-tools`)** are installed on your PC:
   - **Windows**: `winget install Google.PlatformTools`
   - **Ubuntu / Debian**: `sudo apt install adb python3-pip`
   - **Fedora**: `sudo dnf install android-tools python3-pip`
   - **Arch Linux**: `sudo pacman -S android-tools python-pip`
2. Install dependencies and launch **Samport Desktop**:
   ```bash
   pip install -r desktop/requirements.txt
   python desktop/samport_desktop.py
   ```
3. Or build a standalone single-file executable (**`dist/Samport.exe`** on Windows or **`dist/Samport-Linux-x86_64`** on Linux):
   - **Windows**: Run `desktop\build_windows.bat`
   - **Linux**: Run `chmod +x desktop/build_linux.sh && ./desktop/build_linux.sh`
4. Plug your Galaxy phone into your PC via USB **one time** — `Samport` will automatically install `Samport.apk`, grant `WRITE_SECURE_SETTINGS`, and start the internal daemon.

---

## Keyboard &amp; Mouse Shortcuts

| Shortcut (macOS) | Shortcut (Windows / Linux) | Action |
| :--- | :--- | :--- |
| **Left Click / Drag** | **Left Click / Drag** | Touch tap / drag |
| **Right Click (in DeX)** | **Right Click (in DeX)** | Native DeX Desktop Right-Click Context Menu |
| **Right Click (in Phone Mirror)** | **Right Click (in Phone Mirror)** | Android `BACK` navigation |
| **`Cmd + Right Click`** or **`Cmd + [`** | **`Ctrl + Right Click`** or **`Ctrl + [`** | Android `BACK` navigation (in any mode) |
| **Middle Click** | **Middle Click** | Android `BACK` navigation |
| **2-Finger Trackpad / Wheel Scroll** | **Mouse Wheel / Touchpad Scroll** | Smooth 60fps cursor-anchored scrolling with inertial fling |
| **2-Finger Trackpad Pinch** | **Trackpad Pinch** | Multi-touch Pinch-to-Zoom in browsers, Gallery &amp; Maps |
| **`Cmd + C` / `Cmd + X`** | **`Ctrl + C` / `Ctrl + X`** | Copy / Cut text from phone to Desktop Clipboard |
| **`Cmd + V`** | **`Ctrl + V`** | Paste text OR image from Desktop Clipboard to phone |
| **`Cmd + Shift + S`** | **`Ctrl + Shift + S`** | Capture raw lossless PNG screenshot of phone/DeX directly into Desktop Clipboard |
| **`Cmd + Shift + C`** | **`Ctrl + Shift + C`** | Pull latest phone photo / screenshot directly into Desktop Clipboard |
| **`Cmd + Shift + U`** | **`Ctrl + Shift + U`** | Handoff active Safari / Chrome tab (or Clipboard URL) to open on phone |
| **`Cmd + A`** | **`Ctrl + A`** | Select All on phone |
| **`Cmd + Z` / `Cmd + Shift + Z`** | **`Ctrl + Z` / `Ctrl + Shift + Z`** | Undo / Redo on phone |
| **`Ctrl + Cmd + F`** | **`F11` / `Ctrl + F`** | Toggle Native Full Screen |
| **Drag &amp; Drop File(s)** | **Drag &amp; Drop File(s)** | Instant file transfer to `/sdcard/Download/` on phone |

---

## Repository Structure

```text
Samport/
├── macos/
│   ├── SamportApp.swift      # Native macOS WFD RTSP/RTP/MPEG-TS/VideoToolbox/CoreAudio/UIBC Client
│   ├── Info.plist            # macOS App Bundle metadata
│   ├── AppIcon.icns          # macOS iconset
│   └── build_macos.sh        # Compiles and signs dist/Samport.app
├── desktop/
│   ├── samport_desktop.py    # Native Windows & Linux Desktop Client (PySide6/Qt6 + PyAV/FFmpeg + QAudioSink)
│   ├── requirements.txt      # Python dependencies for Windows & Linux
│   ├── build_windows.bat     # Builds standalone dist/Samport.exe on Windows
│   └── build_linux.sh        # Builds standalone dist/Samport-Linux-x86_64 on Linux
├── android/
│   ├── AndroidManifest.xml   # Android manifest (MainActivity, DeXBridgeService, DeXTileService, BootReceiver)
│   ├── res/                  # One UI Adaptive Icons & drawable resources
│   ├── src/com/fold8/dex/
│   │   ├── MainActivity.java       # Minimalist Android UI with DeX | Phone & Cover | Inner pills
│   │   ├── DeXController.java      # Local daemon client + USB-C check + NsdManager post-reboot bootstrap
│   │   ├── DeXBridgeService.java   # UDP LAN discovery & remote wake service (Port 7238)
│   │   ├── DeXTileService.java     # Quick Settings Tile ("Samport DeX")
│   │   ├── BootReceiver.java       # Auto-starts bridge listener on device boot
│   │   └── Fold8DeXDaemon.java     # UID 2000 daemon (UDP :7239 & TCP :7240: WFD, Clipboard, IME, Files, Screen Power-Off)
│   └── build_android.sh      # Compiles and signs dist/Samport.apk + dist/fold8-dex-daemon.jar
├── cli/
│   └── samport-dex.py        # Standalone Python WFD Sink & diagnostic CLI controller
├── docs/
│   └── ARCHITECTURE_AND_PROTOCOL.md # Deep-dive reverse engineering of One UI 9 Wireless DeX & Phone Mirroring
└── assets/
    ├── samport-icon.png
    ├── dex-desktop-1080p60.png
    └── dex-lockscreen.png
```

---

## Building from Source

```bash
# 1. Build Android APK (dist/Samport.apk) and UID 2000 daemon (dist/fold8-dex-daemon.jar)
chmod +x android/build_android.sh macos/build_macos.sh desktop/build_linux.sh
./android/build_android.sh

# 2a. Build macOS App Bundle (dist/Samport.app)
./macos/build_macos.sh

# 2b. Build Linux Standalone Binary (dist/Samport-Linux-x86_64)
./desktop/build_linux.sh

# 2c. Build Windows Standalone Executable (dist\Samport.exe)
desktop\build_windows.bat
```

---

## License

Released under the [MIT License](LICENSE).
