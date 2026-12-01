<p align="center">
  <img src="assets/samport-icon.png" width="136" alt="Samport Icon" />
</p>

<h1 align="center">Samport</h1>

<p align="center">
  <strong>Universal Native Samsung Wireless &amp; Wired DeX + iPhone-Mirroring-Style Phone Mirror + Ecosystem Continuity Suite for macOS, Windows &amp; Linux (One UI 6 / 7 / 8 / 9 — Android 14–17)</strong><br/>
  Dual-Engine (<code>DeX</code> &amp; <code>Phone Mirror</code>) • Frameless Hover-Reveal Phone Bezel (Zero Status-Bar Overlap) • Hardware AMOLED Power-Off (0 nits) + Physical Touchscreen Lock • Dynamic Fold <code>Cover | Inner</code> Switcher • 1080p60 Hardware H.264 + 48 kHz Stereo Audio • Native macOS Notification Sync w/ Real Android App Icons &amp; Auto-OTP • 2-Way Text/Image Clipboard &amp; Lossless Screenshot (<code>Cmd/Ctrl+Shift+S</code>) • Zero-Fork 0.0% Idle CPU Daemon • Live English / Vietnamese UI
</p>

<p align="center">
  <a href="https://github.com/lechaukha12/Samport/releases/latest"><strong>Download Latest Release (.dmg, .apk, Windows &amp; Linux)</strong></a> •
  <a href="docs/ARCHITECTURE_AND_PROTOCOL.md"><strong>Technical Architecture &amp; Protocol Docs</strong></a>
</p>

---

## Overview

Samsung discontinued the official **DeX for Mac** client years ago, never released a **DeX for Linux** client, and starting with **One UI 7, One UI 8, and One UI 9 (Android 15–17)** completely removed the legacy `DeXonPC` USB/daemon stack (`com.sec.android.app.dexonpc`) on **Windows** as well.

**Samport** restores a first-class, native **Samsung DeX** (`mode = 2`) and **iPhone-Mirroring-style Phone Mirroring** (`mode = 0`) experience across **macOS, Windows, and Linux** for **all modern Samsung Galaxy devices** (Galaxy S, Note, A, Tab, Z Fold, and Z Flip running **One UI 6–9 / Android 14–17**, verified live on **Galaxy Z Fold8 `SM-F971B`**). It implements Samsung's proprietary **Wi-Fi Display (WFD) Sink &amp; UIBC protocol** directly on the desktop, paired with the companion **Samport Android APK** and a zero-fork `UID 2000` in-memory daemon for instant single-tap Wireless Wi-Fi LAN or Wired USB-C sessions without keeping ADB or Developer Options active.

---

## Complete Feature Matrix

