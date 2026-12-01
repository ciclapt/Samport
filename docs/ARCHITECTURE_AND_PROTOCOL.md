# Samport — Technical Architecture & One UI 6–9 Wireless DeX / Continuity Protocol Specification

This document details the reverse engineering of Samsung's native **Wireless DeX / Wi-Fi Display** stack, **hardware AMOLED + touchscreen digitizer power control**, and **Continuity Suite** across **One UI 6, 7, 8, and 9 (Android 14–17)** — verified live on the **Galaxy Z Fold8 (`SM-F971B`)** and designed to run universally across flat and foldable Samsung Galaxy devices.

---

## 1. Why Legacy "DeX on PC" & Overlay Tricks Fail or Degrade on Modern One UI

### 1.1 Removal of Legacy `DeXonPC`
On older Samsung firmware (One UI 3–6), wired/wireless DeX for PC relied on `DeXonPC.apk` (`com.sec.android.app.dexonpc`) and the `/system/bin/ss_conn_daemon2` USB gadget daemon (`/dev/android_ssusbcon`).
On One UI 7, 8, and 9 (`SM-F971B` and newer flagships):
- `SEC_FLOATING_FEATURE_COMMON_CONFIG_DEX_MODE` is set to `standalone,dual,wireless,newdex` (`dexforpc` is removed).
- `com.sec.android.app.dexonpc` is completely absent from `/system`, `/product`, and `/priv-app`.
- Although `SemWifiDisplayConfig` retains a legacy `CONNECTION_TYPE_USB = 3` (`setUsbConnection`), calling it on One UI 8/9 enters a half-initialized state in `WifiDisplayController` where `disconnect()` fails to reset `mRemoteDisplayConnected`, wedging `DisplayManagerService` until reboot.

### 1.2 Why `overlay_display_devices` + `scrcpy` Is Suboptimal
Using `settings put global overlay_display_devices 1920x1080/160` creates a developer simulated display (`Display.TYPE_OVERLAY = 4`) rather than a native Wireless DeX display (`Display.TYPE_WIFI = 3`), which:
1. Leaves an unremovable simulated display window on the phone's primary screen or breaks foldable screen transitions.
2. Requires `scrcpy` running continuously over an active ADB session.
3. Does not use Samsung's hardware WFD MPEG-TS muxer, LPCM audio router, or UIBC `/dev/uhid` input channel.

---

## 2. Reverse Engineering Samsung's Native Wireless DeX Stack (One UI 6–9)

Key system components analyzed from the Galaxy Z Fold8 (`SM-F971B`, Android 17 / One UI 9.0):
- `/system/framework/services.jar` (`DisplayManagerService`, `WifiDisplayAdapter`, `WifiDisplayController`, `DisplayGroupAllocator`, `LogicalDisplayMapper`, `DisplayControl`, `InputMethodManagerService`)
- `/system/framework/framework.jar` (`IDisplayManager`, `SemWifiDisplayConfig`, `RemoteDisplay`, `ISemInputDeviceManager`)
- `/system/framework/uibc_java.jar` (`com.samsung.android.wfd.WFDUibcManager`, `DeXMode`, `WFDMode`)
- `/system/priv-app/TouchWizHome_2017/TouchWizHome_2017.apk` (`[DMS_UI]WifiDisplayConnector`)
- `/system/lib64/libremotedisplay_wfd.so` (`android::WifiDisplaySource`, `android::TSPacketizer`)
- `/system/lib64/libsecuibc.so` &amp; `/system/lib64/libuibc.so` (`android::UIBCServerSession`, `android::UIBCInputInjector`, `android::HIDInputDevice`)

