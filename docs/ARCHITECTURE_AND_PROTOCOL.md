# Samport — Technical Architecture & One UI 9 Wireless DeX Protocol Specification

This document details the reverse engineering of Samsung's **One UI 9.0 (Android 17)** native Wireless DeX / Wi-Fi Display stack on the **Galaxy Z Fold8 (`SM-F971B`)** and the architecture of **Samport**.

---

## 1. Why Legacy "DeX on PC" & Overlay Tricks Fail or Degrade on One UI 9

### 1.1 Removal of Legacy `DeXonPC`
On older Samsung firmware (One UI 3–6), wired/wireless DeX for PC relied on `DeXonPC.apk` (`com.sec.android.app.dexonpc`) and the `/system/bin/ss_conn_daemon2` USB gadget daemon (`/dev/android_ssusbcon`).
By inspecting the One UI 9 firmware on `SM-F971B`:
- `SEC_FLOATING_FEATURE_COMMON_CONFIG_DEX_MODE` is set to `standalone,dual,wireless,newdex` (`dexforpc` is removed).
- `com.sec.android.app.dexonpc` is completely absent from `/system`, `/product`, and `/priv-app`.
- Although `SemWifiDisplayConfig` still retains a legacy `CONNECTION_TYPE_USB = 3` (`setUsbConnection`), calling it on One UI 9 enters a half-initialized state in `WifiDisplayController` where `disconnect()` fails to reset `mRemoteDisplayConnected`, wedging `DisplayManagerService` until reboot.

### 1.2 Why `overlay_display_devices` + `scrcpy` Is Suboptimal
Using `settings put global overlay_display_devices 1920x1080/160` creates a developer simulated display (`Display.TYPE_OVERLAY = 4`) rather than a native Wireless DeX display (`Display.TYPE_WIFI = 3`), which:
1. Leaves an unremovable simulated display window on the phone's primary screen or breaks foldable screen transitions.
2. Requires `scrcpy` running continuously over an active ADB session.
3. Does not use Samsung's hardware WFD MPEG-TS muxer, LPCM audio router, or UIBC input channel.

---

## 2. Reverse Engineering One UI 9's Native Wireless DeX Stack

We extracted and decompiled the following system components from the Galaxy Z Fold8 (`SM-F971B`, Android 17 / One UI 9.0):
- `/system/framework/services.jar` (`DisplayManagerService`, `WifiDisplayAdapter`, `WifiDisplayController`, `DisplayGroupAllocator`, `LogicalDisplayMapper`, `AdbService`, `AdbDebuggingManager`)
- `/system/framework/framework.jar` (`IDisplayManager`, `SemWifiDisplayConfig`, `RemoteDisplay`)
- `/system/framework/uibc_java.jar` (`com.samsung.android.wfd.WFDUibcManager`)
- `/system/priv-app/TouchWizHome_2017/TouchWizHome_2017.apk` (`ar.c0` — `[DMS_UI]WifiDisplayConnector`, `com.sec.android.desktopmode.ble.BleAdvertiserService`)
- `/system/priv-app/SmartMirroring/SmartMirroring.apk` (`a5.o`, `a5.l`, `a5.n`, `a5.j0`)
- `/system/lib64/libremotedisplay_wfd.so` (`android::WifiDisplaySource`, `android::TSPacketizer`)
- `/system/lib64/libsecuibc.so` & `/system/lib64/libuibc.so` (`android::UIBCServerSession`, `android::UIBCInputInjector`)

### 2.1 How One UI 9 Activates Desktop Mode on a Wi-Fi Display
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
Thus, a Wi-Fi Display (`Display.TYPE_WIFI = 3`) enters **Samsung DeX Desktop Mode** if and only if its `SemWifiDisplayConfig` has `mode = 2` (`MODE_WIRELESS_DEX`).

### 2.2 Bypassing Wi-Fi Direct (802.11 P2P) Using `CONNECTION_TYPE_AP = 2`
In `TouchWizHome_2017.apk` (`ar.c0`), the phone's built-in Wireless DeX UI hardcodes Wi-Fi Direct P2P:
```java
SemWifiDisplayConfig.Builder mode = new SemWifiDisplayConfig.Builder()
    .setP2pConnection(deviceMac) // connectionType = 1 (Wi-Fi Direct P2P)
    .setMode(2);                 // MODE_WIRELESS_DEX = 2
```
Because macOS locks out standard 802.11 Wi-Fi Direct P2P in favor of Apple AWDL, a Mac cannot appear in an 802.11 P2P scan without external hardware.