| Feature | Description |
| :--- | :--- |
| **Universal Samsung Galaxy Support (One UI 6–9)** | Dynamically resolves `IDisplayManager$Stub` Binder transactions across One UI 6, 7, 8, and 9, auto-detects the device's real name (`device_name` / `marketname`), and detects foldable vs. flat hardware (`isFoldable`) so foldable-only controls automatically hide on Galaxy S / Note / A / Tab devices. |
| **Dual-Engine Mode (`DeX` \| `Phone Mirror`)** | Switch with 1 click between **Samsung DeX Desktop (`mode = 2`, 1920×1080 16:9)** and **Phone Mirror (`mode = 0`, edge-to-edge portrait/tablet mirroring)**. On macOS, the main Samport control window automatically hides during an active remote session and reappears when you close it. |
| **iPhone-Mirroring Frameless Phone Bezel &amp; Spring Hover Titlebar (macOS)** | In **Phone Mirror mode**, the desktop window renders as a clean rounded phone bezel with **no permanent titlebar or traffic-light buttons**. Moving the pointer to the top edge smoothly pops up a floating frosted-glass control bar (`CASpringAnimation`) with native traffic lights (and `Cover \| Inner` switcher on foldables) in a dedicated `34pt` slot strictly **above** the phone screen — **0% overlap with the Android status bar**. DeX mode keeps a standard desktop window. |
| **Hardware AMOLED Power-Off (0 nits) + Physical Touchscreen Lock** | During **Phone Mirror (`mode = 0`)**, `Fold8DeXDaemon` turns physical AMOLED panels **100% OFF (0 nits pitch-black)** via `SurfaceControl.setDisplayPowerMode(POWER_MODE_OFF = 0)` **AND hardware-disables the physical touchscreen digitizers** (`DEFAULT_TSP` &amp; `EXTRA_TSP`) via Samsung's `ISemInputDeviceManager.setTspEnabled(..., FORCE_OFF = 21)` — eliminating accidental touches on the black phone screen while keeping Mac WFD UIBC virtual touch (`Smart View input device`) and 60fps streaming 100% responsive. Includes generation-guarded restore, real `FOLD_STATE` detection, and startup crash-recovery so touch can never stay stuck off. |
| **1-Click Virtual Fold `Cover \| Inner` Switcher (Foldables)** | On Galaxy Z Fold devices, toggle between the **Outer Cover Screen** and **Inner Main Tablet Screen** (`cmd device_state state 0 / 3`) straight from the hover bar without physically unfolding the phone on your desk. Also auto-morphs window geometry when you physically fold or unfold the device. |
| **Direct Wi-Fi LAN Wireless ↔ Wired USB-C Automatic Handover** | Connects directly over Wi-Fi LAN (`<phoneIP>:7240` → RTSP `<phoneIP>:7236`) with **zero ADB required**, and automatically switches to a zero-latency wired USB-C tunnel (`127.0.0.1`) the instant a USB-C cable is plugged in (and seamlessly hands back to Wi-Fi LAN if unplugged mid-session). |
| **1080p60 Hardware H.264 Decoding &amp; 48 kHz Stereo Audio** | Receives Samsung's RFC 4571 RTP-over-TCP MPEG-TS stream on port `19000` (H.264 PID `0x1011`, WFD LPCM 48 kHz 16-bit Stereo PID `0x1100`), decoded via Apple **`VideoToolbox` / `AudioToolbox`** on macOS and **FFmpeg / PyAV + Qt6 `QAudioSink` (WASAPI / PipeWire / PulseAudio)** on Windows &amp; Linux, with forced 0 dB full-scale `r_submix` routing. |
| **Native Pointer Hover, Physical Mouse Wheel, PC Right-Click, 2-Finger Scroll &amp; Pinch** | 60 Hz native **Mouse/Pointer Hover (`ACTION_HOVER_MOVE`)** for tooltips, CSS hover menus &amp; window edges; consistent notch-by-notch **Physical Mouse Wheel Scrolling (`ACTION_SCROLL`, `SOURCE_MOUSE`)** with zero erratic Wi-Fi fling; **native PC Right-Click Context Menu** in DeX (`BUTTON_SECONDARY`; `BACK` in Phone Mirror); smooth **2-finger trackpad scrolling** with `OverScroller` fling; and **2-finger Pinch-to-Zoom**. |
| **Virtual USB HID Keyboard (`"DeX keyboard"`) &amp; Local IME Policy** | Registers a kernel `/dev/uhid` keyboard via `HIDC` (`inputCategory = 1`) and enforces `touch_keyboard = 1`, `keyboard_dex = 1`, `show_ime_with_hard_keyboard = 0` so typing on your computer never wakes the phone screen or pops up the on-screen soft keyboard. |
| **Native Notification Sync w/ Real Android App Icons &amp; Auto-OTP** | Zero-config `SamportNotificationService` pushes live phone notifications directly into **native macOS Notification Center (`UNUserNotificationCenter`)** (and Qt Tray notifications on Windows/Linux) complete with the **real Android app icon** (`SICO`/`GICO` attachment cache) and click-to-open-app on phone (`OPEN_APP`). Automatically extracts **4–8 digit OTP codes** and copies them straight to your Mac/PC Clipboard for instant `Cmd/Ctrl + V`. |
| **Menu Bar / System Tray Continuity Center** | Persistent macOS Menu Bar (`NSStatusItem`) &amp; Windows/Linux System Tray featuring **Live Phone Battery &amp; Charging (`📱 95% ⚡`)**, **1-Click 5G Wi-Fi Hotspot**, **1-Click Do Not Disturb (DND) Sync**, **Find My Phone (Max-Volume Ring)**, **Now Playing Media Controls (`⏯ / ⏭ / ⏮`)**, **Proximity Auto-Lock** (auto-locks computer 30s after walking away), and live **`🌐 Language / Ngôn ngữ`** switching (`Auto / English / Tiếng Việt`). |
| **2-Way Text &amp; Image Clipboard + 1-Click Lossless Screenshot (`Cmd/Ctrl+Shift+S`)** | Copy/Paste UTF-8 text or **images (`PNG`/`TIFF`)** bi-directionally. Press `Cmd/Ctrl + Shift + S` to capture a lossless PNG screenshot from the active phone/DeX display directly into your computer's Clipboard, or `Cmd/Ctrl + Shift + C` to pull the latest phone screenshot/photo. |
| **Incoming Call Popup &amp; 2-Way Browser Handoff (`Cmd/Ctrl+Shift+U`)** | Instant incoming call popup with **Answer on Speaker**, **Reject**, and **Reject + Busy SMS** even when the remote window is closed. Press `Cmd/Ctrl + Shift + U` to open your active Mac/PC browser tab on the phone, or share any mobile link to **"Samport (Open on Mac / PC)"**. |
| **Native Vietnamese (Telex / VNI / OpenKey / EVKey) &amp; Drag-and-Drop Files** | Full `NSTextInputClient` (macOS) &amp; `QInputMethodEvent` (Windows/Linux) composition with real-time diff commit (`COMMIT_TEXT`), plus Finder / Explorer Drag &amp; Drop file transfers directly to `/sdcard/Download/`. |
| **Zero-Fork Thermal &amp; Battery Engine (`0.0%` Idle CPU)** | Uses in-process Binder reflection (`INotificationManager`, `ITelecomService`, `IAudioService`) and direct `/sys/class/power_supply/battery/` reads instead of periodic `dumpsys` shell forks, with 12-second idle backoff sleep and zero background ADB polling storms — keeping the phone cool at **`0.0%` idle CPU**. |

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
    participant WFD as One UI 6-9 WFD Source (:7236)
    participant Desktop as macOS / Windows / Linux (Samport)

    Note over Phone,Desktop: Daily Wireless Wi-Fi LAN or Wired USB-C Use (Zero Manual ADB)
    Desktop->>Daemon: TCP :7240 START_WFD_DEX:<ip>:<mode>:<INNER|OUTER>
    Daemon->>WFD: IDisplayManager connectWifiDisplayWithConfig (connectionType=2, mode=2 DeX or mode=0 Mirror)
    Daemon->>Daemon: If mode=0: SurfaceControl POWER_MODE_OFF(0) + SemInputDeviceManager TSP FORCE_OFF(21) + r_submix unmute
    Desktop->>WFD: TCP Connect RTSP :7236 (M1 -> M7 Handshake)
    WFD->>Desktop: RTP-over-TCP :19000 (MPEG-TS H.264 1080p60 PID 0x1011 + LPCM 48kHz PID 0x1100)
    Desktop->>WFD: UIBC TCP Channel (Touch / Mouse / Scroll / Pinch / HIDC /dev/uhid Keyboard)
    Desktop->>Daemon: TCP :7240 (Clipboard, Screenshots, App Icons, Notifications, Vietnamese IME, Files, Fold Switch)
