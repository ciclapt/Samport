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

### 5.3 Generic Scroll Event (`typeId = 8` Vertical, `typeId = 9` Horizontal)
10-byte packet:
```text
Offset  Size  Description
0       2     UIBC Header: 0x00 0x00
2       2     Total Packet Length (Big-Endian UInt16 = 10)
4       1     Generic IE ID (8 = Vertical Scroll, 9 = Horizontal Scroll)
5       2     Generic IE Payload Length (Big-Endian UInt16 = 2)
7       2     Scroll Amount (Big-Endian Signed Int16)
9       1     Zero Padding (0x00)
```
*(Note: Right-click in Samsung DeX is triggered either via Android `KEYCODE_BACK` (`4`) or a 2-finger UIBC multi-touch tap).*