However, in `WifiDisplayAdapter.java` (lines 640–666), Samsung's `WifiDisplayController` also supports **`connectionType = 2` (`CONNECTION_TYPE_AP` — standard Wi-Fi LAN / infrastructure mode)** combined with **`mode = 2` (`MODE_WIRELESS_DEX`)**:
```java
if (config.getConnectionType() == 2 || config.getConnectionType() == 3) {
    mRemoteDisplayInterface = config.getIpAddress() + ":7236";
    wifiDisplay.setMode(config.getMode()); // mode = 2 -> Wireless DeX!
    mRemoteDisplay = RemoteDisplay.listen(mRemoteDisplayInterface, ...);
}
```
When `connectWifiDisplayWithConfig` (Transaction `33` on `IDisplayManager`) is called with:
- `connectionType = 2` (`CONNECTION_TYPE_AP`)
- `ipAddress = <phone_wifi_ip>` (or `127.0.0.1` for USB tunnel)
- `port = "7236"`
- `mode = 2` (`MODE_WIRELESS_DEX`)

The phone's native `libremotedisplay_wfd.so` (`WifiDisplaySource`) immediately opens an RTSP TCP server on `<ipAddress>:7236` and waits for the Sink (our Mac) to connect!

### 2.3 Exact Binder Parcel for `IDisplayManager.connectWifiDisplayWithConfig` (Transaction 33)
From `SemWifiDisplayConfig.writeToParcel(Parcel)`:
1. `i32 1`: Non-null typed object marker (`SemWifiDisplayConfig`)
2. `s16 "02:11:22:33:44:55"`: `mP2pMacAddress`
3. `s16 "<listenIP>"`: `mIpAddress`
4. `s16 "7236"`: `mPort`
5. `s16 "MacBook DeX"`: `mDeviceName`
6. `i32 2`: `mConnectionType = 2` (`CONNECTION_TYPE_AP`)
7. `i32 0`: `mFlags = 0`
8. `i32 2`: `mMode = 2` (`MODE_WIRELESS_DEX`)
9. `i32 2` followed by `"initparams"` key-value entries (`connection-type=2`, `mode=2`), `"getparams"` (`0`), and `"setparams"` (`0`)
10. `null`: `IWifiDisplayConnectionCallback`

To cleanly tear down the session, call Transaction `15` (`IDisplayManager.disconnectWifiDisplay`):
```bash
service call display 15
```

---

## 3. WFD RTSP Handshake (TCP Port 7236)

Once the Mac connects as a TCP client to `<phoneIP>:7236`, `libremotedisplay_wfd.so` initiates the Wi-Fi Display RTSP state machine (`M1` through `M7`):

1. **M1 (`Source -> Sink`)**:
   `OPTIONS * RTSP/1.0`
   - **Sink Reply**: `RTSP/1.0 200 OK` with `Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER`
2. **M2 (`Sink -> Source`)**:
   `OPTIONS * RTSP/1.0` with `Require: org.wfa.wfd1.0`
   - **Source Reply**: `RTSP/1.0 200 OK`
3. **M3 (`Source -> Sink`)**:
   `GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0` requesting capabilities (`wfd_video_formats`, `wfd_audio_codecs`, `wfd_uibc_capability`, `wfd_sec_framerate`, etc.).
   - **Sink Reply**:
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
4. **M4 (`Source -> Sink`)**:
   `SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0`
   - Note that Samsung passes `wfd_client_rtp_ports: RTP/AVP/TCP;interleaved` in M3/M4 when `connectionType == 2`. When the Sink replies with `RTP/AVP/TCP;unicast 19000 0 mode=play`, `WifiDisplaySource` switches to **direct TCP RTP streaming** and connects as a TCP client to the Mac's port `19000`!
   - Also provides the phone's UIBC TCP port in `wfd_uibc_capability: ...;port=4321`.
5. **M5 (`Source -> Sink`)**:
   `SET_PARAMETER` with `wfd_trigger_method: SETUP`
6. **M6 (`Sink -> Source`)**:
   `SETUP rtsp://<phoneIP>/wfd1.0/streamid=0 RTSP/1.0` with `Transport: RTP/AVP/TCP;unicast;client_port=19000`
   - At this point, the phone establishes a TCP connection to the Mac's port `19000` and returns `200 OK` with `Session: <sessionID>;timeout=30`.
   - The Mac also connects as a TCP client to the phone's `uibcPort` (typically `4321`).