### 2.1 How One UI Activates Desktop Mode on a Wi-Fi Display
In `com.android.server.display.DisplayGroupAllocator`:
```java
public final boolean isDesktopModeSupportedOnDisplayLocked(LogicalDisplay logicalDisplay, int displayType) {
    if (!this.mCanDeviceEnterDesktopMode) return false;
    if (displayType == 1) return this.mCanDefaultDisplayEnterDesktopMode;
    if (displayType == 2 || displayType == 4
        || (displayType == 3 && (logicalDisplay.getDisplayInfoLocked().flags & 67108864) != 0)
        || (CoreRune.DW_SUPPORT_VIRTUAL_SECONDARY_DISPLAYS && displayType == 5)) {
        return logicalDisplay.mCanHostTasks;
    }
    return false;
}
```
And in `com.android.server.display.WifiDisplayAdapter.addDisplayDeviceLocked`:
```java
if (wifiDisplay.getMode() == 2) { // MODE_WIRELESS_DEX = 2
    flags = 67108864 | ((1048704 | flags) & (~64)); // Sets 0x04000000 (FLAG_WIRELESS_DEX)
}
```
A Wi-Fi Display (`Display.TYPE_WIFI = 3`) enters **Samsung DeX Desktop Mode** if and only if its `SemWifiDisplayConfig` carries `mode = 2` (`MODE_WIRELESS_DEX`). Passing `mode = 0` (`MODE_DEFAULT`) mirrors `Display 0` directly through the exact same hardware pipeline (**Phone Mirror mode**).

### 2.2 Bypassing Wi-Fi Direct (802.11 P2P) Using `CONNECTION_TYPE_AP = 2`
In `WifiDisplayAdapter.java`, Samsung's `WifiDisplayController` supports **`connectionType = 2` (`CONNECTION_TYPE_AP` — standard Wi-Fi LAN / infrastructure TCP/IP)** combined with either `mode = 2` (DeX) or `mode = 0` (Phone Mirror):
```java
if (config.getConnectionType() == 2 || config.getConnectionType() == 3) {
    mRemoteDisplayInterface = config.getIpAddress() + ":7236";
    wifiDisplay.setMode(config.getMode());
    mRemoteDisplay = RemoteDisplay.listen(mRemoteDisplayInterface, ...);
}
```
Because macOS locks out standard 802.11 Wi-Fi Direct P2P in favor of Apple AWDL, using `CONNECTION_TYPE_AP = 2` lets `libremotedisplay_wfd.so` (`WifiDisplaySource`) bind directly to `<phone_wifi_ip>:7236` (Wi-Fi LAN) or `127.0.0.1:7236` (wired USB-C tunnel) with zero P2P pairing required.

### 2.3 Dynamic Binder Transaction Resolution Across One UI 6 / 7 / 8 / 9
`IDisplayManager$Stub` transaction indices vary across One UI / Android releases. At startup, `Fold8DeXDaemon` dynamically resolves:
- `IDisplayManager$Stub.TRANSACTION_connectWifiDisplayWithConfig` (fallback `33` on One UI 8/9)
- `IDisplayManager$Stub.TRANSACTION_disconnectWifiDisplay` (fallback `15` on One UI 8/9)

And invokes `service call display <sTxConnectWifiDisplayWithConfig>` with the exact `SemWifiDisplayConfig.writeToParcel` layout:
1. `i32 1`: Non-null typed object marker (`SemWifiDisplayConfig`)
2. `s16 "02:11:22:33:44:55"`: `mP2pMacAddress`
3. `s16 "<listenIP>"`: `mIpAddress` (`<phone_wifi_ip>` for Wi-Fi LAN, `127.0.0.1` for USB-C)
4. `s16 "7236"`: `mPort`
5. `s16 "<sinkName>"`: `mDeviceName` (`"Samport DeX"` or `"Samport Mirror"`)
6. `i32 2`: `mConnectionType = 2` (`CONNECTION_TYPE_AP`)
7. `i32 0`: `mFlags = 0`
8. `i32 <wfdMode>`: `mMode` (`2` = DeX, `0` = Phone Mirror)
9. `i32 4` followed by `"initparams"` entries (`connection-type=2`, `mode=<wfdMode>`, `frequency=5180`, `high_resolution_mode=true`), `"getparams"` (`0`), and `"setparams"` (`0`)
10. `null`: `IWifiDisplayConnectionCallback`

Clean teardown calls `service call display <sTxDisconnectWifiDisplay>`.

---

## 3. WFD RTSP Handshake (TCP Port 7236)

Once the desktop connects as a TCP client to `<connectHost>:7236`, `libremotedisplay_wfd.so` executes the WFD RTSP state machine (`M1` through `M7`):

