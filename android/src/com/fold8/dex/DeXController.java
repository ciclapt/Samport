package com.fold8.dex;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class DeXController {
    public static final int MAC_UDP_PORT = 7237;
    public static final int APK_UDP_PORT = 7238;
    public static final int LOCAL_DAEMON_PORT = 7239;
    private static final String PREFS_NAME = "fold8_dex_prefs";
    private static final String KEY_MAC_IP = "mac_ip";
    private static final String KEY_REMOTE_WAKE = "remote_wake_enabled";
    private static final String KEY_REMOTE_READY = "remote_ready";
    private static final String KEY_DEX_ACTIVE = "dex_active";
    private static final String KEY_WFD_MODE = "wfd_mode"; // 2 = Samsung DeX, 0 = Phone Mirror
    private static final String KEY_FOLD_INNER = "fold_inner_screen"; // false = Cover (OUTER), true = Inner (INNER)

    public interface StatusCallback {
        void onLog(String message);
        void onStateChanged(boolean isActive, String statusText);
    }

    public interface DaemonReadyCallback {
        void onResult(boolean readyVerified, boolean needsUsbSetup, String message);
    }

    public static boolean isVi() {
        try {
            String lang = java.util.Locale.getDefault().getLanguage();
            return lang != null && lang.toLowerCase().startsWith("vi");
        } catch (Throwable e) {
            return false;
        }
    }

    public static String tr(String vi, String en) {
        return isVi() ? vi : en;
    }

    public static boolean hasWriteSecureSettings(Context context) {
        return context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                == PackageManager.PERMISSION_GRANTED;
    }

    public static void applyDeXKeyboardPolicy(Context context, boolean dexActive) {
        if (!hasWriteSecureSettings(context)) return;
        try {
            ContentResolver cr = context.getContentResolver();
            if (dexActive) {
                // Keep IME routed to the DeX display (LOCAL policy = 0) instead of Display 0 (Phone screen)
                // so focusing a text field or typing in DeX never wakes the phone screen or pops up the soft keyboard.
                Settings.Global.putInt(cr, "touch_keyboard", 1);
                Settings.Global.putInt(cr, "keyboard_dex", 1);
                Settings.Secure.putInt(cr, "show_ime_with_hard_keyboard", 0);
            } else {
                Settings.Secure.putInt(cr, "show_ime_with_hard_keyboard", 1);
            }
        } catch (Throwable ignored) {}
    }

    public static String getSavedMacIP(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_MAC_IP, "");
    }

    public static void saveMacIP(Context context, String macIP) {
        if (macIP == null || macIP.trim().isEmpty()) return;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MAC_IP, macIP.trim())
                .apply();
    }

    public static boolean isRemoteWakeEnabled(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_REMOTE_WAKE, true);
    }

    public static void setRemoteWakeEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_REMOTE_WAKE, enabled)
                .apply();
    }

    public static boolean isRemoteReady(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_REMOTE_READY, false);
    }

    public static void setRemoteReady(Context context, boolean ready) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_REMOTE_READY, ready)
                .apply();
    }

    public static boolean syncRemoteConfigToDaemonSync(Context context) {
        int ready = isRemoteReady(context) ? 1 : 0;
        int mode = getSelectedWfdMode(context);
        String resp = sendLocalDaemonCommand("SET_REMOTE_CONFIG:" + ready + ":" + mode, 1200);
        return resp != null && resp.startsWith("OK:REMOTE_CONFIG:");
    }

    public static void syncRemoteConfigToDaemon(final Context context) {
        final Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            syncRemoteConfigToDaemonSync(appCtx);
        }, "SamportSyncRemoteConfig").start();
    }

    /**
     * Passively opens temporary Wireless ADB TLS port (using permanent WRITE_SECURE_SETTINGS)
     * so Mac/PC can restart Fold8DeXDaemon after a reboot or daemon exit.
     * NEVER initiates a remote WFD session on its own.
     */
    public static String openWirelessBootstrapIfPermitted(Context context) {
        if (!hasWriteSecureSettings(context)) {
            return "ERR:NO_PERM";
        }
        String phoneIP = getWifiIpAddress(context);
        if (phoneIP.isEmpty()) {
            return "ERR:NO_WIFI";
        }
        try {
            ContentResolver cr = context.getContentResolver();
            Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L);
            Settings.Global.putInt(cr, "adb_enabled", 1);
            Settings.Global.putInt(cr, "adb_wifi_enabled", 0);
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
            int tlsPort = discoverLocalAdbTlsPort(context, 3800);
            return "OK:BOOTSTRAP:" + phoneIP + ":" + tlsPort;
        } catch (Throwable e) {
            return "ERR:BOOTSTRAP:" + e.getMessage();
        }
    }

    /**
     * Verifies Fold8DeXDaemon is alive & ACKs SET_REMOTE_CONFIG:1:<mode> before marking the phone Ready.
     * If the daemon is absent, attempts passive wireless daemon bootstrap (asking Mac/PC to restart daemon ONLY,
     * never initiating WFD). If still unreachable, leaves Ready=false and reports clear setup guidance.
     */
    public static void ensureDaemonAndMarkReadyAsync(final Context context, final DaemonReadyCallback cb) {
        final Context appCtx = context.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final int mode = getSelectedWfdMode(appCtx);
        final String modeName = (mode == 0) ? "Mirror" : "DeX";
        new Thread(() -> {
            // Fast path: daemon already running
            String ack = sendLocalDaemonCommand("SET_REMOTE_CONFIG:1:" + mode, 1200);
            if (ack != null && ack.startsWith("OK:REMOTE_CONFIG:")) {
                setRemoteReady(appCtx, true);
                DeXBridgeService.startIfEnabled(appCtx);
                logPhoneAction("READY", "User tapped Start -> Daemon ACKed Ready (" + modeName + ")");
                DeXBridgeService.notifyTileUpdate(appCtx);
                if (cb != null) mainHandler.post(() -> cb.onResult(true, false, ""));
                return;
            }

            // Daemon absent: attempt passive wireless bootstrap if WRITE_SECURE_SETTINGS is granted
            if (!hasWriteSecureSettings(appCtx)) {
                setRemoteReady(appCtx, false);
                DeXBridgeService.notifyTileUpdate(appCtx);
                String msg = tr(
                        "Cần cắm cáp USB 1 lần vào máy tính để kích hoạt dịch vụ",
                        "Connect USB once to activate phone service");
                if (cb != null) mainHandler.post(() -> cb.onResult(false, true, msg));
                return;
            }

            String bootRes = openWirelessBootstrapIfPermitted(appCtx);
            if (bootRes.startsWith("OK:BOOTSTRAP:")) {
                String[] parts = bootRes.split(":");
                String phoneIP = (parts.length >= 3) ? parts[2] : getWifiIpAddress(appCtx);
                String tlsPort = (parts.length >= 4) ? parts[3] : "0";
                // Passive bootstrap request: Mac/PC restarts Fold8DeXDaemon ONLY (never auto-starts WFD!)
                sendUdpToMac(appCtx, "FOLD8_NEED_DAEMON_BOOTSTRAP:" + phoneIP + ":" + tlsPort);

                long deadline = System.currentTimeMillis() + 6500L;
                while (System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(400); } catch (InterruptedException ignored) {}
                    String retryAck = sendLocalDaemonCommand("SET_REMOTE_CONFIG:1:" + mode, 900);
                    if (retryAck != null && retryAck.startsWith("OK:REMOTE_CONFIG:")) {
                        try {
                            Settings.Global.putInt(appCtx.getContentResolver(), "adb_wifi_enabled", 0);
                        } catch (Throwable ignored) {}
                        setRemoteReady(appCtx, true);
                        DeXBridgeService.startIfEnabled(appCtx);
                        logPhoneAction("READY", "Passive wireless bootstrap succeeded -> Daemon ACKed Ready (" + modeName + ")");
                        DeXBridgeService.notifyTileUpdate(appCtx);
                        if (cb != null) mainHandler.post(() -> cb.onResult(true, false, ""));
                        return;
                    }
                }
                try {
                    Settings.Global.putInt(appCtx.getContentResolver(), "adb_wifi_enabled", 0);
                } catch (Throwable ignored) {}
            }

            // Still unreachable -> DO NOT falsely display Ready!
            setRemoteReady(appCtx, false);
            DeXBridgeService.notifyTileUpdate(appCtx);
            String errMsg = tr(
                    "Dịch vụ nền chưa chạy — cắm cáp USB 1 lần hoặc mở Samport trên máy tính rồi thử lại",
                    "Phone service offline — connect USB once or open Samport on PC, then retry");
            if (cb != null) mainHandler.post(() -> cb.onResult(false, true, errMsg));
        }, "SamportEnsureDaemonReady").start();
    }

    public static void logPhoneAction(final String category, final String message) {
        if (message == null || message.isEmpty()) return;
        final String safeCat = (category != null && !category.isEmpty()) ? category.replace(":", "_") : "APP";
        final String safeMsg = message.replace('\n', ' ').replace('\r', ' ');
        new Thread(() -> {
            sendLocalDaemonCommand("LOG_ACTION:" + safeCat + ":" + safeMsg, 600);
        }, "SamportLogAction").start();
    }

    public static boolean isDeXMarkedActive(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DEX_ACTIVE, false);
    }

    public static void setDeXMarkedActive(Context context, boolean active) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEX_ACTIVE, active)
                .apply();
    }

    public static int getSelectedWfdMode(Context context) {
        int m = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_WFD_MODE, 2);
        return (m == 0) ? 0 : 2;
    }

    public static void setSelectedWfdMode(Context context, int mode) {
        int normalized = (mode == 0) ? 0 : 2;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_WFD_MODE, normalized)
                .apply();
    }

    public static boolean isFoldInnerScreenSelected(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_FOLD_INNER, false);
    }

    public static void setFoldInnerScreenSelected(Context context, boolean inner) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FOLD_INNER, inner)
                .apply();
    }

    public static String getWifiIpAddress(Context context) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return (ip & 0xFF) + "." + ((ip >> 8) & 0xFF) + "." + ((ip >> 16) & 0xFF) + "." + ((ip >> 24) & 0xFF);
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface nif = en.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (!name.startsWith("wlan") && !name.startsWith("swlan")) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static boolean isLocalDaemonAlive() {
        String resp = sendLocalDaemonCommand("PING", 350);
        return resp != null && resp.startsWith("PONG");
    }

    public static boolean isMacUsbCableConnected(Context context) {
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setBroadcast(true);
            sock.setSoTimeout(160);
            List<byte[]> pairingKeys = SamportCrypto.loadPairingKeys(context);
            List<byte[]> payloads = sealForPairedComputers(pairingKeys, "FOLD8_QUERY_USB");
            if (payloads.isEmpty()) return false;
            List<InetAddress> targets = new ArrayList<>();
            String savedMac = getSavedMacIP(context);
            if (!savedMac.isEmpty()) {
                try { targets.add(InetAddress.getByName(savedMac)); } catch (Throwable ignored) {}
            }
            try { targets.add(InetAddress.getByName("255.255.255.255")); } catch (Throwable ignored) {}
            try {
                Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                while (en != null && en.hasMoreElements()) {
                    NetworkInterface nif = en.nextElement();
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        InetAddress bcast = ia.getBroadcast();
                        if (bcast != null) targets.add(bcast);
                    }
                }
            } catch (Throwable ignored) {}

            for (InetAddress target : targets) {
                for (byte[] data : payloads) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(data, data.length, target, MAC_UDP_PORT);
                        sock.send(pkt);
                    } catch (Throwable ignored) {}
                }
            }

            byte[] buf = new byte[2048];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            sock.receive(resp);
            String sealedReply = new String(resp.getData(), 0, resp.getLength(), StandardCharsets.UTF_8).trim();
            SamportCrypto.Opened opened = SamportCrypto.open(pairingKeys, sealedReply, SamportCrypto.DIR_TO_PHONE);
            if (opened == null || opened.message == null) return false;
            String reply = opened.message.trim();
            String senderIP = resp.getAddress().getHostAddress();
            if (senderIP != null && !senderIP.isEmpty() && !"127.0.0.1".equals(senderIP)) {
                saveMacIP(context, senderIP);
            }
            return "MAC_USB_STATUS:1".equals(reply);
        } catch (Throwable e) {
            return false;
        }
    }

    public static String sendLocalDaemonCommand(String cmd, int timeoutMs) {
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(timeoutMs);
            byte[] data = cmd.getBytes(StandardCharsets.UTF_8);
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            DatagramPacket pkt = new DatagramPacket(data, data.length, localhost, LOCAL_DAEMON_PORT);
            sock.send(pkt);
            byte[] buf = new byte[1024];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            sock.receive(resp);
            return new String(resp.getData(), 0, resp.getLength(), StandardCharsets.UTF_8).trim();
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Seals a message once per paired computer. Phone-to-computer UDP goes to the saved address
     * and to broadcast addresses, so it is always encrypted and authenticated (SamportCrypto);
     * with no paired computer nothing is sent.
     */
    private static List<byte[]> sealForPairedComputers(List<byte[]> keys, String message) {
        List<byte[]> out = new ArrayList<>();
        for (byte[] key : keys) {
            String sealed = SamportCrypto.seal(key, message, SamportCrypto.DIR_TO_DESKTOP);
            if (sealed != null) out.add(sealed.getBytes(StandardCharsets.UTF_8));
        }
        return out;
    }

    public static void sendUdpToMac(Context context, String payload) {
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setBroadcast(true);
            List<byte[]> payloads = sealForPairedComputers(SamportCrypto.loadPairingKeys(context), payload);
            if (payloads.isEmpty()) return;
            List<InetAddress> targets = new ArrayList<>();
            String savedMac = getSavedMacIP(context);
            if (!savedMac.isEmpty()) {
                try { targets.add(InetAddress.getByName(savedMac)); } catch (Throwable ignored) {}
            }
            try { targets.add(InetAddress.getByName("255.255.255.255")); } catch (Throwable ignored) {}

            try {
                Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                while (en != null && en.hasMoreElements()) {
                    NetworkInterface nif = en.nextElement();
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        InetAddress bcast = ia.getBroadcast();
                        if (bcast != null) {
                            targets.add(bcast);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // Send 3 times with short spacing for UDP reliability over Wi-Fi
            for (int round = 0; round < 3; round++) {
                for (InetAddress target : targets) {
                    for (byte[] data : payloads) {
                        try {
                            DatagramPacket pkt = new DatagramPacket(data, data.length, target, MAC_UDP_PORT);
                            sock.send(pkt);
                        } catch (Throwable ignored) {}
                    }
                }
                if (round < 2) {
                    try { Thread.sleep(60); } catch (InterruptedException ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void startDeXAsync(final Context context, final StatusCallback cb) {
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String phoneIP = getWifiIpAddress(context);
            if (phoneIP.isEmpty()) {
                postState(mainHandler, cb, false, "Chưa kết nối Wi-Fi");
                postLog(mainHandler, cb, "[Lỗi] Không tìm thấy IP Wi-Fi của Fold8. Hãy bật Wi-Fi cùng mạng với MacBook.");
                return;
            }

            // Apply DeX keyboard policy immediately via WRITE_SECURE_SETTINGS so the phone screen
            // never wakes up or shows the soft keyboard when typing on Mac.
            applyDeXKeyboardPolicy(context, true);

            // Fast path: UID 2000 local daemon is already alive in memory
            if (isLocalDaemonAlive()) {
                int wfdMode = getSelectedWfdMode(context);
                String foldArg = (wfdMode == 0) ? (isFoldInnerScreenSelected(context) ? ":INNER" : ":OUTER") : "";
                boolean useUsbCable = isMacUsbCableConnected(context);
                String targetListenIP = useUsbCable ? "127.0.0.1" : phoneIP;
                postLog(mainHandler, cb, "[+] Daemon nội bộ (UID 2000) đang hoạt động. Kích hoạt mode=" + wfdMode + " (" + (useUsbCable ? "Có dây USB-C" : "Không dây Wi-Fi") + ")...");
                String res = sendLocalDaemonCommand("START_WFD_DEX:" + targetListenIP + ":" + wfdMode + foldArg, 3500);
                postLog(mainHandler, cb, "[+] Kết quả kích hoạt trên máy: " + res);
                setDeXMarkedActive(context, true);
                if (useUsbCable) {
                    sendUdpToMac(context, "FOLD8_WFD_USB_READY:" + phoneIP + ":7236:" + wfdMode);
                    postState(mainHandler, cb, true, wfdMode == 0
                            ? tr("Đang chiếu màn hình Fold8 (USB-C)", "Phone Mirror Active (USB-C)")
                            : tr("Đang phát Samsung DeX (USB-C)", "Samsung DeX Active (USB-C)"));
                } else {
                    sendUdpToMac(context, "FOLD8_WFD_READY:" + phoneIP + ":7236:" + wfdMode);
                    postState(mainHandler, cb, true, wfdMode == 0
                            ? tr("Đang chiếu màn hình Fold8", "Phone Mirror Active")
                            : tr("Đang phát Samsung DeX", "Samsung DeX Active"));
                }
                DeXBridgeService.notifyTileUpdate(context);
                return;
            }

            // Post-reboot path: use permanent WRITE_SECURE_SETTINGS permission to open Wireless Bridge
            if (!hasWriteSecureSettings(context)) {
                postState(mainHandler, cb, false, "Thiếu quyền WRITE_SECURE_SETTINGS");
                postLog(mainHandler, cb, "[!] Chưa được cấp quyền WRITE_SECURE_SETTINGS (chỉ cần cấp 1 lần qua Mac).");
                return;
            }

            try {
                postLog(mainHandler, cb, "[*] Máy vừa khởi động lại (Daemon chưa chạy). Đang mở cầu nối không dây tạm thời bằng WRITE_SECURE_SETTINGS...");
                ContentResolver cr = context.getContentResolver();
                Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L);
                Settings.Global.putInt(cr, "adb_enabled", 1);
                // Toggle adb_wifi_enabled off then on to guarantee a fresh mDNS broadcast
                Settings.Global.putInt(cr, "adb_wifi_enabled", 0);
                try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                Settings.Global.putInt(cr, "adb_wifi_enabled", 1);

                postLog(mainHandler, cb, "[*] Đang lấy cổng TLS nội bộ qua NsdManager...");
                int tlsPort = discoverLocalAdbTlsPort(context, 4000);
                if (tlsPort > 0) {
                    postLog(mainHandler, cb, "[+] Đã lấy được cổng cầu nối: " + phoneIP + ":" + tlsPort + ". Đang gửi tín hiệu sang MacBook...");
                } else {
                    postLog(mainHandler, cb, "[*] Đang gửi tín hiệu để MacBook tự quét Bonjour mDNS...");
                }

                setDeXMarkedActive(context, true);
                sendUdpToMac(context, "FOLD8_NEED_BOOTSTRAP:" + phoneIP + ":" + tlsPort);
                postState(mainHandler, cb, true, "Đã gọi MacBook khởi chạy DeX (" + phoneIP + ")");
                DeXBridgeService.notifyTileUpdate(context);
            } catch (Throwable e) {
                postState(mainHandler, cb, false, "Lỗi: " + e.getMessage());
                postLog(mainHandler, cb, "[Lỗi] " + e.toString());
            }
        }, "Fold8DeXStartThread").start();
    }

    public static void stopDeXAsync(final Context context, final StatusCallback cb) {
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String phoneIP = getWifiIpAddress(context);
            postLog(mainHandler, cb, "[*] Đang ngắt kết nối Samsung DeX...");

            if (isLocalDaemonAlive()) {
                String res = sendLocalDaemonCommand("STOP_WFD_DEX", 1500);
                postLog(mainHandler, cb, "[+] Đã ngắt màn hình Wireless DeX trên Fold8: " + res);
            }

            if (!phoneIP.isEmpty()) {
                sendUdpToMac(context, "FOLD8_STOP_DEX:" + phoneIP);
            }

            if (hasWriteSecureSettings(context)) {
                try {
                    applyDeXKeyboardPolicy(context, false);
                    Settings.Global.putInt(context.getContentResolver(), "adb_wifi_enabled", 0);
                    postLog(mainHandler, cb, "[+] Đã tắt hoàn toàn Gỡ lỗi không dây (adb_wifi_enabled = 0).");
                } catch (Throwable ignored) {}
            }

            setDeXMarkedActive(context, false);
            postState(mainHandler, cb, false, "Đã tắt Samsung DeX");
            DeXBridgeService.notifyTileUpdate(context);
        }, "Fold8DeXStopThread").start();
    }

    private static int discoverLocalAdbTlsPort(Context context, long timeoutMs) {
        final NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return 0;

        final AtomicInteger foundPort = new AtomicInteger(0);
        final CountDownLatch latch = new CountDownLatch(1);
        final String phoneIP = getWifiIpAddress(context);

        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                latch.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {}

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                nsd.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                    @Override
                    public void onServiceResolved(NsdServiceInfo info) {
                        InetAddress host = info.getHost();
                        int port = info.getPort();
                        if (port > 0 && host != null) {
                            String hostAddr = host.getHostAddress();
                            if (phoneIP.equals(hostAddr) || "127.0.0.1".equals(hostAddr) || foundPort.get() == 0) {
                                foundPort.set(port);
                                latch.countDown();
                            }
                        }
                    }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        try {
            nsd.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        } finally {
            try { nsd.stopServiceDiscovery(listener); } catch (Throwable ignored) {}
        }
        return foundPort.get();
    }

    private static void postLog(Handler h, StatusCallback cb, String msg) {
        if (cb == null) return;
        h.post(() -> cb.onLog(msg));
    }

    private static void postState(Handler h, StatusCallback cb, boolean active, String status) {
        if (cb == null) return;
        h.post(() -> cb.onStateChanged(active, status));
    }
}