7. **M7 (`Sink -> Source`)**:
   `PLAY rtsp://<phoneIP>/wfd1.0/streamid=0 RTSP/1.0`
   - Streaming begins immediately!
   - A dedicated RTSP keep-alive thread responds `RTSP/1.0 200 OK` to periodic `GET_PARAMETER` liveness checks from the phone so the 30-second RTSP session timeout never triggers.

---

## 4. Media Demuxing: RTP-over-TCP (Port 19000) -> MPEG-TS -> VideoToolbox & CoreAudio

### 4.1 RFC 4571 Framing & RTP Header
Over TCP port `19000`, each RTP packet is framed per **RFC 4571**:
- **2-byte Big-Endian length** `L`
- **12-byte RTP header** (Payload Type `33` = `MP2T`)
- **`L - 12` bytes of MPEG-TS payload** (consisting of `N × 188-byte` MPEG Transport Stream packets, typically `7 × 188 = 1316` bytes per RTP packet).

### 4.2 Video Track (MPEG-TS PID `0x1011` — H.264 Annex-B)
- **PID `0x1011` (`4113`)** carries PES packets of **1920×1080 @ 60fps H.264** video.
- `Samport` accumulates PES payloads until the next `payload_unit_start_indicator` (`PUSI = 1`), strips the PES header (`00 00 01 E0 ...`), splits Annex-B NAL units (`00 00 01` / `00 00 00 01`), extracts SPS (`nalType == 7`) and PPS (`nalType == 8`) to construct a `CMVideoFormatDescription`, converts VCL slices (`nalType == 1` or `5`) to 4-byte length-prefixed AVCC format, and enqueues the `CMSampleBuffer` with `kCMSampleAttachmentKey_DisplayImmediately` onto `AVSampleBufferDisplayLayer`.

### 4.3 Audio Track (MPEG-TS PID `0x1100` — WFD LPCM 48 kHz Stereo)
By disassembling `WifiDisplaySource::makeAudioFormatBody` (`0x123150`) and `TSPacketizer::packetize` (`0x113930`) in `libremotedisplay_wfd.so`:
- When the Sink advertises `wfd_audio_codecs: LPCM 00000002 00` in RTSP M3, the phone mutes its built-in speakers and routes all system/DeX audio into MPEG-TS **PID `0x1100` (`4352`)** (`stream_type = 0x83`).
- Each PES packet on PID `0x1100` contains a standard PES header (`00 00 01 BD`), followed by a **4-byte Wi-Fi Display LPCM sub-header** (`a0 06 00 11`), followed by **`1920` bytes (10 ms) of 48,000 Hz, 16-bit Big-Endian Signed Integer Stereo PCM** (`480 frames × 2 channels × 2 bytes = 1920 bytes`).
- `LPCMAudioPlayer` in `SamportApp.swift` feeds these 1920-byte slices directly into a macOS `AudioQueueNewOutput` configured with `kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsBigEndian | kLinearPCMFormatFlagIsPacked` at `48000.0` Hz.

---

## 5. UIBC Input Protocol (`libsecuibc.so`)

By disassembling `android::UIBCServerSession::processInputEvent` (`0x26820`) and `UIBCInputInjector` in `libsecuibc.so`, we recovered the exact binary packet layouts expected by Samsung's UIBC server:

### 5.1 Generic Touch / Mouse Event (`inputCategory = 0`, `typeId = 0 / 1 / 2`)
14-byte packet:
```text
Offset  Size  Description
0       2     UIBC Header: 0x00 0x00 (Version=0, TimestampFlag=0, InputCategory=0 GENERIC)
2       2     Total Packet Length (Big-Endian UInt16 = 14)
4       1     Generic IE ID:
                0 = Left Touch / Mouse Down
                1 = Left Touch / Mouse Up
                2 = Touch / Mouse Move (Hover or Drag)
5       2     Generic IE Payload Length (Big-Endian UInt16 = 6)
7       1     Number of Pointers = 1
8       1     Pointer ID = 0
9       2     X Coordinate (Big-Endian UInt16, 0..1919)
11      2     Y Coordinate (Big-Endian UInt16, 0..1079)
13      1     Zero Padding (0x00)
```
> **Auto-Unlock on Start**: When Wireless DeX starts while the phone is locked, DeX displays a *"Unlock your phone to use Samsung DeX"* prompt on the external display. Sending a single UIBC touch tap at `(960, 540)` (`action=0` followed 45 ms later by `action=1`) dismisses this prompt automatically.