1. **M1 (`Source -> Sink`)**: `OPTIONS * RTSP/1.0` -> Sink replies `200 OK` with `Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER`.
2. **M2 (`Sink -> Source`)**: `OPTIONS * RTSP/1.0` with `Require: org.wfa.wfd1.0` -> Source replies `200 OK`.
3. **M3 (`Source -> Sink`)**: `GET_PARAMETER` requesting capabilities. Sink replies:
   ```http
   wfd_video_formats: 38 00 03 1f 0001ffff 0000ffff 0000ffff 00 0000 0000 00 none none
   wfd_audio_codecs: LPCM 00000002 00
   wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000 0 mode=play
   wfd_content_protection: none
   wfd_uibc_capability: input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB;port=none
   wfd_sec_screensharing: yes
   wfd_sec_portrait_display: disable
   wfd_sec_rotation: none
   wfd_sec_hw_rotation: none
   wfd_sec_framerate: 60
   ```
4. **M4 (`Source -> Sink`)**: `SET_PARAMETER` negotiates `RTP/AVP/TCP;unicast 19000 0 mode=play` (causing `WifiDisplaySource` to connect as a TCP client to desktop port `19000`) and reports the phone's UIBC TCP port (`port=4321`).
5. **M5 (`Source -> Sink`)**: `SET_PARAMETER` with `wfd_trigger_method: SETUP`.
6. **M6 (`Sink -> Source`)**: `SETUP rtsp://<phoneIP>/wfd1.0/streamid=0` with `Transport: RTP/AVP/TCP;unicast;client_port=19000`. Source connects to desktop port `19000` and returns `Session: <id>;timeout=30`; desktop connects to `uibcPort`.
7. **M7 (`Sink -> Source`)**: `PLAY rtsp://<phoneIP>/wfd1.0/streamid=0`. A dedicated RTSP keep-alive thread answers periodic `GET_PARAMETER` heartbeats with `200 OK` so the 30-second RTSP session never times out.

---

## 4. Media Demuxing: RTP-over-TCP (Port 19000) -> MPEG-TS -> Hardware Video & Audio

### 4.1 RFC 4571 Framing & RTP Header
Over TCP port `19000`, each packet follows **RFC 4571**:
- **2-byte Big-Endian length** `L`
- **12-byte RTP header** (Payload Type `33` = `MP2T`)
- **`L - 12` bytes of MPEG-TS payload** (`N × 188-byte` packets, typically `7 × 188 = 1316` bytes)

### 4.2 Video Track (MPEG-TS PID `0x1011` — 1080p60 H.264 Annex-B)
- `Fold8DeXDaemon` writes `/sdcard/Documents/wfd/wfdconfig.txt` (`1920×1080 @ 60fps`, `bitrate_min 20 Mbps`, `bitrate_init 28 Mbps`, `bitrate_max 36 Mbps`, `qp_min 10`, `qp_max 20`, `hdcp 0`).
- **PID `0x1011` (`4113`)** carries PES packets of H.264 Annex-B NAL units. On macOS, SPS (`7`) and PPS (`8`) construct a `CMVideoFormatDescription`, VCL slices (`1`/`5`) are converted to 4-byte AVCC framing, and `CMSampleBuffer` is submitted directly to `AVSampleBufferDisplayLayer` with `kCMSampleAttachmentKey_DisplayImmediately`.

### 4.3 Audio Track (MPEG-TS PID `0x1100` — WFD LPCM 48 kHz Stereo)
- **PID `0x1100` (`4352`)** carries PES packets (`00 00 01 BD`) containing a **4-byte WFD LPCM sub-header** (`a0 06 00 11`) followed by **`1920` bytes (10 ms) of 48 kHz 16-bit Big-Endian Signed Integer Stereo PCM**.
- On macOS, `LPCMAudioPlayer` streams these slices directly into `AudioQueueNewOutput` (`kLinearPCMFormatFlagIsBigEndian`). On Windows/Linux, `samport_desktop.py` byte-swaps to Little-Endian PCM and feeds `Qt6 QAudioSink` (`WASAPI` / `PipeWire` / `PulseAudio`).

---

## 5. UIBC Input Protocol (`libsecuibc.so`) & Virtual USB Keyboard