```

For full binary-level reverse-engineering details (dynamic Binder transaction resolution, RTSP M1–M7 headers, MPEG-TS LPCM sub-headers, UIBC &amp; `/dev/uhid` packets, hardware AMOLED power-off &amp; `SemInputDeviceManagerService` touch lock, zero-fork Continuity telemetry, and TCP `:7240` binary sub-protocols), see **[docs/ARCHITECTURE_AND_PROTOCOL.md](docs/ARCHITECTURE_AND_PROTOCOL.md)**.

---

## Quick Start (Installation)

### 1. macOS (Apple Silicon &amp; Intel, macOS 12.0+)
1. Download **`Samport.dmg`** and **`Samport.apk`** from the [**Latest Release**](https://github.com/lechaukha12/Samport/releases/latest).
2. Open `Samport.dmg`, drag **`Samport.app`** to `/Applications`, and launch it. *(If Gatekeeper prompts on first launch, run `xattr -cr /Applications/Samport.app` once).*
3. **One-Time USB Setup**: Plug your Samsung Galaxy phone into your Mac with USB Debugging enabled **one time**. `Samport.app` automatically installs `Samport.apk`, grants `android.permission.WRITE_SECURE_SETTINGS`, starts `Fold8DeXDaemon`, and launches **Samport** on your phone.
4. **Unplug the cable** — you can now use **Samport** wirelessly over Wi-Fi LAN (or plug in USB-C anytime for automatic zero-latency wired handover).

### 2. Windows 10 / 11 &amp; Linux (Ubuntu / Debian / Fedora / Arch)
1. Ensure **Python 3.10+** and **ADB (`platform-tools`)** are installed on your PC:
   - **Windows**: `winget install Google.PlatformTools`
   - **Ubuntu / Debian**: `sudo apt install adb python3-pip`
   - **Fedora**: `sudo dnf install android-tools python3-pip`
   - **Arch Linux**: `sudo pacman -S android-tools python-pip`
2. Install dependencies and launch **Samport Desktop** (or extract `Samport-Windows-Linux.zip` from the Latest Release):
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
| **Hover Top Edge (Phone Mirror)** | — | Spring-animated frosted hover titlebar (Traffic Lights + `Cover \| Inner`) |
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
│   ├── SamportApp.swift      # Native macOS WFD Sink, VideoToolbox/CoreAudio, UIBC, Hover Bezel, Continuity Menu Bar & UNUserNotificationCenter
│   ├── Info.plist            # macOS App Bundle metadata
│   ├── AppIcon.icns          # macOS S-ribbon iconset
│   └── build_macos.sh        # Compiles and signs dist/Samport.app
├── desktop/
│   ├── samport_desktop.py    # Native Windows & Linux Desktop Client (PySide6/Qt6 + PyAV/FFmpeg + QAudioSink)
│   ├── requirements.txt      # Python dependencies for Windows & Linux
│   ├── build_windows.bat     # Builds standalone dist/Samport.exe on Windows
│   └── build_linux.sh        # Builds standalone dist/Samport-Linux-x86_64 on Linux
├── android/
│   ├── AndroidManifest.xml   # Android manifest (Activities, Bridge, NotificationListener, Quick Tile, BootReceiver)
│   ├── res/                  # One UI Adaptive Icons & drawable resources (S-ribbon logo kit)
│   ├── src/com/fold8/dex/
│   │   ├── MainActivity.java               # Minimalist Android UI with DeX | Phone & dynamic Fold switcher
│   │   ├── DeXController.java              # Local daemon client + USB-C check + NsdManager post-reboot bootstrap
│   │   ├── DeXBridgeService.java           # UDP LAN discovery & remote wake service (Port 7238)
│   │   ├── DeXTileService.java             # Quick Settings Tile ("Samport DeX")
│   │   ├── SamportNotificationService.java # Real-time NotificationListenerService + Android App Icon PNG uploader + OTP sync
│   │   ├── ShareToMacActivity.java         # Android Share Sheet target ("Open on Mac / PC") for 2-way Web Handoff
│   │   ├── BootReceiver.java               # Auto-starts bridge listener on device boot
│   │   └── Fold8DeXDaemon.java             # Zero-fork UID 2000 daemon (UDP :7239 & TCP :7240: WFD, OLED/TSP lock, Clipboard, IME, Continuity)
│   └── build_android.sh      # Compiles and signs dist/Samport.apk + dist/fold8-dex-daemon.jar
├── cli/
│   └── samport-dex.py        # Standalone Python WFD Sink & diagnostic CLI controller
├── docs/
│   └── ARCHITECTURE_AND_PROTOCOL.md # Deep-dive reverse engineering & protocol spec (One UI 6–9)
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