### 5.2 Generic Key Event (`typeId = 3` KeyDown, `typeId = 4` KeyUp)
10-byte packet:
```text
Offset  Size  Description
0       2     UIBC Header: 0x00 0x00
2       2     Total Packet Length (Big-Endian UInt16 = 10)
4       1     Generic IE ID (3 = Key Down, 4 = Key Up)
5       2     Generic IE Payload Length (Big-Endian UInt16 = 5)
7       1     Reserved (0x00)
8       2     ASCII / X11 KeySym Code 1 (Big-Endian UInt16)
```
*(In `libsecuibc.so`, `simKeyEvent` allocates an internal buffer and copies `length + 4` bytes; a 10-byte total packet with payload length 5 matches Samsung's key parser cleanly).*

### 5.3 Virtual USB HID Keyboard (`"DeX keyboard"` via `/dev/uhid`) & Local DeX IME Policy
By decompiling `InputMethodManagerService.startInputUncheckedLocked()` in `/system/framework/services.jar` (`jadx-imms-raw`) and disassembling `android::ParseHID::processHIDC_InputReport` (`0x42aa0`) and `android::HIDInputDevice::setReportDescriptor` (`0x41cc8`) in `libsecuibc.so`:
1. **Why the Phone Screen Wakes Up on Text Focus by Default**:
   When an editor on the Wireless DeX display (`displayId = r9`, `(display.getFlags() & 131072) != 0`) starts input, `InputMethodManagerService` checks `Settings.Global.getInt(cr, "touch_keyboard", 0)`:
   - If `touch_keyboard == 0`, it calls `windowManagerService.setDisplayImePolicy(dexDisplayId, 1)` (`DISPLAY_IME_POLICY_FALLBACK_DISPLAY`), which forces Samsung HoneyBoard IME onto **Display 0 (the phone's physical screen)** and acquires a screen-bright wakelock that wakes up the phone display every time you click a text field or type.
   - If `touch_keyboard == 1`, it calls `windowManagerService.setDisplayImePolicy(dexDisplayId, 0)` (`DISPLAY_IME_POLICY_LOCAL`), keeping IME policy strictly on the DeX display so Display 0 is never targeted or woken up.
2. **Registering `"DeX keyboard"` via `HIDC` (`inputCategory = 1`)**:
   - Generic UIBC key events (`inputCategory = 0`) are injected by `DeXMode.java` with `deviceId = 0` (`VIRTUAL_KEYBOARD`), so Android believes no physical hardware keyboard is connected.
   - However, `libsecuibc.so` embeds a complete `/dev/uhid` driver (`android::HIDInputDevice`) with a built-in 63-byte USB Boot Keyboard Report Descriptor at `0x48032`.
   - Immediately upon connecting to the UIBC TCP port, `Samport` sends an 18-byte `HIDC` USB Keyboard Input Report packet:
     ```text
     [0x00, 0x01, 0x00, 18, 0x01 (USB), 0x00 (Keyboard), 0x00 (InputReport), 0x00, 0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0x00]
     ```
   - This causes `libsecuibc.so` to register a real kernel `/dev/uhid` hardware keyboard named **`"DeX keyboard"`**. Combined with `touch_keyboard = 1`, `keyboard_dex = 1`, and `show_ime_with_hard_keyboard = 0` (automatically restored to `1` when DeX stops), the phone screen stays completely off and no soft keyboard pops up while typing from your Mac.

### 5.4 Smooth 2-Finger Trackpad & Mouse Wheel Scrolling
In `DeXMode.java` (`uibc_java.jar`), `mDexUibcFingerEnabled` defaults to `true` on One UI 9.0, and generic UIBC scroll packets (`ieId = 6 / 7`) do not carry `(x, y)` coordinates — instead, they read `this.mTouchPointerForScroll`, which is only updated when a touch event is sent.
To ensure scrolling always targets the exact window under the mouse cursor with native 60fps smoothness:
- `DeXInteractiveView.scrollWheel(with:)` anchors at the current cursor location `dexCoordinates(for: event)` and translates 2-finger trackpad scroll deltas into a cursor-anchored touch drag (`ACTION_DOWN` -> 12px touch-slop primer `ACTION_MOVE` -> 120Hz `ACTION_MOVE` stream -> `ACTION_UP`), automatically wrapping around if a long scroll nears the screen border and releasing on `event.phase == .ended` so Android's native `OverScroller` inertial fling physics take over smoothly.

---

## 6. Automatic Wireless (Wi-Fi LAN) ↔ Wired (USB-C Cable) Handover

- **Pre-Launch Detection**: Both `Samport.app` (`detectPhysicalUSBCableSerial()`) and `Samport.apk` (`FOLD8_QUERY_USB` -> `MAC_USB_STATUS:1`) detect whether a physical USB-C data cable is connected between the Galaxy phone and the MacBook.
  - **No Cable**: Streams wirelessly over Wi-Fi LAN (`<phoneIP>:7236` RTSP + `:19000` RTP-over-TCP).
  - **USB-C Cable Connected**: Tunnels RTSP (`7236`), RTP-over-TCP (`19000`), UIBC, and Daemon TCP (`7240`) over `127.0.0.1` through the physical USB-C cable with zero Wi-Fi traffic and near-zero latency.
- **Live Mid-Session Hot-Plug & Hot-Unplug**:
  - Plugging in a USB-C cable while DeX is running wirelessly automatically migrates the live session to the wired USB-C tunnel within ~2 seconds while preserving the macOS DeX window's position and size.
  - Unplugging the USB-C cable while DeX is running in wired mode automatically hands the session back over to Wireless DeX over Wi-Fi LAN.

---

## 7. Universal Clipboard, Native Vietnamese IME (`NSTextInputClient`) & Drag-and-Drop File Transfer (TCP `:7240`)

Inside `Fold8DeXDaemon.java` (running persistently in RAM under `uid = 2000` / `com.android.shell`), `Samport` caches reflection handles to `android.content.IClipboard`, `android.hardware.display.DisplayManagerGlobal`, and `android.hardware.input.InputManagerGlobal`, and listens on **UDP `0.0.0.0:7239`** and **TCP `0.0.0.0:7240`**:

1. **2-Way Universal Clipboard & macOS Command (`⌘`) Shortcuts**:
   - Because `Fold8DeXDaemon` runs as `Process.SHELL_UID` (`2000`, `"com.android.shell"`), Android's `ClipboardService` exempts it from background clipboard read restrictions.
   - Pressing **`Cmd+V`** on Mac sends `PASTE_CLIP:<base64Utf8>` over TCP `:7240`, which sets the Android clipboard via `IClipboard.setPrimaryClip` and injects `KEYCODE_PASTE (279)` onto the active DeX `displayId` in <1 ms.
   - Pressing **`Cmd+C`** / **`Cmd+X`** on Mac sends `COPY_CLIP` / `CUT_CLIP`, which injects `KEYCODE_COPY (278)` / `KEYCODE_CUT (277)` on the DeX display, reads the resulting `IClipboard.getPrimaryClip`, and populates macOS's `NSPasteboard.general`. Switching focus away from the DeX window (`windowDidResignKey`) also auto-syncs any new phone clipboard text to macOS.
   - Pressing **`Cmd+A`**, **`Cmd+Z`**, and **`Cmd+Shift+Z`** injects `Ctrl+A`, `Ctrl+Z`, and `Ctrl+Shift+Z` (`META_CTRL_ON | META_CTRL_LEFT_ON = 0x3000`) directly onto the DeX display.
2. **Native Vietnamese (Telex / VNI / OpenKey / EVKey) & Unicode Input**:
   - `DeXInteractiveView` conforms to macOS `NSTextInputClient` and runs a real-time longest-common-prefix diff (`syncMarkedDiffToDeX`) across `setMarkedText` and `insertText`.
   - Single ASCII characters are sent directly over UIBC, while accented Vietnamese updates (e.g. `"tie"` -> `"tiê"` = `deleteCount: 1, append: "ê"`) are dispatched sequentially on a serial queue via `COMMIT_TEXT:<deleteCount>:<base64Utf8>`. `Fold8DeXDaemon` automatically saves and restores the user's previous clipboard around each `COMMIT_TEXT` operation.
3. **Finder Drag-and-Drop File Transfer (`FILE` Protocol on TCP `:7240`)**:
   - Dropping any file(s) from macOS Finder onto `DeXInteractiveView` streams `"FILE" + nameLen(4B BE) + fileNameUtf8 + fileSize(8B BE) + rawFileBytes` over TCP `:7240` (over USB-C tunnel when wired, or Wi-Fi LAN when wireless) directly into `/sdcard/Download/<fileName>` and triggers `android.intent.action.MEDIA_SCANNER_SCAN_FILE`.

---

## 8. Dual-Engine Mode: Samsung DeX (`mode = 2`) & Phone Mirror (`mode = 0`, iPhone Mirroring Style)

By reverse engineering `com.samsung.android.wfd.WFDMode` and `com.samsung.android.wfd.ConnectionMode` in `/system/framework/uibc_java.jar`, we discovered that the exact same `IDisplayManager` Transaction 33 (`connectWifiDisplayWithConfig`) supports two distinct hardware WFD modes over `connectionType = 2` (Wi-Fi LAN or USB-C Tunnel):

1. **Samsung DeX Mode (`mode = 2`, `DeXMode.java`)**:
   - Allocates a dedicated `1920 × 1080` virtual desktop display (`FLAG_WIRELESS_DEX = 0x04000000`) while `Display 0` (the physical phone screen) remains completely independent and off.
2. **Phone Mirror Mode (`mode = 0`, `WFDMode.java` — iPhone Mirroring Style)**:
   - Mirrors the phone's primary screen (`Display 0`) directly through the hardware `libremotedisplay_wfd.so` 60fps H.264 encoder + 48 kHz LPCM audio muxer + UIBC input channel, allowing you to use mobile-only apps or apps that block external secondary displays inside DeX.
   - **Zero-Pillarbox Edge-to-Edge Window Cropping & Exact UIBC Coordinate Mapping**:
     - When `mode = 0` is active, `libremotedisplay_wfd.so` encodes `Display 0` (`mPrimaryDisplayWidth × mPrimaryDisplayHeight`, e.g., `1248 × 1972` on the folded Fold8 cover screen or `2448 × 1848` on the unfolded inner screen) centered inside a `1920 × 1080` H.264 frame with pillarbox bars of width `pillarBox = (1920 - (w * 1080 / h)) / 2`.
     - In `WFDMode.java` (lines 385–392), Samsung's UIBC touch handler maps incoming `(0..1919, 0..1079)` WFD coordinates back onto `Display 0` by subtracting `pillarBox` and dividing by `realWidth = (w * 1080) / h`.
     - `DeXInteractiveView` queries `GET_PHONE_DISPLAY_SIZE` from `Fold8DeXDaemon`, locks the macOS window's aspect ratio to `w : h` (`468 × 740` when folded portrait, `860 × 649` when unfolded), expands `AVSampleBufferDisplayLayer` horizontally to `layerW = layerH * (1920 / 1080)` with `masksToBounds = true` to crop 100% of the black pillarbox bars, and computes UIBC touch/scroll/pinch coordinates relative to `displayLayer.frame` for 1-to-1 pixel accuracy.
   - **1-Click Virtual Fold Cover / Inner Screen Switcher (`SET_FOLD_SCREEN:INNER` / `OUTER` via `cmd device_state`) & Dynamic Fold Morphing**:
     - On the Galaxy Z Fold8 (`SM-F971B`), `LogicalDisplayMapper` maps `Display 0` to the Outer Cover Screen (`1248 × 1972`, physical display `4630947123231501204`) in `DeviceState 0 (CLOSED)` and to the Inner Main Tablet Screen (`2448 × 1848`, physical display `4630947004648141459`) in `DeviceState 3 (OPENED)`.
     - Clicking **`Màn trong` (`Inner`)** or **`Màn ngoài` (`Cover`)** in the macOS Phone Mirror window's titlebar (`NSTitlebarAccessoryViewController`) or launcher sends `SET_FOLD_SCREEN:INNER` (`cmd device_state state 3`) or `SET_FOLD_SCREEN:OUTER` (`cmd device_state state 0`) to `Fold8DeXDaemon`, switching `Display 0` between `1248 × 1972` and `2448 × 1848` while the Fold8 stays physically folded closed on the desk (automatically reset via `cmd device_state state reset` on disconnect).
   - **Hardware Physical AMOLED Screen Power-Off (`POWER_MODE_OFF = 0`, iPhone Mirroring Style) & Full-Scale `r_submix` Audio**:
     - On Android, locking the device with the Power key (`KEYCODE_SLEEP`) puts `PowerManagerService` to sleep and displays the Keyguard Lock Screen on `Display 0`. Instead, `Fold8DeXDaemon` loads `com.android.server.display.DisplayControl` from `/system/framework/services.jar` (`libandroid_servers.so`), retrieves the physical display tokens (`getPhysicalDisplayIds()` -> `getPhysicalDisplayToken(id)`), and calls `SurfaceControl.setDisplayPowerMode(token, 0)` (`POWER_MODE_OFF = 0`). This powers down the physical AMOLED panels completely (**100% black, 0 nits, just like iPhone Mirroring**) while `PowerManagerService`, `SurfaceFlinger`, and `WifiDisplaySource` continue compositing `Display 0` at 60fps. On `STOP_WFD_DEX`, `SurfaceControl.setDisplayPowerMode(token, 2)` (`POWER_MODE_NORMAL = 2`) restores the physical panels immediately.
     - During Phone Mirror mode (`mode = 0`), Samsung's `DesktopModeHelper` defaults to `l_dex_key;path=none` (`stv_smart_view_music`), which scales `r_submix` gain by the phone's `STREAM_MUSIC` speaker volume (muting WFD audio to `-inf dB` if the phone speaker was muted) and disables `r_submix` (`AHAL_Module: updateScreenState: r_submix: 0`) if `Display 0` times out.
     - `Fold8DeXDaemon` prevents both issues by keeping logical `Display 0` awake with `svc power stayon true` while the physical AMOLED panel is in `POWER_MODE_OFF (0)`, calling `AudioSystem.setParameters("screen_state=on")` and `SemAudioSystem.setPolicyParameters("l_dex_key;path=dex")`, invoking `IAudioService.forceRemoteSubmixFullVolume(true, token)`, and setting `STREAM_MUSIC` (`remote_submix` device `25`) to full digital scale `15/15` (restoring the user's original speaker volume and display power mode on `STOP_WFD_DEX`).

---

## 9. Cross-Platform Architecture: macOS (`SamportApp.swift`), Windows & Linux (`desktop/samport_desktop.py`)

Because 100% of the Galaxy phone side (`Samport.apk` + `fold8-dex-daemon.jar`) communicates over standard TCP/UDP sockets (`RTSP :7236`, `RTP-over-TCP :19000`, `UIBC`, `UDP :7237/:7238/:7239`, `TCP :7240`), the Android stack is completely OS-agnostic.

On the desktop side, **Samport** provides two native clients sharing the exact same protocol state machines and minimalist UI:

1. **macOS Native Client (`macos/SamportApp.swift`)**:
   - **UI & Input**: `AppKit` (`NSWindow`, `NSView`, `NSTitlebarAccessoryViewController`, `NSTextInputClient`).
   - **Video**: Apple `VideoToolbox` / `CMVideoFormatDescription` / `AVSampleBufferDisplayLayer` (`kCMSampleAttachmentKey_DisplayImmediately`).
   - **Audio**: Apple `AudioToolbox` (`AudioQueueNewOutput`, 48 kHz 16-bit Big-Endian Signed Integer Stereo LPCM).
2. **Windows & Linux Native Desktop Client (`desktop/samport_desktop.py`)**:
   - **UI & Input**: `PySide6` (`Qt6` `QMainWindow`, `QWidget`, `QInputMethodEvent` for Vietnamese/Unicode IME, `QGuiApplication.clipboard()` for 2-way Universal Clipboard, and `dragEnterEvent`/`dropEvent` for Explorer/File Manager drag-and-drop file transfer).
   - **Video**: `PyAV` (`FFmpeg` `av.CodecContext.create("h264", "r")` with `SLICE` multi-threading) decoding Annex-B H.264 NAL units from MPEG-TS PID `0x1011` and rendering with zero-pillarbox cropping in `QPainter`.
   - **Audio**: `PySide6.QtMultimedia.QAudioSink` (backed by **WASAPI** on Windows 10/11 and **PipeWire / PulseAudio** on Linux), byte-swapping the 16-bit Big-Endian WFD LPCM slices from MPEG-TS PID `0x1100` to 16-bit Little-Endian PCM in real time.
   - **Standalone Packaging**: `desktop/build_windows.bat` and `desktop/build_linux.sh` package the client alongside `Samport.apk` and `fold8-dex-daemon.jar` into single-file executables (`Samport.exe` and `Samport-Linux-x86_64`) via PyInstaller, automatically replicated in CI via `.github/workflows/build_cross_platform.yml`.