### 5.1 Generic Touch / Mouse Event (`inputCategory = 0`, `typeId = 0 / 1 / 2`)
14-byte packet:
```text
Offset  Size  Description
0       2     UIBC Header: 0x00 0x00 (Version=0, TimestampFlag=0, InputCategory=0 GENERIC)
2       2     Total Packet Length (Big-Endian UInt16 = 14)
4       1     Generic IE ID: 0 = Down, 1 = Up, 2 = Move (Hover or Drag)
5       2     Generic IE Payload Length (Big-Endian UInt16 = 6)
7       1     Number of Pointers = 1
8       1     Pointer ID = 0
9       2     X Coordinate (Big-Endian UInt16, 0..1919)
11      2     Y Coordinate (Big-Endian UInt16, 0..1079)
13      1     Zero Padding (0x00)
```
> **Auto-Unlock on DeX Start**: When Wireless DeX (`mode = 2`) starts while the phone is locked, sending a single UIBC tap at `(960, 540)` after 1.1s dismisses the standby prompt automatically.

### 5.2 Generic Key Event (`typeId = 3` KeyDown, `typeId = 4` KeyUp)
10-byte packet (`[0x00, 0x00, 0x00, 10, typeId, 0x00, 5, 0x00, keyHi, keyLo]`).

### 5.3 Virtual USB HID Keyboard (`"DeX keyboard"` via `/dev/uhid`) & Local IME Policy
- Immediately after connecting to UIBC, Samport sends an 18-byte `HIDC` (`inputCategory = 1`) USB Boot Keyboard Input Report packet:
  ```text
  [0x00, 0x01, 0x00, 18, 0x01 (USB), 0x00 (Keyboard), 0x00 (InputReport), 0x00, 0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0x00]
  ```
- `libsecuibc.so` registers a real kernel `/dev/uhid` device named **`"DeX keyboard"`**. Paired with `touch_keyboard = 1`, `keyboard_dex = 1`, and `show_ime_with_hard_keyboard = 0` (restored to `1` on disconnect), `InputMethodManagerService` keeps IME policy strictly local and never wakes `Display 0` or opens the on-screen soft keyboard.

### 5.4 Cursor-Anchored Smooth Scrolling & Pinch-to-Zoom
- Because Samsung's `DeXMode.java` ignores `(x, y)` in generic scroll packets (`ieId = 6 / 7`), `DeXInteractiveView` translates trackpad/wheel scroll events into cursor-anchored touch drags (`ACTION_DOWN` -> 12px touch-slop primer -> 120 Hz `ACTION_MOVE` -> `ACTION_UP`) so Android's native `OverScroller` fling triggers cleanly under the cursor.
- 2-finger trackpad magnification events map directly to `UIBC MultiTouch` (`numPointers = 2`).

---

## 6. Phone Mirror Mode (`mode = 0`): Frameless Hover UI, Hardware OLED Power-Off & Physical Touchscreen Lock

### 6.1 Edge-to-Edge Zero-Pillarbox Cropping & Floating Hover Titlebar (macOS)
- In `mode = 0`, `libremotedisplay_wfd.so` pillarboxes `Display 0` (`w × h`) inside the `1920 × 1080` stream with `pillarBox = (1920 - (w * 1080 / h)) / 2`.
- Samport queries `GET_PHONE_DISPLAY_SIZE`, locks window aspect ratio to `w : h`, expands `AVSampleBufferDisplayLayer` horizontally (`layerW = layerH * 16 / 9`, `masksToBounds = true`) to crop 100% of pillarbox bars, and maps UIBC touch coordinates relative to `displayLayer.frame` for 1:1 accuracy.
- On macOS, **Phone Mirror** uses a borderless transparent window containing `PhoneMirrorHoverRootView`:
  - The phone display sits inside a rounded bezel container (`cornerRadius = 22pt`) positioned below a dedicated **`34pt` transparent top slot**.
  - `PhoneMirrorHoverHeaderView` (`NSVisualEffectView` `.hudWindow`) stays hidden (`alpha = 0`) until the pointer enters the top edge hover zone, then animates cleanly into the `34pt` slot above the bezel using `CASpringAnimation` — displaying the 3 native traffic light buttons (and `Cover | Inner` pill on foldables) with **0% overlap over the Android status bar**.
  - On flat Samsung devices (`sIsFoldableDevice == 0`), the `Cover | Inner` pill is automatically hidden.

### 6.2 Hardware Physical AMOLED Power-Off (`POWER_MODE_OFF = 0`)
- Standard Android sleep (`KEYCODE_SLEEP`) puts `PowerManagerService` to sleep, stopping `SurfaceFlinger` frames and displaying the Keyguard lock screen.
- Instead, `Fold8DeXDaemon` acquires physical display tokens via `com.android.server.display.DisplayControl` (`/system/framework/services.jar`, Android 15–17) with an automatic fallback to `android.view.SurfaceControl.getPhysicalDisplayIds()` (Android 14 / One UI 6.1), and calls:
  ```java
  SurfaceControl.setDisplayPowerMode(physicalDisplayToken, 0); // POWER_MODE_OFF = 0
  ```
- Physical AMOLED panels power down completely (**0 nits, pitch-black**) while logical `Display 0` stays awake in `SurfaceFlinger` (`svc power stayon true`) and `WifiDisplaySource` streams at 60fps.

### 6.3 Hardware Physical Touchscreen Digitizer Lock (`SemInputDeviceManagerService`)
- Even with OLED panels in `POWER_MODE_OFF (0)`, Android's physical I2C/SPI touchscreens (`sec_touchscreen` / `sec_touchscreen2`) remain active unless explicitly disabled, allowing accidental finger taps on the black phone glass.
- `Fold8DeXDaemon` binds `SemInputDeviceManagerService` (`com.samsung.android.hardware.secinputdev.ISemInputDeviceManager`) and calls:
  ```java
  // Disable physical touch digitizers during Phone Mirror (FORCE_OFF = 21)
  semInputDeviceManager.setTspEnabled(1 /* DEVID_DEFAULT_TSP */, 21, false);
  if (sIsFoldableDevice == 1) {
      semInputDeviceManager.setTspEnabled(2 /* DEVID_EXTRA_TSP */, 21, false);
  }
  ```
- Because this powers down only the physical TSP hardware controllers (not Android `InputFlinger` or `uinput`), **Mac WFD UIBC virtual touch (`Smart View input device`) continues working at 100%** while touching the phone glass registers zero events.
- **Multi-Layer Touch Safety Recovery**:
  1. **Fold-Aware Restore**: On `STOP_WFD_DEX`, switching to DeX, or `RESTORE_PHONE_SCREEN`, the daemon resets any virtual `device_state` override, powers panels back to `POWER_MODE_NORMAL (2)`, reads the actual hinge state (`FOLD_STATE` in `SemInputDeviceManagerService`), and calls `setTspEnabled(activeDevId, 22 /* FORCE_ON */, false)` only on the currently open screen.
  2. **Session Generation Guard (`sWfdSessionGeneration`)**: Every `START_WFD_DEX`, `STOP_WFD_DEX`, and `RESTORE_PHONE_SCREEN` increments an atomic session generation counter so delayed audio/power stabilization ticks (`scheduleWfdAudioUnmute`) immediately abort if a session was stopped quickly.
  3. **Daemon Startup Failsafe (`ensurePhysicalTouchNotStuckOff`)**: If the daemon ever restarts while the phone is awake and both physical TSPs read `0`, it immediately restores `POWER_MODE_NORMAL (2)` and `FORCE_ON (22)`.

### 6.4 Full-Scale 0 dB `r_submix` Audio in Phone Mirror
- In `mode = 0`, Samsung's `DesktopModeHelper` defaults to `l_dex_key;path=none`, scaling `r_submix` by speaker volume.
- `Fold8DeXDaemon` calls `AudioSystem.setParameters("screen_state=on")`, `SemAudioSystem.setPolicyParameters("l_dex_key;path=dex")`, `IAudioService.forceRemoteSubmixFullVolume(true, token)`, and sets `STREAM_MUSIC` on `AUDIO_DEVICE_OUT_REMOTE_SUBMIX` (`25`) to `15/15`, restoring the user's original speaker volume on `STOP_WFD_DEX`.

---

## 7. Automatic Wireless (Wi-Fi LAN) ↔ Wired (USB-C) Transport

- **Pure Wi-Fi LAN Mode (Zero ADB)**: When no USB cable is plugged in, `SamportApp.swift` discovers the phone over UDP `:7238` (`MAC_DISCOVER` -> `FOLD8_APK_HERE:<ip>:<hasPerm>:<daemonAlive>:<active>`) or pings cached `<phoneIP>:7240` directly, then opens `WFDSinkSession(useWifiLAN: true)` directly against `<phoneIP>:7240` (`START_WFD_DEX`, with a 6-second receive timeout) and connects RTSP to `<phoneIP>:7236`. If the daemon isn't running yet (e.g. post-reboot), it falls back to `MAC_REQUEST_START` on UDP `:7238` so `Samport.apk` bootstraps it automatically.
- **Wired USB-C Tunnel**: When a physical USB-C data cable is detected, RTSP (`7236`), RTP-over-TCP (`19000`), UIBC, and Daemon TCP (`7240`) tunnel over `127.0.0.1` via USB-C.
- **Live Hot-Plug &amp; Hot-Unplug Handover**: Plugging or unplugging USB-C mid-session migrates the live session seamlessly between USB-C and Wi-Fi LAN while preserving window geometry.

---

## 8. TCP `:7240` Protocol, Continuity Suite & Zero-Fork Thermal Architecture

`Fold8DeXDaemon` runs persistently in RAM under `uid = 2000` (`com.android.shell`), listening on **UDP `0.0.0.0:7239`** and **TCP `0.0.0.0:7240`**.

### 8.1 TCP `:7240` Binary & Text Sub-Protocols
Every TCP connection to `:7240` begins with a 4-byte ASCII magic header:

| Magic | Direction | Purpose |
| :--- | :--- | :--- |
| `CMD\n` | Bidirectional | Line-delimited control protocol (`PING`, `START_WFD_DEX`, `STOP_WFD_DEX`, `SET_FOLD_SCREEN`, `GET_PHONE_DISPLAY_SIZE`, `GET_DEVICE_INFO`, `GET_CONTINUITY_STATE`, `SET_CLIP`, `GET_CLIP`, `PASTE_CLIP`, `COPY_CLIP`, `CUT_CLIP`, `SELECT_ALL`, `UNDO`, `REDO`, `COMMIT_TEXT`, `KEYEVENT`, `RIGHT_CLICK`, `MOUSE_HOVER`, `MOUSE_SCROLL`, `PUSH_NOTIF`, `PUSH_HANDOFF_URL`, `TOGGLE_HOTSPOT`, `SET_DND`, `RING_PHONE`, `MEDIA_CTRL`, `CALL_ACTION`, `OPEN_URL`, `GET_BROWSER_URL`, `OPEN_APP`). |
| `INPT` | Desktop -> Phone | Persistent `TCP_NODELAY` 17-byte binary mouse stream (`[type:1B, nx:4B, ny:4B, vx:4B, vy:4B]`): `1 = ACTION_HOVER_MOVE` (60 Hz pointer hover), `2 = ACTION_SCROLL` (consistent physical mouse wheel scrolling via `AXIS_VSCROLL`/`AXIS_HSCROLL`, `SOURCE_MOUSE`), `3 = BUTTON_SECONDARY` right-click. |
| `FILE` | Desktop -> Phone | Drag-and-Drop file streaming (`nameLen(4B)` + `nameUtf8` + `fileSize(8B)` + raw bytes -> `/sdcard/Download/<name>` + MediaScanner broadcast). |
| `SCRN` | Phone -> Desktop | 1-Click lossless PNG screenshot (`screencap -p -d <displayId>`) returned as `OKIM` + `len(4B)` + raw PNG bytes. |
| `GIMG` | Phone -> Desktop | Pulls latest phone screenshot/camera photo directly to Desktop Clipboard (`OKIM` + `len(4B)` + image bytes). |
| `PIMG` | Desktop -> Phone | Pastes Desktop Clipboard PNG/TIFF image into `/sdcard/Pictures/Samport/` and indexes it in Gallery. |
| `SICO` | APK -> Daemon | `SamportNotificationService` uploads rendered Android app launcher icon PNGs (`pkgLen` + `pkg` + `pngLen` + `pngBytes`) into the daemon's in-memory `sAppIconCache` (up to 80 packages). |
| `GICO` | Phone -> Desktop | Desktop fetches the cached real Android app icon PNG by package name and attaches it as a `UNNotificationAttachment` to macOS native notifications (`UNUserNotificationCenter`). |

### 8.2 Native Notification Sync & Auto-OTP Pipeline
1. `SamportNotificationService` (`NotificationListenerService`, auto-granted via `cmd notification allow_listener`) receives `onNotificationPosted`.
2. It uploads the source app's rendered launcher icon PNG once via `SICO`, formats the payload (`pkg|appName|title|body|otp`), and queues it via `PUSH_NOTIF:`.
3. On macOS, `SamportApp.swift` fetches the real app icon via `GICO`, writes it to a temporary PNG attachment, and delivers a single unified native **`UNUserNotificationCenter`** notification (iPhone-Mirroring title/subtitle/body hierarchy; clicking the notification sends `OPEN_APP:<base64Pkg>` to launch that app on the phone).
4. If an OTP code (4–8 digits matched against OTP/verification keywords) is detected, Samport automatically copies the OTP straight to the desktop clipboard.

### 8.3 Zero-Fork Thermal & Battery Engineering (`0.0%` Idle CPU)
Earlier prototypes polled Android state by spawning `dumpsys` child shells every few seconds, which could warm the phone during idle periods. `Fold8DeXDaemon` eliminates shell-fork overhead:
- **Battery % &amp; Charging**: Read directly from `/sys/class/power_supply/battery/capacity` and `/sys/class/power_supply/battery/status` via Java `FileReader` (0 forks, <0.1 ms).
- **DND, Call Ringing &amp; Media Active State**: Read in-process via cached Binder reflection handles (`INotificationManager.getZenMode()`, `ITelecomService.isRinging()`, `IAudioService.isMusicActive()`).
- **On-Demand Media Metadata**: `dumpsys media_session` is queried **only** while audio is actively playing (`isMusicActive() == true`) and throttled to once every 10 seconds (or immediately after a `MEDIA_CTRL` button press).
- **12-Second Idle Sleep**: When no desktop client has polled `GET_CONTINUITY_STATE` within the last 15 seconds, the monitor thread backs off to a 12-second sleep (`0.0%` idle CPU on both `com.fold8.dex` and `Fold8DeXDaemon`).
- **Zero macOS ADB Polling Storm**: `SamportApp.swift` checks USB cable presence via lightweight `adb devices` only when idle and avoids repeated Python controller subprocess polls.

---

## 9. Cross-Platform Desktop Clients

Because 100% of the Galaxy side (`Samport.apk` + `fold8-dex-daemon.jar`) communicates over standard TCP/UDP sockets (`RTSP :7236`, `RTP-over-TCP :19000`, `UIBC`, `UDP :7237/:7238/:7239`, `TCP :7240`), the Android stack is completely OS-agnostic:

1. **macOS Native Client (`macos/SamportApp.swift`)**:
   - **UI &amp; Input**: `AppKit` (`NSWindow`, `PhoneMirrorHoverRootView`, `PhoneMirrorHoverHeaderView`, `NSTextInputClient`, `NSStatusItem`, `UNUserNotificationCenter`, live `EN`/`VI` localization).
   - **Video**: Apple `VideoToolbox` / `CMVideoFormatDescription` / `AVSampleBufferDisplayLayer`.
   - **Audio**: Apple `AudioToolbox` (`AudioQueueNewOutput`, 48 kHz 16-bit Big-Endian Stereo LPCM).
2. **Windows &amp; Linux Native Client (`desktop/samport_desktop.py`)**:
   - **UI &amp; Input**: `PySide6` (`Qt6` `QMainWindow`, `QSystemTrayIcon`, `QInputMethodEvent` for Vietnamese/Unicode IME, `QGuiApplication.clipboard()`, Explorer/File Manager drag-and-drop).
   - **Video**: `PyAV` (`FFmpeg` `av.CodecContext.create("h264", "r")` with `SLICE` multi-threading) with zero-pillarbox rendering in `QPainter`.
   - **Audio**: `PySide6.QtMultimedia.QAudioSink` (`WASAPI` on Windows, `PipeWire`/`PulseAudio` on Linux) with real-time Big-Endian -> Little-Endian LPCM conversion.
   - **CI &amp; Packaging**: `desktop/build_windows.bat`, `desktop/build_linux.sh`, and `.github/workflows/build_cross_platform.yml` build standalone executables bundled with `Samport.apk` and `fold8-dex-daemon.jar`.
