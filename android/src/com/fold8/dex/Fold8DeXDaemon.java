package com.fold8.dex;

import android.content.ClipData;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight UID 2000 (shell) local & LAN daemon:
 * - UDP 0.0.0.0:7239: Instantaneous DeX trigger/stop, Universal Clipboard sync,
 *   macOS Command shortcuts (Cmd+A/C/V/X/Z), and real-time Vietnamese Unicode text commit.
 * - TCP 0.0.0.0:7240: Drag-and-Drop file transfer receiver (-> /sdcard/Download/) + TCP command channel.
 */
public final class Fold8DeXDaemon {
    public static final int DAEMON_PORT = 7239;
    public static final int TCP_PORT = 7240;
    private static final int FLAG_EXTERNAL_DESKTOP_WINDOWING = 131072;
    private static final int META_CTRL_MASK = 0x3000; // META_CTRL_ON (0x1000) | META_CTRL_LEFT_ON (0x2000)
    private static final int META_CTRL_SHIFT_MASK = 0x3041; // Ctrl + Shift

    private static volatile Object sInputManager;
    private static volatile Method sInjectInputEventMethod;
    private static volatile Method sKeyEventObtainMethod;
    private static volatile Method sKeyEventSetDisplayIdMethod;
    private static volatile Object sDisplayManagerGlobal;
    private static volatile Method sGetDisplayIdsMethod;
    private static volatile Method sGetDisplayInfoMethod;
    private static volatile Field sDisplayInfoFlagsField;
    private static volatile Field sDisplayInfoLogicalWidthField;
    private static volatile Field sDisplayInfoLogicalHeightField;
    private static volatile Field sDisplayInfoRotationField;
    private static volatile Object sClipboardService;
    private static volatile Object sAudioService;
    private static volatile IBinder sAudioBinderToken = new android.os.Binder();
    private static volatile Method sGetPhysicalDisplayIdsMethod;
    private static volatile Method sGetPhysicalDisplayTokenMethod;
    private static volatile Method sSetDisplayPowerModeMethod;
    private static volatile Object sSemInputDeviceManager;
    private static volatile Method sSemSetTspEnabledMethod;
    private static volatile Method sSemGetDeviceEnabledMethod;
    private static volatile Object sSemDevDefaultTsp;
    private static volatile Object sSemDevExtraTsp;
    private static volatile boolean sPhysicalTouchDisabled = false;
    private static volatile int sSavedDefaultTspEnabled = -1;
    private static volatile int sSavedExtraTspEnabled = -1;
    private static volatile long sWfdSessionGeneration = 0L;
    private static volatile long sTouchGrabGeneration = 0L;
    private static volatile int sActiveWfdMode = -1; // -1 = inactive, 0 = Mirror, 2 = DeX
    private static volatile boolean sMirrorCurtainActive = false;
    private static volatile boolean sPhysicalOledToggledOff = false;
    private static volatile boolean sCurtainBtnPressed = false;
    private static volatile SurfaceControl sCurtainSurfaceControl = null;
    private static volatile int sCurtainWidth = 0;
    private static volatile int sCurtainHeight = 0;
    private static final ConcurrentHashMap<String, byte[]> sCurtainPngCache = new ConcurrentHashMap<>();
    private static final Object sCurtainLock = new Object();
    private static final Object sTouchGrabLock = new Object();
    private static final List<FileInputStream> sGrabbedTouchStreams = new ArrayList<>();
    private static final List<TouchDeviceSpec> sPhysicalTouchDevices = new ArrayList<>();
    private static final List<String> sPowerKeyDevices = new ArrayList<>();
    private static volatile int sSavedMusicVolume = -1;
    private static volatile boolean sDeviceStateOverridden = false;
    private static volatile boolean sOriginalSettingsSaved = false;
    private static volatile int sOrigShowImeWithHardKeyboard = -1;
    private static volatile int sOrigStayOnWhilePluggedIn = -1;
    private static volatile RandomAccessFile sInstanceLockRaf = null;
    private static volatile FileLock sInstanceFileLock = null;
    private static volatile long sDaemonStartUptimeMs = 0L;
    private static volatile Object sPowerManagerService = null;
    private static volatile Method sIsInteractiveMethod = null;
    private static volatile Method sUserActivityMethod = null;
    private static volatile int sUserActivityArity = 0;
    private static volatile Object sStatusBarService = null;
    private static volatile Method sStatusBarDisableMethod = null;
    private static final IBinder sStatusBarToken = new android.os.Binder();
    private static volatile boolean sStatusBarDisabled = false;
    private static volatile long sLastUserActivityPokeMs = 0L;
    private static final int MOTION_FLAG_FROM_WFD = 0x08000000;

    private static final class TouchDeviceSpec {
        final String path;
        final String name;
        final int maxX;
        final int maxY;
        TouchDeviceSpec(String path, String name, int maxX, int maxY) {
            this.path = path;
            this.name = (name != null) ? name : "";
            this.maxX = maxX > 0 ? maxX : 4095;
            this.maxY = maxY > 0 ? maxY : 4095;
        }
    }

    // Samport Continuity Suite volatile telemetry & queues
    private static volatile int sBatteryPct = -1;
    private static volatile int sIsCharging = 0;
    private static volatile int sDndActive = 0;
    private static volatile int sHotspotActive = 0;
    private static volatile int sCallState = 0; // 0 = IDLE, 1 = RINGING, 2 = OFFHOOK
    private static volatile String sCallerNumber = "";
    private static volatile String sMediaTitle = "";
    private static volatile String sMediaArtist = "";
    private static volatile int sMediaPlaying = 0;
    private static volatile String sPendingNotifPayload = "";
    private static volatile String sPendingHandoffUrlB64 = "";
    private static volatile boolean sIsRingingFindPhone = false;
    private static volatile String sDeviceName = "Samsung Galaxy";
    private static volatile int sIsFoldableDevice = 0;
    private static volatile int sTxConnectWifiDisplayWithConfig = 33;
    private static volatile int sTxDisconnectWifiDisplay = 15;
    private static volatile Object sDisplayManagerService;
    private static volatile Object sNotificationManager;
    private static volatile Object sTelecomService;
    private static volatile Object sBatteryPropertiesRegistrar;
    private static volatile Method sBatteryGetPropertyMethod;
    private static volatile Class<?> sBatteryPropertyClass;
    private static volatile Method sBatteryPropertyGetLongMethod;
    private static volatile long sLastBatteryDumpsysTime = 0L;
    private static volatile long sLastClientPollTime = 0L;
    private static volatile long sLastMediaShellPollTime = 0L;
    // Passive phone-ready state + native Android Keyguard watcher + persistent audit logger
    private static volatile int sRemoteReady = 0; // 0 = Not Ready, 1 = Ready (user tapped Start on phone)
    private static volatile int sPreferredWfdMode = 2; // 2 = DeX, 0 = Mirror (controlled on phone)
    private static volatile Object sWindowManagerService;
    private static volatile Method sIsKeyguardLockedMethod;
    private static final Object sLogLock = new Object();
    private static final Object sQueueLock = new Object();
    private static final ConcurrentHashMap<String, byte[]> sAppIconCache = new ConcurrentHashMap<>();
    private static final Pattern URL_EXTRACT_PATTERN = Pattern.compile("(https?://[^\\s\"'<>]+)");

    public static void main(String[] args) {
        if (!acquireSingleInstanceLock()) {
            System.out.println("[Fold8DeXDaemon] Another instance is already running; exiting cleanly.");
            System.exit(0);
            return;
        }
        sDaemonStartUptimeMs = SystemClock.elapsedRealtime();
        installLifecycleHooks();
        System.out.println("[Fold8DeXDaemon] Starting on UDP :" + DAEMON_PORT + " and TCP :" + TCP_PORT + " (pid=" + android.os.Process.myPid() + ")");
        loadPersistedRemoteConfig();
        logAction("DAEMON", "Fold8DeXDaemon started (pid=" + android.os.Process.myPid()
                + ", ready=" + sRemoteReady + ", mode=" + (sPreferredWfdMode == 0 ? "Mirror" : "DeX") + ")");
        initReflectionHandles();
        initDeviceProfile();
        updateFastSysfsTelemetry();
        ensurePhysicalTouchNotStuckOff();
        startTcpServerThread();
        startContinuityMonitorThread();

        try (DatagramSocket socket = new DatagramSocket(DAEMON_PORT, InetAddress.getByName("0.0.0.0"))) {
            byte[] buf = new byte[65507];
            while (true) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String reply;
                    if (pkt.getAddress() == null || !pkt.getAddress().isLoopbackAddress()) {
                        // UDP has no handshake to authenticate; remote clients must use TCP :7240 with AUTH.
                        logUnauthenticatedUdpRejection(pkt.getAddress());
                        reply = "ERR:AUTH_REQUIRED";
                    } else {
                        String cmd = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                        reply = handleCommand(cmd);
                    }
                    byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                    DatagramPacket resp = new DatagramPacket(out, out.length, pkt.getAddress(), pkt.getPort());
                    socket.send(resp);
                } catch (Throwable t) {
                    logAction("DAEMON_ERR", "UDP loop error: " + t);
                    t.printStackTrace();
                }
            }
        } catch (Throwable e) {
            logAction("DAEMON_EXIT", "UDP server fatal error (pid=" + android.os.Process.myPid() + "): " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static boolean acquireSingleInstanceLock() {
        try {
            File lockFile = new File("/data/local/tmp/samport_daemon.lock");
            RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
            FileChannel ch = raf.getChannel();
            FileLock lock = ch.tryLock();
            if (lock == null) {
                try { raf.close(); } catch (Throwable ignored) {}
                return false;
            }
            raf.setLength(0);
            raf.writeBytes(android.os.Process.myPid() + "\n");
            sInstanceLockRaf = raf;
            sInstanceFileLock = lock;
            return true;
        } catch (Throwable t) {
            // If filesystem lock fails unexpectedly, allow startup rather than silently bricking
            System.err.println("[Fold8DeXDaemon] Lock warning: " + t);
            return true;
        }
    }

    private static void installLifecycleHooks() {
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            logAction("DAEMON_CRASH", "Uncaught exception on thread " + thread.getName() + ": " + ex);
            ex.printStackTrace();
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            long upSec = (SystemClock.elapsedRealtime() - sDaemonStartUptimeMs) / 1000L;
            logAction("DAEMON_EXIT", "Fold8DeXDaemon shutting down (pid=" + android.os.Process.myPid()
                    + ", uptime=" + upSec + "s, activeMode=" + sActiveWfdMode + ")");
            try {
                if (sActiveWfdMode == 0 || sMirrorCurtainActive) {
                    deactivateMirrorCurtainAndGrab();
                }
            } catch (Throwable ignored) {}
            try {
                restoreOriginalUserSettingsIfNeeded();
            } catch (Throwable ignored) {}
        }, "SamportShutdownHook"));
    }

    private static void initReflectionHandles() {
        try {
            try {
                Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
                sInputManager = imgClass.getMethod("getInstance").invoke(null);
            } catch (Throwable ignored) {
                Class<?> imClass = Class.forName("android.hardware.input.InputManager");
                sInputManager = imClass.getMethod("getInstance").invoke(null);
            }
            if (sInputManager != null) {
                sInjectInputEventMethod = sInputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }

        try {
            sKeyEventObtainMethod = KeyEvent.class.getMethod(
                    "obtain",
                    long.class, long.class, int.class, int.class, int.class, int.class,
                    int.class, int.class, int.class, int.class, int.class, String.class
            );
        } catch (Throwable ignored) {}

        try {
            sKeyEventSetDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable ignored) {}

        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            sDisplayManagerGlobal = dmgClass.getMethod("getInstance").invoke(null);
            sGetDisplayIdsMethod = dmgClass.getMethod("getDisplayIds");
            sGetDisplayInfoMethod = dmgClass.getMethod("getDisplayInfo", int.class);
            Class<?> diClass = Class.forName("android.view.DisplayInfo");
            sDisplayInfoFlagsField = diClass.getField("flags");
            sDisplayInfoLogicalWidthField = diClass.getField("logicalWidth");
            sDisplayInfoLogicalHeightField = diClass.getField("logicalHeight");
            try { sDisplayInfoRotationField = diClass.getField("rotation"); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            t.printStackTrace();
        }

        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "clipboard");
            if (binder != null) {
                Class<?> stubClass = Class.forName("android.content.IClipboard$Stub");
                sClipboardService = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
            }
            IBinder audioBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "audio");
            if (audioBinder != null) {
                Class<?> audioStub = Class.forName("android.media.IAudioService$Stub");
                sAudioService = audioStub.getMethod("asInterface", IBinder.class).invoke(null, audioBinder);
            }
            IBinder dispBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "display");
            if (dispBinder != null) {
                Class<?> dispStub = Class.forName("android.hardware.display.IDisplayManager$Stub");
                sDisplayManagerService = dispStub.getMethod("asInterface", IBinder.class).invoke(null, dispBinder);
                sTxConnectWifiDisplayWithConfig = resolveStubTransaction(dispStub, "TRANSACTION_connectWifiDisplayWithConfig", 33);
                sTxDisconnectWifiDisplay = resolveStubTransaction(dispStub, "TRANSACTION_disconnectWifiDisplay", 15);
            }
            IBinder notifBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "notification");
            if (notifBinder != null) {
                Class<?> notifStub = Class.forName("android.app.INotificationManager$Stub");
                sNotificationManager = notifStub.getMethod("asInterface", IBinder.class).invoke(null, notifBinder);
            }
            IBinder telecomBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "telecom");
            if (telecomBinder != null) {
                Class<?> telecomStub = Class.forName("com.android.internal.telecom.ITelecomService$Stub");
                sTelecomService = telecomStub.getMethod("asInterface", IBinder.class).invoke(null, telecomBinder);
            }
            try {
                IBinder battBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "batteryproperties");
                if (battBinder != null) {
                    Class<?> battStub = Class.forName("android.os.IBatteryPropertiesRegistrar$Stub");
                    sBatteryPropertiesRegistrar = battStub.getMethod("asInterface", IBinder.class).invoke(null, battBinder);
                    sBatteryPropertyClass = Class.forName("android.os.BatteryProperty");
                    sBatteryGetPropertyMethod = sBatteryPropertiesRegistrar.getClass().getMethod("getProperty", int.class, sBatteryPropertyClass);
                    sBatteryPropertyGetLongMethod = sBatteryPropertyClass.getMethod("getLong");
                }
            } catch (Throwable ignored) {}
            try {
                IBinder wmBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "window");
                if (wmBinder != null) {
                    Class<?> wmStub = Class.forName("android.view.IWindowManager$Stub");
                    sWindowManagerService = wmStub.getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
                    sIsKeyguardLockedMethod = sWindowManagerService.getClass().getMethod("isKeyguardLocked");
                }
            } catch (Throwable ignored) {}
            try {
                IBinder pwrBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "power");
                if (pwrBinder != null) {
                    Class<?> pwrStub = Class.forName("android.os.IPowerManager$Stub");
                    sPowerManagerService = pwrStub.getMethod("asInterface", IBinder.class).invoke(null, pwrBinder);
                    sIsInteractiveMethod = sPowerManagerService.getClass().getMethod("isInteractive");
                    try {
                        sUserActivityMethod = sPowerManagerService.getClass().getMethod("userActivity", int.class, long.class, int.class, int.class);
                        sUserActivityArity = 4;
                    } catch (NoSuchMethodException e1) {
                        try {
                            sUserActivityMethod = sPowerManagerService.getClass().getMethod("userActivity", long.class, int.class, int.class);
                            sUserActivityArity = 3;
                        } catch (NoSuchMethodException ignored2) {}
                    }
                }
            } catch (Throwable ignored) {}
            try {
                IBinder sbBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "statusbar");
                if (sbBinder != null) {
                    Class<?> sbStub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
                    sStatusBarService = sbStub.getMethod("asInterface", IBinder.class).invoke(null, sbBinder);
                    sStatusBarDisableMethod = sStatusBarService.getClass().getMethod("disable", int.class, IBinder.class, String.class);
                }
            } catch (Throwable ignored) {}
            try {
                IBinder semInputBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "SemInputDeviceManagerService");
                if (semInputBinder != null) {
                    Class<?> semInputStub = Class.forName("com.samsung.android.hardware.secinputdev.ISemInputDeviceManager$Stub");
                    sSemInputDeviceManager = semInputStub.getMethod("asInterface", IBinder.class).invoke(null, semInputBinder);
                    sSemSetTspEnabledMethod = sSemInputDeviceManager.getClass().getMethod("setTspEnabled", int.class, int.class, boolean.class);
                    Class<?> devCls = Class.forName("com.samsung.android.hardware.secinputdev.utils.SemInputConstants$Device");
                    sSemDevDefaultTsp = devCls.getField("DEFAULT_TSP").get(null);
                    sSemDevExtraTsp = devCls.getField("EXTRA_TSP").get(null);
                    sSemGetDeviceEnabledMethod = sSemInputDeviceManager.getClass().getMethod("getDeviceEnabled", devCls);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            t.printStackTrace();
        }

        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            sSetDisplayPowerModeMethod = scClass.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            try {
                ClassLoader cl = new dalvik.system.PathClassLoader(
                        "/system/framework/services.jar",
                        ClassLoader.getSystemClassLoader()
                );
                Class<?> dcClass = cl.loadClass("com.android.server.display.DisplayControl");
                Method loadLib0 = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                loadLib0.setAccessible(true);
                loadLib0.invoke(Runtime.getRuntime(), dcClass, "android_servers");
                sGetPhysicalDisplayIdsMethod = dcClass.getMethod("getPhysicalDisplayIds");
                sGetPhysicalDisplayTokenMethod = dcClass.getMethod("getPhysicalDisplayToken", long.class);
            } catch (Throwable android15Err) {
                // Fallback for Android 14 / One UI 6.1 where SurfaceControl exposes physical display APIs directly
                try {
                    sGetPhysicalDisplayIdsMethod = scClass.getMethod("getPhysicalDisplayIds");
                    sGetPhysicalDisplayTokenMethod = scClass.getMethod("getPhysicalDisplayToken", long.class);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static int resolveStubTransaction(Class<?> stubClass, String fieldName, int fallback) {
        try {
            Field f = stubClass.getDeclaredField(fieldName);
            f.setAccessible(true);
            int val = f.getInt(null);
            if (val > 0) return val;
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static void initDeviceProfile() {
        try {
            String name = runShell("settings get global device_name").trim();
            if (name.isEmpty() || "null".equalsIgnoreCase(name)) {
                name = runShell("getprop ro.product.vendor.marketname").trim();
            }
            if (name.isEmpty() || "null".equalsIgnoreCase(name)) {
                name = runShell("getprop ro.product.marketname").trim();
            }
            if (name.isEmpty() || "null".equalsIgnoreCase(name)) {
                name = runShell("getprop ro.product.model").trim();
            }
            if (!name.isEmpty() && !"null".equalsIgnoreCase(name)) {
                sDeviceName = name;
            }
            String sfDisplays = runShell("dumpsys SurfaceFlinger --display-id 2>/dev/null | grep -c '^Display '").trim();
            int physCount = 0;
            try { physCount = Integer.parseInt(sfDisplays); } catch (Throwable ignored) {}
            if (physCount >= 2) {
                sIsFoldableDevice = 1;
            } else {
                String states = runShell("cmd device_state print-states 2>/dev/null");
                if (states.contains("CLOSED") && states.contains("OPENED")) {
                    sIsFoldableDevice = 1;
                }
            }
            discoverPhysicalTouchDevices();
        } catch (Throwable ignored) {}
    }

    private static void discoverPhysicalTouchDevices() {
        List<TouchDeviceSpec> foundTouch = new ArrayList<>();
        List<String> foundPowerKeys = new ArrayList<>();
        try {
            // IMPORTANT: use runShellMultiline so line breaks are preserved!
            String out = runShellMultiline("getevent -p 2>/dev/null");
            String curPath = null;
            String curName = "";
            int curMaxX = 4095;
            int curMaxY = 4095;
            boolean curHasPowerKey = false;
            Pattern maxPat = Pattern.compile("max\\s+(\\d+)");
            for (String rawLine : out.split("\n")) {
                String line = rawLine.trim();
                if (line.startsWith("add device")) {
                    if (curPath != null) {
                        if (isPhysicalTouchscreenName(curName)) {
                            foundTouch.add(new TouchDeviceSpec(curPath, curName, curMaxX, curMaxY));
                        } else if (curHasPowerKey && isPhysicalPowerKeyName(curName)) {
                            foundPowerKeys.add(curPath);
                        }
                    }
                    int colon = line.indexOf(':');
                    curPath = (colon >= 0) ? line.substring(colon + 1).trim() : null;
                    curName = "";
                    curMaxX = 4095;
                    curMaxY = 4095;
                    curHasPowerKey = false;
                } else if (line.startsWith("name:")) {
                    curName = line.substring("name:".length()).replace("\"", "").trim();
                } else if (line.startsWith("0035 ")) {
                    Matcher m = maxPat.matcher(line);
                    if (m.find()) {
                        try { curMaxX = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
                    }
                } else if (line.startsWith("0036 ")) {
                    Matcher m = maxPat.matcher(line);
                    if (m.find()) {
                        try { curMaxY = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
                    }
                } else if (line.startsWith("KEY (0001):") && line.contains("0074")) {
                    curHasPowerKey = true;
                }
            }
            if (curPath != null) {
                if (isPhysicalTouchscreenName(curName)) {
                    foundTouch.add(new TouchDeviceSpec(curPath, curName, curMaxX, curMaxY));
                } else if (curHasPowerKey && isPhysicalPowerKeyName(curName)) {
                    foundPowerKeys.add(curPath);
                }
            }
        } catch (Throwable t) {
            logAction("INPUT_ERR", "discoverPhysicalTouchDevices failed: " + t);
        }
        synchronized (sTouchGrabLock) {
            sPhysicalTouchDevices.clear();
            sPhysicalTouchDevices.addAll(foundTouch);
            sPowerKeyDevices.clear();
            sPowerKeyDevices.addAll(foundPowerKeys);
        }
        StringBuilder sb = new StringBuilder("Discovered touch=[");
        for (int i = 0; i < foundTouch.size(); i++) {
            TouchDeviceSpec s = foundTouch.get(i);
            if (i > 0) sb.append(", ");
            sb.append(s.path).append("(").append(s.name).append(" ").append(s.maxX).append("x").append(s.maxY).append(")");
        }
        sb.append("], power=").append(foundPowerKeys);
        logAction("INPUT", sb.toString());
    }

    private static boolean isPhysicalPowerKeyName(String name) {
        if (name == null || name.isEmpty()) return false;
        String low = name.toLowerCase();
        return low.contains("pwrkey") || low.contains("power") || low.contains("pmic_pon") || low.contains("gpio_keys") || low.contains("gpio-keys");
    }

    private static boolean isPhysicalTouchscreenName(String name) {
        if (name == null || name.isEmpty()) return false;
        String low = name.toLowerCase();
        if (low.contains("smart view") || low.contains("uibc") || low.contains("virtual") || low.contains("proximity") || low.contains("touchpad")) {
            return false;
        }
        return low.contains("touchscreen") || low.contains("sec_ts") || low.contains("fts_ts");
    }

    private static String triggerDisconnectWifiDisplay() {
        return runShell("service call display " + sTxDisconnectWifiDisplay);
    }

    private static String triggerConnectWifiDisplay(String phoneIP, String sinkName, int wfdModeInt) {
        // Use dynamically resolved IDisplayManager$Stub transaction code (works reliably on One UI 6/7/8/9 over both Wi-Fi LAN and USB-C)
        String binderCmd = "service call display " + sTxConnectWifiDisplayWithConfig
                + " i32 1 s16 \"02:11:22:33:44:55\" s16 \""
                + phoneIP + "\" s16 \"7236\" s16 \"" + sinkName + "\" i32 2 i32 0 i32 " + wfdModeInt + " i32 4 "
                + "i32 1 s16 \"connection-type\" s16 \"2\" "
                + "i32 1 s16 \"mode\" s16 \"" + wfdModeInt + "\" "
                + "i32 1 s16 \"frequency\" s16 \"5180\" "
                + "i32 1 s16 \"high_resolution_mode\" s16 \"true\" "
                + "i32 0 i32 0 null";
        return runShell(binderCmd);
    }

    private static void startTcpServerThread() {
        Thread t = new Thread(() -> {
            try (ServerSocket server = new ServerSocket(TCP_PORT, 16, InetAddress.getByName("0.0.0.0"))) {
                while (true) {
                    try {
                        final Socket client = server.accept();
                        new Thread(() -> handleTcpClient(client), "SamportTcpWorker").start();
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }, "SamportTcpServer");
        t.setDaemon(true);
        t.start();
    }

    private static void handleTcpClient(Socket client) {
        try (Socket sock = client;
             DataInputStream rawIn = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 65536));
             OutputStream rawOut = new BufferedOutputStream(sock.getOutputStream())) {
            sock.setSoTimeout(30000);
            DataInputStream in = rawIn;
            OutputStream out = rawOut;
            byte[] magic = new byte[4];
            in.readFully(magic);
            String header = new String(magic, StandardCharsets.UTF_8);

            // Pairing authentication: connections that do not come from the phone itself
            // (APK services, or the computer through an `adb forward` USB tunnel) must prove
            // knowledge of a pairing key that a computer installed over ADB.
            final boolean isRemote = !isLoopbackPeer(sock);
            boolean authenticated = false;
            if ("AUT2".equals(header)) {
                byte[][] sessionKeys = performAuthHandshake(rawIn, rawOut);
                if (sessionKeys == null) {
                    logAction("SECURITY", "Rejected TCP client " + peerDescription(sock) + ": pairing authentication failed");
                    return;
                }
                authenticated = true;
                // Everything after the handshake is encrypted and authenticated (AES-256-GCM records).
                in = new DataInputStream(new BufferedInputStream(new GcmRecordInputStream(rawIn, sessionKeys[0]), 65536));
                out = new BufferedOutputStream(new GcmRecordOutputStream(rawOut, sessionKeys[1]), 65536);
                in.readFully(magic);
                header = new String(magic, StandardCharsets.UTF_8);
            }
            if (isRemote && !authenticated) {
                logAction("SECURITY", "Rejected unauthenticated TCP client " + peerDescription(sock) + " (header=" + sanitizeHeaderForLog(magic) + ")");
                return;
            }

            if ("CMD\n".equals(header)) {
                BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String cmd = br.readLine();
                String reply = (cmd != null) ? handleCommand(cmd.trim()) : "ERR:EMPTY";
                out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }

            if ("INPT".equals(header)) {
                // Persistent low-latency binary mouse stream (Hover, Native Physical Mouse Wheel Scroll, Right-Click)
                handlePersistentInputStream(sock, in);
                return;
            }

            if ("GLOG".equals(header)) {
                // Stream recent phone audit logs to Mac/PC for 1-click troubleshooting
                byte[] logBytes = readPhoneLogTailBytes(128 * 1024);
                DataOutputStream dos = new DataOutputStream(out);
                dos.writeBytes("OKLG");
                dos.writeInt(logBytes.length);
                if (logBytes.length > 0) {
                    dos.write(logBytes);
                }
                dos.flush();
                return;
            }

            if ("SCRN".equals(header)) {
                // 1-Click Native Screenshot (Cmd+Shift+S) -> stream lossless PNG bytes back to Mac/PC Clipboard
                int displayId = getDeXDisplayId();
                byte[] pngBytes = captureDisplayPngBytes(displayId);
                DataOutputStream dos = new DataOutputStream(out);
                if (pngBytes != null && pngBytes.length > 64) {
                    dos.writeBytes("OKIM");
                    dos.writeInt(pngBytes.length);
                    dos.write(pngBytes);
                } else {
                    dos.writeBytes("ERIM");
                    dos.writeInt(0);
                }
                dos.flush();
                return;
            }

            if ("GIMG".equals(header)) {
                // Get latest Screenshot / Copied Image from Fold8 -> stream bytes to Mac/PC Clipboard
                byte[] imgBytes = readLatestPhoneImageBytes();
                DataOutputStream dos = new DataOutputStream(out);
                if (imgBytes != null && imgBytes.length > 64) {
                    dos.writeBytes("OKIM");
                    dos.writeInt(imgBytes.length);
                    dos.write(imgBytes);
                } else {
                    dos.writeBytes("ERIM");
                    dos.writeInt(0);
                }
                dos.flush();
                return;
            }

            if ("PIMG".equals(header)) {
                // Paste Image from Mac/PC Clipboard onto Fold8
                int imgLen = in.readInt();
                if (imgLen <= 0 || imgLen > 50 * 1024 * 1024) {
                    out.write("ERR:BAD_IMG_LEN\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                byte[] imgBytes = new byte[imgLen];
                in.readFully(imgBytes);
                String savedPath = saveAndPasteClipboardImageOnPhone(imgBytes);
                out.write(("OK:" + savedPath + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }

            if ("SCRT".equals(header)) {
                // Pre-rendered phone-only Mirror Curtain PNG from DeXBridgeService (real S-ribbon logo + real fonts)
                int cw = in.readInt();
                int ch = in.readInt();
                int pngLen = in.readInt();
                if (pngLen <= 64 || pngLen > 8 * 1024 * 1024) return;
                byte[] pngBytes = new byte[pngLen];
                in.readFully(pngBytes);
                sCurtainPngCache.put(cw + "x" + ch, pngBytes);
                out.write("OK:CURTAIN\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (sMirrorCurtainActive) {
                    blitCurtainPngIfActive(cw, ch, pngBytes);
                }
                return;
            }

            if ("SICO".equals(header)) {
                // Store cached Android App Icon PNG from SamportNotificationService
                int pkgLen = in.readInt();
                if (pkgLen <= 0 || pkgLen > 512) return;
                byte[] pkgBytes = new byte[pkgLen];
                in.readFully(pkgBytes);
                String pkg = new String(pkgBytes, StandardCharsets.UTF_8).trim();
                int pngLen = in.readInt();
                if (pngLen <= 32 || pngLen > 512 * 1024) return;
                byte[] pngBytes = new byte[pngLen];
                in.readFully(pngBytes);
                if (!pkg.isEmpty()) {
                    if (sAppIconCache.size() > 80) sAppIconCache.clear();
                    sAppIconCache.put(pkg, pngBytes);
                }
                out.write("OK:ICON\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }

            if ("GICO".equals(header)) {
                // Return cached Android App Icon PNG to Mac/PC for iPhone-Mirroring-style notification cards
                int pkgLen = in.readInt();
                DataOutputStream dos = new DataOutputStream(out);
                if (pkgLen <= 0 || pkgLen > 512) {
                    dos.writeBytes("ERIM");
                    dos.writeInt(0);
                    dos.flush();
                    return;
                }
                byte[] pkgBytes = new byte[pkgLen];
                in.readFully(pkgBytes);
                String pkg = new String(pkgBytes, StandardCharsets.UTF_8).trim();
                byte[] pngBytes = sAppIconCache.get(pkg);
                if (pngBytes != null && pngBytes.length > 32) {
                    dos.writeBytes("OKIM");
                    dos.writeInt(pngBytes.length);
                    dos.write(pngBytes);
                } else {
                    dos.writeBytes("ERIM");
                    dos.writeInt(0);
                }
                dos.flush();
                return;
            }

            if ("FILE".equals(header)) {
                int nameLen = in.readInt();
                if (nameLen <= 0 || nameLen > 4096) {
                    out.write("ERR:BAD_NAME_LEN\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                byte[] nameBytes = new byte[nameLen];
                in.readFully(nameBytes);
                String rawName = new String(nameBytes, StandardCharsets.UTF_8).trim();
                String safeName = new File(rawName).getName();
                if (safeName.isEmpty()) {
                    safeName = "Samport_File_" + System.currentTimeMillis();
                }

                long fileSize = in.readLong();
                if (fileSize < 0) {
                    out.write("ERR:BAD_FILE_SIZE\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }

                File downloadDir = new File("/sdcard/Download");
                if (!downloadDir.exists()) {
                    downloadDir.mkdirs();
                }
                File destFile = new File(downloadDir, safeName);
                try (FileOutputStream fos = new FileOutputStream(destFile)) {
                    byte[] buf = new byte[65536];
                    long remaining = fileSize;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int r = in.read(buf, 0, toRead);
                        if (r < 0) break;
                        fos.write(buf, 0, r);
                        remaining -= r;
                    }
                    fos.flush();
                }

                final String scanPath = destFile.getAbsolutePath();
                // The file name comes from the network: never splice it into a shell string.
                new Thread(() -> {
                    runCommand("/system/bin/am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                            "-d", android.net.Uri.fromFile(new File(scanPath)).toString());
                }).start();

                String ok = "OK:" + scanPath + "\n";
                out.write(ok.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static synchronized String handleCommand(String cmd) {
        if ("PING".equals(cmd)) {
            return "PONG";
        }
        if (cmd.startsWith("LOG_ACTION:")) {
            String rest = cmd.substring("LOG_ACTION:".length());
            int cIdx = rest.indexOf(':');
            if (cIdx > 0) {
                logAction(rest.substring(0, cIdx).trim(), rest.substring(cIdx + 1).trim());
            } else {
                logAction("APP", rest.trim());
            }
            return "OK:LOGGED";
        }
        if (cmd.startsWith("SET_REMOTE_CONFIG:")) {
            String[] p = cmd.substring("SET_REMOTE_CONFIG:".length()).trim().split(":");
            int prevReady = sRemoteReady;
            int prevMode = sPreferredWfdMode;
            if (p.length >= 1) {
                sRemoteReady = "1".equals(p[0].trim()) ? 1 : 0;
            }
            if (p.length >= 2) {
                sPreferredWfdMode = "0".equals(p[1].trim()) ? 0 : 2;
            }
            savePersistedRemoteConfig();
            if (prevReady != sRemoteReady || prevMode != sPreferredWfdMode) {
                logAction("CONFIG", "Remote config updated: ready=" + sRemoteReady
                        + ", mode=" + (sPreferredWfdMode == 0 ? "Mirror" : "DeX"));
            }
            return "OK:REMOTE_CONFIG:" + sRemoteReady + ":" + sPreferredWfdMode;
        }
        if ("GET_REMOTE_CONFIG".equals(cmd)) {
            int activeFlag = (sActiveWfdMode >= 0) ? 1 : 0;
            int activeMode = (sActiveWfdMode >= 0) ? sActiveWfdMode : sPreferredWfdMode;
            int kg = isAndroidKeyguardLocked() ? 1 : 0;
            return "REMOTE_CONFIG:" + sRemoteReady + ":" + sPreferredWfdMode + ":" + activeFlag + ":" + activeMode + ":" + kg;
        }
        if ("GET_KEYGUARD_LOCKED".equals(cmd)) {
            return "KEYGUARD:" + (isAndroidKeyguardLocked() ? 1 : 0) + ":" + (isDeviceInteractive() ? 1 : 0);
        }
        if ("WAKE_PHONE".equals(cmd)) {
            logAction("POWER", "Desktop requested WAKE_PHONE -> releasing curtain/grab & waking Android screen");
            deactivateMirrorCurtainAndGrab();
            wakeDeviceUp();
            return "OK:WOKEN";
        }
        if (cmd.startsWith("START_WFD_DEX:")) {
            String arg = cmd.substring("START_WFD_DEX:".length()).trim();
            if (arg.isEmpty()) {
                return "ERR:EMPTY_IP";
            }
            if (sRemoteReady == 0) {
                logAction("CONNECT", "Rejected START_WFD_DEX (" + arg + "): phone is NOT Ready");
                return "ERR:PHONE_NOT_READY";
            }
            String phoneIP = arg;
            // Mode is strictly governed by the phone's DeX / Mirror toggle!
            String wfdMode = (sPreferredWfdMode == 0) ? "0" : "2";
            String foldScreenMode = "";
            int reqWidth = 1920;
            int reqHeight = 1080;
            boolean isWifiTransport = false;
            String[] startParts = arg.split(":");
            if (startParts.length >= 1) {
                phoneIP = startParts[0].trim();
                isWifiTransport = !"127.0.0.1".equals(phoneIP);
            }
            for (int i = 2; i < startParts.length; i++) {
                String tok = startParts[i].trim().toUpperCase();
                if ("INNER".equals(tok) || "OUTER".equals(tok)) {
                    foldScreenMode = tok;
                } else if ("WIFI".equals(tok)) {
                    isWifiTransport = true;
                } else if ("USB".equals(tok)) {
                    isWifiTransport = false;
                } else if (tok.contains("X")) {
                    String[] dims = tok.split("X");
                    if (dims.length == 2) {
                        try {
                            int tw = Integer.parseInt(dims[0].trim());
                            int th = Integer.parseInt(dims[1].trim());
                            if (tw >= 1280 && tw <= 3840 && th >= 720 && th <= 2160) {
                                reqWidth = tw;
                                reqHeight = th;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }

            logAction("CONNECT", "Starting " + ("0".equals(wfdMode) ? "Mirror" : "DeX")
                    + " (" + reqWidth + "x" + reqHeight + ", " + (isWifiTransport ? "Wi-Fi " + phoneIP : "USB") + ")");

            // Preserve user's original settings once before Samport modifies them (restored on STOP_WFD_DEX)
            saveOriginalUserSettingsIfNeeded();
            // Route IME policy so typing on Mac never pops up the soft keyboard on the phone.
            runShell("settings put global touch_keyboard 1; settings put global keyboard_dex 1; settings put secure show_ime_with_hard_keyboard 0");
            saveOriginalMusicVolumeIfNeeded();
            int reqFps = (reqWidth >= 3840) ? 30 : 60;
            writeHighQualityWfdConfig(reqWidth, reqHeight, reqFps, isWifiTransport);
            triggerDisconnectWifiDisplay();
            try { Thread.sleep(650); } catch (InterruptedException ignored) {}

            long gen = ++sWfdSessionGeneration;
            int wfdModeInt = "0".equals(wfdMode) ? 0 : 2;
            sActiveWfdMode = wfdModeInt;
            if (wfdModeInt == 0) {
                // Phone Mirror mode:
                // Let Android OS handle Lockscreen / Fingerprint / Passcode natively (NEVER wm dismiss-keyguard!).
                // Continuous lifecycle watcher manages curtain + EVIOCGRAB whenever awake & unlocked,
                // and immediately releases BOTH whenever Android sleeps/dozes/locks (e.g. idle or Device Admin timeout).
                if (sIsFoldableDevice == 1) {
                    if ("INNER".equals(foldScreenMode)) {
                        sDeviceStateOverridden = true;
                        runShell("cmd device_state state 3 >/dev/null 2>&1");
                        try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                    } else if ("OUTER".equals(foldScreenMode)) {
                        sDeviceStateOverridden = true;
                        runShell("cmd device_state state 0 >/dev/null 2>&1");
                        try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                    }
                }
                // Wake screen so Android OS Lockscreen (fingerprint / passcode) is immediately visible if locked
                wakeDeviceUp();
                runShell("settings put global stay_on_while_plugged_in 7; svc power stayon true >/dev/null 2>&1");
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                boolean lockedNow = isAndroidKeyguardLocked();
                boolean awakeNow = isDeviceInteractive();
                if (lockedNow || !awakeNow) {
                    deactivateMirrorCurtainAndGrab();
                    logAction("AUTH", "Phone locked/sleeping by Android OS (locked=" + lockedNow + ", awake=" + awakeNow
                            + ") -> waiting for native OS wake/unlock before showing curtain");
                } else {
                    logAction("AUTH", "Phone already awake & unlocked -> showing remote status curtain immediately");
                    activateMirrorCurtainAndGrab(gen);
                }
                startMirrorLifecycleWatcher(gen);
            } else {
                restorePhoneBrightnessIfNeeded();
            }
            runShell("settings put global wifi_display_on 1");
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            String sinkName = (wfdModeInt == 0) ? "Samport Mirror" : "Samport DeX";
            String res = triggerConnectWifiDisplay(phoneIP, sinkName, wfdModeInt);
            // Turn off wireless debugging notification if it was temporarily turned on for bootstrap
            runShell("settings put global adb_wifi_enabled 0");
            scheduleWfdAudioUnmute(wfdModeInt == 0, gen);
            logAction("SESSION", "WFD started (gen=" + gen + ", mode=" + (wfdModeInt == 0 ? "Mirror" : "DeX") + ", result=" + res + ")");
            return "OK:STARTED:" + wfdMode + ":" + res;
        }
        if ("STOP_WFD_DEX".equals(cmd)) {
            return stopWfdSessionInternal(-1L, "CMD_STOP");
        }
        if ("ENSURE_WFD_AUDIO".equals(cmd)) {
            ensureWfdAudioRoutedAndUnmuted();
            return "OK:AUDIO_UNMUTED";
        }
        if (cmd.startsWith("SET_FOLD_SCREEN:")) {
            String target = cmd.substring("SET_FOLD_SCREEN:".length()).trim().toUpperCase();
            if ("INNER".equals(target) || "3".equals(target)) {
                sDeviceStateOverridden = true;
                runShell("cmd device_state state 3 >/dev/null 2>&1; input keyevent 224 >/dev/null 2>&1");
                try { Thread.sleep(380); } catch (InterruptedException ignored) {}
                if (sActiveWfdMode == 0 && isDeviceInteractive() && !isAndroidKeyguardLocked()) {
                    activateMirrorCurtainAndGrab(sWfdSessionGeneration);
                }
                runShell("am broadcast -a com.samsung.intent.action.ROTATION_CHANGED >/dev/null 2>&1");
            } else if ("OUTER".equals(target) || "0".equals(target)) {
                sDeviceStateOverridden = true;
                runShell("cmd device_state state 0 >/dev/null 2>&1; input keyevent 224 >/dev/null 2>&1");
                try { Thread.sleep(380); } catch (InterruptedException ignored) {}
                if (sActiveWfdMode == 0 && isDeviceInteractive() && !isAndroidKeyguardLocked()) {
                    activateMirrorCurtainAndGrab(sWfdSessionGeneration);
                }
                runShell("am broadcast -a com.samsung.intent.action.ROTATION_CHANGED >/dev/null 2>&1");
            } else {
                sDeviceStateOverridden = false;
                runShell("cmd device_state state reset >/dev/null 2>&1; input keyevent 224 >/dev/null 2>&1");
                try { Thread.sleep(380); } catch (InterruptedException ignored) {}
                if (sActiveWfdMode == 0 && isDeviceInteractive() && !isAndroidKeyguardLocked()) {
                    activateMirrorCurtainAndGrab(sWfdSessionGeneration);
                }
                runShell("am broadcast -a com.samsung.intent.action.ROTATION_CHANGED >/dev/null 2>&1");
            }
            ensureWfdAudioRoutedAndUnmuted();
            return "DISPLAY_SIZE:" + getPrimaryDisplaySizeString();
        }
        if ("GET_PHONE_DISPLAY_SIZE".equals(cmd)) {
            return "DISPLAY_SIZE:" + getPrimaryDisplaySizeString();
        }
        if ("DIM_PHONE_SCREEN".equals(cmd)) {
            saveAndDimPhoneBrightness();
            return "OK:DIMMED";
        }
        if ("RESTORE_PHONE_SCREEN".equals(cmd)) {
            sWfdSessionGeneration++;
            restorePhoneBrightnessIfNeeded();
            return "OK:RESTORED";
        }
        if ("STATUS".equals(cmd)) {
            String out = runShell("dumpsys display | grep -E 'mActiveDisplay=|MODE_WIRELESS_DEX'");
            return "OK:STATUS:" + out;
        }
        if (cmd.startsWith("SET_CLIP:")) {
            String b64 = cmd.substring("SET_CLIP:".length()).trim();
            String text = decodeBase64Utf8(b64);
            boolean ok = setClipboardText(text);
            return ok ? "OK:CLIP_SET" : "ERR:CLIP_SET";
        }
        if ("GET_CLIP".equals(cmd)) {
            String text = getClipboardText();
            return "CLIP_DATA:" + encodeBase64Utf8(text);
        }
        if (cmd.startsWith("PASTE_CLIP:")) {
            String b64 = cmd.substring("PASTE_CLIP:".length()).trim();
            String text = decodeBase64Utf8(b64);
            setClipboardText(text);
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 279, 0); // KEYCODE_PASTE = 279
            return "OK:PASTED";
        }
        if ("COPY_CLIP".equals(cmd)) {
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 278, 0); // KEYCODE_COPY = 278
            try { Thread.sleep(55); } catch (InterruptedException ignored) {}
            String text = getClipboardText();
            return "CLIP_DATA:" + encodeBase64Utf8(text);
        }
        if ("CUT_CLIP".equals(cmd)) {
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 277, 0); // KEYCODE_CUT = 277
            try { Thread.sleep(55); } catch (InterruptedException ignored) {}
            String text = getClipboardText();
            return "CLIP_DATA:" + encodeBase64Utf8(text);
        }
        if ("SELECT_ALL".equals(cmd)) {
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 29, META_CTRL_MASK); // Ctrl+A
            return "OK:SELECT_ALL";
        }
        if ("UNDO".equals(cmd)) {
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 54, META_CTRL_MASK); // Ctrl+Z
            return "OK:UNDO";
        }
        if ("REDO".equals(cmd)) {
            int dexId = getDeXDisplayId();
            sendKeyTapOnDisplay(dexId, 54, META_CTRL_SHIFT_MASK); // Ctrl+Shift+Z
            return "OK:REDO";
        }
        if (cmd.startsWith("KEYEVENT:")) {
            try {
                int kc = Integer.parseInt(cmd.substring("KEYEVENT:".length()).trim());
                int dexId = getDeXDisplayId();
                sendKeyTapOnDisplay(dexId, kc, 0);
                return "OK:KEYEVENT:" + kc;
            } catch (Throwable e) {
                return "ERR:KEYEVENT";
            }
        }
        if (cmd.startsWith("RIGHT_CLICK:")) {
            try {
                String[] parts = cmd.substring("RIGHT_CLICK:".length()).trim().split(":");
                if (parts.length < 2) return "ERR:BAD_COORDS";
                float x = Float.parseFloat(parts[0]);
                float y = Float.parseFloat(parts[1]);
                int dexId = getDeXDisplayId();
                injectRightClickOnDisplay(dexId, x, y);
                return "OK:RIGHT_CLICK";
            } catch (Throwable e) {
                return "ERR:RIGHT_CLICK";
            }
        }
        if (cmd.startsWith("MOUSE_HOVER:")) {
            try {
                String[] parts = cmd.substring("MOUSE_HOVER:".length()).trim().split(":");
                if (parts.length < 2) return "ERR:BAD_COORDS";
                float nx = Math.max(0.0f, Math.min(1.0f, Float.parseFloat(parts[0])));
                float ny = Math.max(0.0f, Math.min(1.0f, Float.parseFloat(parts[1])));
                int[] dim = getActiveDisplayMetrics();
                injectMouseHoverOnDisplay(dim[0], nx * dim[1], ny * dim[2]);
                return "OK:HOVER";
            } catch (Throwable e) {
                return "ERR:HOVER";
            }
        }
        if (cmd.startsWith("MOUSE_SCROLL:")) {
            try {
                String[] parts = cmd.substring("MOUSE_SCROLL:".length()).trim().split(":");
                if (parts.length < 4) return "ERR:BAD_ARGS";
                float nx = Math.max(0.0f, Math.min(1.0f, Float.parseFloat(parts[0])));
                float ny = Math.max(0.0f, Math.min(1.0f, Float.parseFloat(parts[1])));
                float hscroll = Float.parseFloat(parts[2]);
                float vscroll = Float.parseFloat(parts[3]);
                int[] dim = getActiveDisplayMetrics();
                injectMouseScrollOnDisplay(dim[0], nx * dim[1], ny * dim[2], hscroll, vscroll);
                return "OK:SCROLL";
            } catch (Throwable e) {
                return "ERR:SCROLL";
            }
        }
        if (cmd.startsWith("COMMIT_TEXT:")) {
            String rest = cmd.substring("COMMIT_TEXT:".length());
            int colon = rest.indexOf(':');
            if (colon < 0) return "ERR:BAD_FORMAT";
            int delCount = 0;
            try {
                delCount = Integer.parseInt(rest.substring(0, colon).trim());
            } catch (Throwable ignored) {}
            String b64 = rest.substring(colon + 1).trim();
            String text = decodeBase64Utf8(b64);
            int dexId = getDeXDisplayId();
            for (int i = 0; i < delCount; i++) {
                sendKeyTapOnDisplay(dexId, 67, 0); // KEYCODE_DEL = 67
            }
            if (!text.isEmpty()) {
                final String prevClip = getClipboardText();
                setClipboardText(text);
                sendKeyTapOnDisplay(dexId, 279, 0); // KEYCODE_PASTE = 279
                if (prevClip != null && !prevClip.isEmpty() && !prevClip.equals(text)) {
                    new Thread(() -> {
                        try { Thread.sleep(45); } catch (InterruptedException ignored) {}
                        setClipboardText(prevClip);
                    }).start();
                }
            }
            return "OK:COMMITTED";
        }
        if ("GET_CONTINUITY_STATE".equals(cmd)) {
            sLastClientPollTime = System.currentTimeMillis();
            updateFastSysfsTelemetry();
            String notif;
            String handoff;
            synchronized (sQueueLock) {
                notif = sPendingNotifPayload;
                sPendingNotifPayload = "";
                handoff = sPendingHandoffUrlB64;
                sPendingHandoffUrlB64 = "";
            }
            return "STATE:" + sBatteryPct + ":" + sIsCharging + ":" + sDndActive + ":" + sHotspotActive
                    + ":" + sCallState + ":" + encodeBase64Utf8(sCallerNumber)
                    + ":" + encodeBase64Utf8(sMediaTitle) + ":" + encodeBase64Utf8(sMediaArtist)
                    + ":" + sMediaPlaying
                    + ":" + encodeBase64Utf8(notif)
                    + ":" + (handoff != null ? handoff : "")
                    + ":" + encodeBase64Utf8(sDeviceName)
                    + ":" + sIsFoldableDevice
                    + ":" + sRemoteReady
                    + ":" + sPreferredWfdMode;
        }
        if ("GET_DEVICE_INFO".equals(cmd)) {
            return "DEVICE_INFO:" + encodeBase64Utf8(sDeviceName) + ":" + sIsFoldableDevice;
        }
        if (cmd.startsWith("PUSH_NOTIF:")) {
            String payload = cmd.substring("PUSH_NOTIF:".length()).trim();
            if (!payload.isEmpty()) {
                synchronized (sQueueLock) {
                    sPendingNotifPayload = payload;
                }
            }
            return "OK:NOTIF_QUEUED";
        }
        if (cmd.startsWith("PUSH_HANDOFF_URL:")) {
            String b64Url = cmd.substring("PUSH_HANDOFF_URL:".length()).trim();
            if (!b64Url.isEmpty()) {
                synchronized (sQueueLock) {
                    sPendingHandoffUrlB64 = b64Url;
                }
            }
            return "OK:HANDOFF_QUEUED";
        }
        if (cmd.startsWith("TOGGLE_HOTSPOT:")) {
            String val = cmd.substring("TOGGLE_HOTSPOT:".length()).trim();
            boolean enable = "1".equals(val) || ("AUTO".equalsIgnoreCase(val) && sHotspotActive == 0);
            setWifiHotspotEnabled(enable);
            return "OK:HOTSPOT:" + (enable ? 1 : 0);
        }
        if (cmd.startsWith("SET_DND:")) {
            String val = cmd.substring("SET_DND:".length()).trim();
            boolean enable = "1".equals(val) || ("AUTO".equalsIgnoreCase(val) && sDndActive == 0);
            setDoNotDisturbEnabled(enable);
            return "OK:DND:" + (enable ? 1 : 0);
        }
        if (cmd.startsWith("RING_PHONE:")) {
            String val = cmd.substring("RING_PHONE:".length()).trim();
            boolean startRing = "1".equals(val) || ("AUTO".equalsIgnoreCase(val) && !sIsRingingFindPhone);
            triggerFindMyPhoneRing(startRing);
            return "OK:RING:" + (startRing ? 1 : 0);
        }
        if (cmd.startsWith("MEDIA_CTRL:")) {
            String action = cmd.substring("MEDIA_CTRL:".length()).trim().toUpperCase();
            int kc = 85; // KEYCODE_MEDIA_PLAY_PAUSE
            if ("NEXT".equals(action)) kc = 87;
            else if ("PREV".equals(action)) kc = 88;
            else if ("VOL_UP".equals(action)) kc = 24;
            else if ("VOL_DOWN".equals(action)) kc = 25;
            sendKeyTapOnDisplay(0, kc, 0);
            sLastMediaShellPollTime = 0L; // Trigger immediate track title refresh on next poll
            return "OK:MEDIA_CTRL:" + action;
        }
        if (cmd.startsWith("CALL_ACTION:")) {
            String action = cmd.substring("CALL_ACTION:".length()).trim().toUpperCase();
            handleIncomingCallAction(action);
            return "OK:CALL_ACTION:" + action;
        }
        if (cmd.startsWith("OPEN_URL:")) {
            String b64 = cmd.substring("OPEN_URL:".length()).trim();
            String url = decodeBase64Utf8(b64).trim();
            if (!url.isEmpty()) {
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://" + url;
                }
                final String safeUrl = sanitizeHttpUrl(url);
                if (safeUrl == null) {
                    logAction("SECURITY", "Rejected malformed OPEN_URL payload");
                    return "ERR:BAD_URL";
                }
                // Run without a shell: the URL is passed as a single argv entry, so shell
                // metacharacters ($(), backticks, ;, |) in network-supplied data are never interpreted.
                new Thread(() -> {
                    runCommand("/system/bin/input", "keyevent", "224");
                    runCommand("/system/bin/am", "start", "-a", "android.intent.action.VIEW", "-d", safeUrl);
                }).start();
                return "OK:OPENED_URL";
            }
            return "ERR:EMPTY_URL";
        }
        if ("GET_BROWSER_URL".equals(cmd)) {
            String url = detectActivePhoneUrl();
            return "BROWSER_URL:" + encodeBase64Utf8(url);
        }
        if (cmd.startsWith("OPEN_APP:")) {
            String b64 = cmd.substring("OPEN_APP:".length()).trim();
            String pkg = decodeBase64Utf8(b64).trim();
            if (!pkg.isEmpty() && pkg.matches("^[a-zA-Z0-9._]+$")) {
                final String safePkg = pkg;
                new Thread(() -> {
                    runShell("input keyevent 224; monkey -p " + safePkg + " -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1");
                }).start();
                return "OK:OPENED_APP";
            }
            return "ERR:BAD_PKG";
        }
        return "ERR:UNKNOWN";
    }

    private static int getDeXDisplayId() {
        try {
            if (sDisplayManagerGlobal != null && sGetDisplayIdsMethod != null) {
                int[] ids = (int[]) sGetDisplayIdsMethod.invoke(sDisplayManagerGlobal);
                if (ids != null) {
                    for (int id : ids) {
                        if (id > 0 && sGetDisplayInfoMethod != null && sDisplayInfoFlagsField != null) {
                            Object info = sGetDisplayInfoMethod.invoke(sDisplayManagerGlobal, id);
                            if (info != null) {
                                int flags = sDisplayInfoFlagsField.getInt(info);
                                if ((flags & FLAG_EXTERNAL_DESKTOP_WINDOWING) != 0) {
                                    return id;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        // When in Phone Mirror mode (mode=0), no display has FLAG_EXTERNAL_DESKTOP_WINDOWING,
        // so target Display 0 (the primary phone display).
        return 0;
    }

    private static String getPrimaryDisplaySizeString() {
        try {
            if (sDisplayManagerGlobal != null && sGetDisplayInfoMethod != null
                    && sDisplayInfoLogicalWidthField != null && sDisplayInfoLogicalHeightField != null) {
                Object info = sGetDisplayInfoMethod.invoke(sDisplayManagerGlobal, 0);
                if (info != null) {
                    int w = sDisplayInfoLogicalWidthField.getInt(info);
                    int h = sDisplayInfoLogicalHeightField.getInt(info);
                    if (w > 0 && h > 0) {
                        return w + "x" + h;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "1248x1972";
    }

    private static void setPhysicalScreensPowerMode(int powerMode) {
        try {
            if (sGetPhysicalDisplayIdsMethod != null && sGetPhysicalDisplayTokenMethod != null && sSetDisplayPowerModeMethod != null) {
                long[] ids = (long[]) sGetPhysicalDisplayIdsMethod.invoke(null);
                if (ids != null) {
                    for (long id : ids) {
                        IBinder token = (IBinder) sGetPhysicalDisplayTokenMethod.invoke(null, id);
                        if (token != null) {
                            sSetDisplayPowerModeMethod.invoke(null, token, powerMode);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static int getSemTspEnabledState(Object devEnum) {
        try {
            if (sSemInputDeviceManager != null && sSemGetDeviceEnabledMethod != null && devEnum != null) {
                Object r = sSemGetDeviceEnabledMethod.invoke(sSemInputDeviceManager, devEnum);
                if (r instanceof Integer) return (Integer) r;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int resolveActivePhysicalTspDevId() {
        if (sIsFoldableDevice == 0) {
            return 1; // DEVID_DEFAULT_TSP (single screen Galaxy S/A/Note)
        }
        // On foldables, check real physical fold state: FOLD_STATE: 1 => folded (Cover screen = EXTRA_TSP = 2), 0 => unfolded (Inner = DEFAULT_TSP = 1)
        try {
            String dump = runShell("dumpsys SemInputDeviceManagerService 2>/dev/null | grep -m1 'FOLD_STATE:'");
            if (dump != null) {
                if (dump.contains("FOLD_STATE: 1")) return 2;
                if (dump.contains("FOLD_STATE: 0")) return 1;
            }
        } catch (Throwable ignored) {}
        if (sSavedExtraTspEnabled == 1) return 2;
        return 1;
    }

    /**
     * Hardware-level physical touchscreen digitizer control via Samsung SemInputDeviceManagerService
     * (FORCE_OFF = 21 / FORCE_ON = 22). Disables accidental touches on the powered-off OLED panel(s)
     * during Phone Mirror while keeping Mac WFD UIBC virtual touch (Smart View input device) 100% active.
     */
    private static void setPhysicalTouchscreensEnabled(boolean enabled) {
        if (sSemInputDeviceManager == null || sSemSetTspEnabledMethod == null) return;
        try {
            if (!enabled) {
                if (!sPhysicalTouchDisabled) {
                    sSavedDefaultTspEnabled = getSemTspEnabledState(sSemDevDefaultTsp);
                    if (sIsFoldableDevice == 1) {
                        sSavedExtraTspEnabled = getSemTspEnabledState(sSemDevExtraTsp);
                    }
                }
                sPhysicalTouchDisabled = true;
                // FORCE_OFF = 21 on Main/Inner TSP (DEVID_DEFAULT_TSP = 1)
                sSemSetTspEnabledMethod.invoke(sSemInputDeviceManager, 1, 21, false);
                // On foldables, also FORCE_OFF Cover TSP (DEVID_EXTRA_TSP = 2)
                if (sIsFoldableDevice == 1) {
                    sSemSetTspEnabledMethod.invoke(sSemInputDeviceManager, 2, 21, false);
                }
            } else {
                if (sIsFoldableDevice == 0) {
                    // Flat Samsung Galaxy: always FORCE_ON (22) main TSP (1)
                    sSemSetTspEnabledMethod.invoke(sSemInputDeviceManager, 1, 22, false);
                } else {
                    int activeDev = resolveActivePhysicalTspDevId();
                    // Re-enable only the currently active physical screen so the folded-shut screen stays off
                    sSemSetTspEnabledMethod.invoke(sSemInputDeviceManager, activeDev, 22, false);
                }
                sPhysicalTouchDisabled = false;
                sSavedDefaultTspEnabled = -1;
                sSavedExtraTspEnabled = -1;
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /**
     * Startup safety recovery: if the daemon restarts after a crash while touch was disabled,
     * verify physical TSP is not left stuck off when the screen is awake.
     */
    private static void ensurePhysicalTouchNotStuckOff() {
        try {
            if (sSemInputDeviceManager == null || sSemSetTspEnabledMethod == null) return;
            String wakeDump = runShell("dumpsys power 2>/dev/null | grep -m1 'mWakefulness='");
            if (wakeDump == null || !wakeDump.contains("Awake")) return;
            int defState = getSemTspEnabledState(sSemDevDefaultTsp);
            int extState = (sIsFoldableDevice == 1) ? getSemTspEnabledState(sSemDevExtraTsp) : 0;
            if (defState == 0 && (sIsFoldableDevice == 0 || extState == 0)) {
                setPhysicalScreensPowerMode(2);
                setPhysicalTouchscreensEnabled(true);
            }
        } catch (Throwable ignored) {}
    }

    private static void sendLocalApkUdp(String msg) {
        try (DatagramSocket sock = new DatagramSocket()) {
            byte[] data = msg.getBytes(StandardCharsets.UTF_8);
            DatagramPacket pkt = new DatagramPacket(data, data.length, InetAddress.getByName("127.0.0.1"), 7238);
            sock.send(pkt);
        } catch (Throwable ignored) {}
    }

    private static void saveOriginalUserSettingsIfNeeded() {
        if (sOriginalSettingsSaved) return;
        try {
            String ime = runShell("settings get secure show_ime_with_hard_keyboard").trim();
            String stay = runShell("settings get global stay_on_while_plugged_in").trim();
            sOrigShowImeWithHardKeyboard = parseSettingInt(ime, 1);
            sOrigStayOnWhilePluggedIn = parseSettingInt(stay, 0);
            sOriginalSettingsSaved = true;
            logAction("SETTINGS", "Saved user defaults: show_ime_with_hard_keyboard=" + sOrigShowImeWithHardKeyboard
                    + ", stay_on_while_plugged_in=" + sOrigStayOnWhilePluggedIn);
        } catch (Throwable t) {
            logAction("SETTINGS_ERR", "Failed saving user settings: " + t);
        }
    }

    private static void restoreOriginalUserSettingsIfNeeded() {
        if (!sOriginalSettingsSaved) return;
        try {
            int ime = (sOrigShowImeWithHardKeyboard >= 0) ? sOrigShowImeWithHardKeyboard : 1;
            int stay = (sOrigStayOnWhilePluggedIn >= 0) ? sOrigStayOnWhilePluggedIn : 0;
            runShell("settings put secure show_ime_with_hard_keyboard " + ime
                    + "; settings put global stay_on_while_plugged_in " + stay
                    + "; settings put global adb_wifi_enabled 0");
            logAction("SETTINGS", "Restored user defaults: show_ime_with_hard_keyboard=" + ime
                    + ", stay_on_while_plugged_in=" + stay);
        } catch (Throwable ignored) {}
        sOriginalSettingsSaved = false;
        sOrigShowImeWithHardKeyboard = -1;
        sOrigStayOnWhilePluggedIn = -1;
    }

    private static int parseSettingInt(String s, int fallback) {
        if (s == null || s.isEmpty() || "null".equalsIgnoreCase(s)) return fallback;
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return fallback; }
    }

    private static synchronized String stopWfdSessionInternal(long onlyIfGen, String reason) {
        if (onlyIfGen >= 0L && sWfdSessionGeneration != onlyIfGen) {
            logAction("SESSION", "Ignored stale stop (" + reason + ", gen=" + onlyIfGen + ", cur=" + sWfdSessionGeneration + ")");
            return "OK:STALE_IGNORED";
        }
        sWfdSessionGeneration++;
        sActiveWfdMode = -1;
        logAction("SESSION", "Stopping WFD session (" + reason + ") & restoring phone screen/curtain");
        String res = triggerDisconnectWifiDisplay();
        clearHighQualityWfdConfig();
        restorePhoneBrightnessIfNeeded();
        restoreOriginalMusicVolumeIfNeeded();
        restoreOriginalUserSettingsIfNeeded();
        return "OK:STOPPED:" + res;
    }

    private static void setStatusBarRestricted(boolean restricted) {
        // Intentionally clear any prior StatusBarManager.disable flags and NEVER disable Home/Recents/Expand
        // globally on Display 0, because IStatusBarService.disable() does not distinguish physical touch from
        // remote UIBC input and would block Home/Recents/Notification Shade from PC in Mirror mode.
        // Physical phone edge/bar swipes are already isolated cleanly by EVIOCGRAB on physical touchscreens.
        if (sStatusBarService == null || sStatusBarDisableMethod == null) return;
        if (!restricted && sStatusBarDisabled) {
            try {
                sStatusBarDisableMethod.invoke(sStatusBarService, 0, sStatusBarToken, "com.android.shell");
                sStatusBarDisabled = false;
                logAction("STATUSBAR", "Cleared legacy status bar disable flags");
            } catch (Throwable ignored) {}
        }
    }

    private static void activateMirrorCurtainAndGrab(long expectedGen) {
        try {
            sPhysicalOledToggledOff = false;
            setPhysicalScreensPowerMode(2);
            setPhysicalTouchscreensEnabled(true);
            showSurfaceControlMirrorCurtain();
            startPhysicalTouchGrab(expectedGen);
        } catch (Throwable t) {
            logAction("CURTAIN_ERR", "activateMirrorCurtainAndGrab failed: " + t);
        }
    }

    private static void deactivateMirrorCurtainAndGrab() {
        try {
            stopPhysicalTouchGrab();
            setStatusBarRestricted(false);
            hideSurfaceControlMirrorCurtain();
            setPhysicalScreensPowerMode(2);
            setPhysicalTouchscreensEnabled(true);
        } catch (Throwable t) {
            logAction("CURTAIN_ERR", "deactivateMirrorCurtainAndGrab failed: " + t);
        }
    }

    private static void saveAndDimPhoneBrightness() {
        activateMirrorCurtainAndGrab(sWfdSessionGeneration);
    }

    private static void restorePhoneBrightnessIfNeeded() {
        try {
            deactivateMirrorCurtainAndGrab();
            if (sDeviceStateOverridden) {
                sDeviceStateOverridden = false;
                runShell("cmd device_state state reset >/dev/null 2>&1");
                try { Thread.sleep(120); } catch (InterruptedException ignored) {}
            }
            setPhysicalScreensPowerMode(2);
            setPhysicalTouchscreensEnabled(true);
            runShell("svc power stayon false >/dev/null 2>&1");
        } catch (Throwable ignored) {}
    }

    /**
     * Renders a sleek iPhone-Mirroring-style full-bleed status curtain directly in SurfaceFlinger
     * at Z-layer 2,000,000,000 (ABOVE StatusBar, ABOVE Heads-Up Notifications, ABOVE NavigationBar / swipe handle)
     * with METADATA_SEC_INTERNAL_ONLY = 32 (outputFilter{toInternalDisplay: true} -> 100% invisible on Mac WFD)
     * and NO_INPUT_CHANNEL (100% of Mac UIBC input passes straight through with zero overhead).
     */
    private static void showSurfaceControlMirrorCurtain() {
        synchronized (sCurtainLock) {
            hideSurfaceControlMirrorCurtainLocked();
            try {
                int lw = 1248;
                int lh = 1972;
                int rot = 0;
                try {
                    if (sDisplayManagerGlobal != null && sGetDisplayInfoMethod != null
                            && sDisplayInfoLogicalWidthField != null && sDisplayInfoLogicalHeightField != null) {
                        Object info = sGetDisplayInfoMethod.invoke(sDisplayManagerGlobal, 0);
                        if (info != null) {
                            int w = sDisplayInfoLogicalWidthField.getInt(info);
                            int h = sDisplayInfoLogicalHeightField.getInt(info);
                            if (w > 0 && h > 0) { lw = w; lh = h; }
                            if (sDisplayInfoRotationField != null) {
                                rot = sDisplayInfoRotationField.getInt(info);
                            }
                        }
                    }
                } catch (Throwable ignored) {}

                // Always create buffer in native portrait hardware panel orientation so the curtain
                // stays upright and the Disconnect button hit-box never shifts when an app rotates on Mac.
                int panelW = (rot == 1 || rot == 3) ? lh : lw;
                int panelH = (rot == 1 || rot == 3) ? lw : lh;

                SurfaceControl.Builder builder = new SurfaceControl.Builder();
                builder.setName("SamportMirrorCurtain");
                builder.setBufferSize(panelW, panelH);
                builder.setFormat(PixelFormat.RGBA_8888);
                SurfaceControl sc = builder.build();
                sCurtainSurfaceControl = sc;
                sCurtainWidth = panelW;
                sCurtainHeight = panelH;

                byte[] cachedPng = sCurtainPngCache.get(panelW + "x" + panelH);
                sCurtainBtnPressed = false;
                blitCurtainSurface(sc, panelW, panelH, cachedPng, false);
                logAction("CURTAIN", "SurfaceControl curtain shown (" + panelW + "x" + panelH + ", rot=" + rot + ", cachedPng=" + (cachedPng != null) + ")");

                SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
                tx.setLayer(sc, 2000000000);
                tx.setVisibility(sc, true);
                try {
                    tx.getClass().getMethod("setLayerStack", SurfaceControl.class, int.class).invoke(tx, sc, 0);
                } catch (Throwable ignored) {}
                try {
                    // Mark as TRUSTED_OVERLAY so Android 12+ InputDispatcher never drops Mac UIBC touches
                    // with "Untrusted touch due to occlusion by SamportMirrorCurtain/2000".
                    // Shell (UID 2000) holds ACCESS_SURFACE_FLINGER + INTERNAL_SYSTEM_WINDOW.
                    boolean trustedSet = false;
                    try {
                        tx.getClass().getMethod("setTrustedOverlay", SurfaceControl.class, boolean.class).invoke(tx, sc, true);
                        trustedSet = true;
                    } catch (NoSuchMethodException ignored) {}
                    if (!trustedSet) {
                        // Android 15+ TrustedOverlay.ENABLED = 2
                        tx.getClass().getMethod("setTrustedOverlay", SurfaceControl.class, int.class).invoke(tx, sc, 2);
                    }
                } catch (Throwable t) {
                    System.err.println("[Fold8DeXDaemon] setTrustedOverlay warning: " + t);
                }
                try {
                    // METADATA_SEC_INTERNAL_ONLY = 32 -> 1 (physical panel ONLY, 100% excluded from WFD mirror!)
                    tx.getClass().getMethod("setMetadata", SurfaceControl.class, int.class, int.class).invoke(tx, sc, 32, 1);
                } catch (Throwable ignored) {}
                tx.apply();

                if (cachedPng == null) {
                    // Request high-res real-logo + real-font curtain PNG from DeXBridgeService (takes ~40ms)
                    final int reqW = panelW;
                    final int reqH = panelH;
                    new Thread(() -> sendLocalApkUdp("RENDER_CURTAIN:" + reqW + ":" + reqH), "SamportReqCurtain").start();
                }
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }

    private static int[] getCurrentPanelDimensions() {
        int lw = 1248;
        int lh = 1972;
        int rot = 0;
        try {
            if (sDisplayManagerGlobal != null && sGetDisplayInfoMethod != null
                    && sDisplayInfoLogicalWidthField != null && sDisplayInfoLogicalHeightField != null) {
                Object info = sGetDisplayInfoMethod.invoke(sDisplayManagerGlobal, 0);
                if (info != null) {
                    int w = sDisplayInfoLogicalWidthField.getInt(info);
                    int h = sDisplayInfoLogicalHeightField.getInt(info);
                    if (w > 0 && h > 0) { lw = w; lh = h; }
                    if (sDisplayInfoRotationField != null) {
                        rot = sDisplayInfoRotationField.getInt(info);
                    }
                }
            }
        } catch (Throwable ignored) {}
        int panelW = (rot == 1 || rot == 3) ? lh : lw;
        int panelH = (rot == 1 || rot == 3) ? lw : lh;
        return new int[]{ panelW, panelH, rot };
    }

    private static void setCurtainDisconnectPressed(boolean pressed) {
        synchronized (sCurtainLock) {
            if (sCurtainBtnPressed == pressed) return;
            sCurtainBtnPressed = pressed;
            if (sCurtainSurfaceControl != null && sCurtainWidth > 0 && sCurtainHeight > 0) {
                byte[] cachedPng = sCurtainPngCache.get(sCurtainWidth + "x" + sCurtainHeight);
                blitCurtainSurface(sCurtainSurfaceControl, sCurtainWidth, sCurtainHeight, cachedPng, pressed);
            }
        }
    }

    private static void blitCurtainPngIfActive(int cw, int ch, byte[] pngBytes) {
        synchronized (sCurtainLock) {
            if (sCurtainSurfaceControl != null && sCurtainWidth == cw && sCurtainHeight == ch) {
                blitCurtainSurface(sCurtainSurfaceControl, cw, ch, pngBytes, sCurtainBtnPressed);
            }
        }
    }

    private static void blitCurtainSurface(SurfaceControl sc, int w, int h, byte[] pngBytes, boolean btnPressed) {
        Surface surf = new Surface(sc);
        try {
            Canvas c = surf.lockCanvas(null);
            if (c != null) {
                boolean drewBitmap = false;
                if (pngBytes != null && pngBytes.length > 64) {
                    Bitmap bmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.length);
                    if (bmp != null) {
                        c.drawBitmap(bmp, null, new Rect(0, 0, w, h), null);
                        bmp.recycle();
                        drewBitmap = true;
                    }
                }
                if (!drewBitmap) {
                    // Pure vector fallback (ZERO drawText / ZERO Typeface calls -> 100% crash-proof in app_process!)
                    drawVectorFallbackCurtain(c, w, h);
                }
                if (btnPressed) {
                    // Visual pressed feedback over the Disconnect pill (centered at ny = 0.83)
                    float minDim = Math.min(w, h);
                    float cx = w * 0.5f;
                    float btnW = w * 0.52f;
                    float btnH = Math.min(h * 0.082f, minDim * 0.135f);
                    float btnCy = h * 0.83f;
                    RectF btnRect = new RectF(cx - btnW / 2f, btnCy - btnH / 2f, cx + btnW / 2f, btnCy + btnH / 2f);
                    Paint overlay = new Paint(Paint.ANTI_ALIAS_FLAG);
                    overlay.setColor(Color.argb(95, 0, 0, 0));
                    c.drawRoundRect(btnRect, btnH / 2f, btnH / 2f, overlay);
                    Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
                    ring.setStyle(Paint.Style.STROKE);
                    ring.setStrokeWidth(Math.max(4f, minDim * 0.006f));
                    ring.setColor(Color.argb(220, 255, 255, 255));
                    c.drawRoundRect(btnRect, btnH / 2f, btnH / 2f, ring);
                }
                surf.unlockCanvasAndPost(c);
            }
        } finally {
            surf.release();
        }
    }

    private static void hideSurfaceControlMirrorCurtain() {
        synchronized (sCurtainLock) {
            hideSurfaceControlMirrorCurtainLocked();
        }
    }

    private static void hideSurfaceControlMirrorCurtainLocked() {
        SurfaceControl sc = sCurtainSurfaceControl;
        sCurtainSurfaceControl = null;
        sCurtainWidth = 0;
        sCurtainHeight = 0;
        if (sc != null) {
            try {
                new SurfaceControl.Transaction().reparent(sc, null).apply();
            } catch (Throwable ignored) {}
            try {
                sc.release();
            } catch (Throwable ignored) {}
        }
    }

    private static void drawVectorFallbackCurtain(Canvas c, int w, int h) {
        float minDim = Math.min(w, h);
        float cx = w * 0.5f;
        c.drawColor(Color.parseColor("#060A2E"));
        Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        glow.setShader(new RadialGradient(
                cx, h * 0.40f, minDim * 0.65f,
                new int[]{ Color.parseColor("#332563EB"), Color.TRANSPARENT },
                new float[]{ 0f, 1f },
                Shader.TileMode.CLAMP
        ));
        c.drawRect(0, 0, w, h, glow);
        // Glowing ring emblem
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(minDim * 0.012f);
        ring.setColor(Color.parseColor("#38BDF8"));
        c.drawCircle(cx, h * 0.40f, minDim * 0.11f, ring);
        // Red disconnect pill placeholder at ny = 0.83
        float btnW = w * 0.52f;
        float btnH = Math.min(h * 0.082f, minDim * 0.135f);
        float btnCy = h * 0.83f;
        RectF btnRect = new RectF(cx - btnW / 2f, btnCy - btnH / 2f, cx + btnW / 2f, btnCy + btnH / 2f);
        Paint btnBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        btnBg.setColor(Color.parseColor("#DC2626"));
        c.drawRoundRect(btnRect, btnH / 2f, btnH / 2f, btnBg);
    }

    private static final class TouchSlotState {
        boolean active = false;
        boolean haveDownCoords = false;
        boolean pressedDisconnect = false;
        int downX = -1;
        int downY = -1;
        int curX = -1;
        int curY = -1;
        long downTimeMs = 0L;
    }

    private static void startPhysicalTouchGrab(final long expectedGen) {
        synchronized (sTouchGrabLock) {
            // R1 fix: ONLY short-circuit if the active grab readers already belong to expectedGen!
            // If a new START_WFD_DEX bumped sWfdSessionGeneration, rebuild readers cleanly with the new gen
            // so the Disconnect pill NEVER rejects taps with STALE_IGNORED.
            if (sMirrorCurtainActive && !sGrabbedTouchStreams.isEmpty() && sTouchGrabGeneration == expectedGen) {
                return;
            }
            stopPhysicalTouchGrabLocked();
            if (sPhysicalTouchDevices.isEmpty()) {
                discoverPhysicalTouchDevices();
            }
            sMirrorCurtainActive = true;
            sTouchGrabGeneration = expectedGen;
            sPhysicalOledToggledOff = false;
            final int EVIOCGRAB = 0x40044590;
            Method ioctlInt = null;
            try {
                Class<?> osCls = Class.forName("android.system.Os");
                ioctlInt = osCls.getMethod("ioctlInt", FileDescriptor.class, int.class);
            } catch (Throwable t) {
                logAction("INPUT_ERR", "Os.ioctlInt reflection failed: " + t);
            }

            int grabbedTouchCount = 0;
            for (final TouchDeviceSpec spec : sPhysicalTouchDevices) {
                try {
                    final FileInputStream fis = new FileInputStream(spec.path);
                    int ioctlRes = -1;
                    if (ioctlInt != null) {
                        Object r = ioctlInt.invoke(null, fis.getFD(), EVIOCGRAB);
                        ioctlRes = (r instanceof Integer) ? (Integer) r : 0;
                    }
                    sGrabbedTouchStreams.add(fis);
                    grabbedTouchCount++;
                    logAction("INPUT_GRAB", "Grabbed touch " + spec.path + " (" + spec.name + ", max="
                            + spec.maxX + "x" + spec.maxY + ", ioctlRes=" + ioctlRes + ", gen=" + expectedGen + ")");
                    Thread reader = new Thread(() -> readGrabbedTouchLoop(fis, spec, expectedGen),
                            "SamportTouchGrab-" + new File(spec.path).getName());
                    reader.setDaemon(true);
                    reader.start();
                } catch (Throwable t) {
                    logAction("INPUT_ERR", "Failed grabbing touch " + spec.path + ": " + t);
                }
            }

            // Also grab physical Power key (KEY_POWER = 0x74) while awake & unlocked so pressing Power
            // toggles ONLY the physical phone OLED panel OFF/ON without locking Display 0 on Mac.
            // If Android locks/dozes, SamportMirrorLifecycleWatcher immediately releases this grab so Power wakes Android normally!
            int grabbedPwrCount = 0;
            for (final String pwrPath : sPowerKeyDevices) {
                try {
                    final FileInputStream fis = new FileInputStream(pwrPath);
                    int ioctlRes = -1;
                    if (ioctlInt != null) {
                        Object r = ioctlInt.invoke(null, fis.getFD(), EVIOCGRAB);
                        ioctlRes = (r instanceof Integer) ? (Integer) r : 0;
                    }
                    sGrabbedTouchStreams.add(fis);
                    grabbedPwrCount++;
                    logAction("INPUT_GRAB", "Grabbed power key " + pwrPath + " (ioctlRes=" + ioctlRes + ")");
                    Thread pwrReader = new Thread(() -> readGrabbedPowerKeyLoop(fis, pwrPath, expectedGen),
                            "SamportPwrGrab-" + new File(pwrPath).getName());
                    pwrReader.setDaemon(true);
                    pwrReader.start();
                } catch (Throwable t) {
                    logAction("INPUT_ERR", "Failed grabbing power key " + pwrPath + ": " + t);
                }
            }
            if (grabbedTouchCount == 0) {
                logAction("INPUT_WARN", "No physical touchscreen devices were grabbed! (discovered=" + sPhysicalTouchDevices.size() + ")");
            }
        }
    }

    private static void readGrabbedPowerKeyLoop(FileInputStream fis, String pwrPath, final long expectedGen) {
        byte[] buf = new byte[24 * 8];
        try {
            while (sMirrorCurtainActive && sTouchGrabGeneration == expectedGen) {
                int n = fis.read(buf);
                if (n < 24) break;
                int offset = 0;
                while (offset + 24 <= n) {
                    int type = (buf[offset + 16] & 0xFF) | ((buf[offset + 17] & 0xFF) << 8);
                    int code = (buf[offset + 18] & 0xFF) | ((buf[offset + 19] & 0xFF) << 8);
                    int val = (buf[offset + 20] & 0xFF)
                            | ((buf[offset + 21] & 0xFF) << 8)
                            | ((buf[offset + 22] & 0xFF) << 16)
                            | ((buf[offset + 23] & 0xFF) << 24);
                    offset += 24;
                    // EV_KEY (1), KEY_POWER (0x74 = 116), Key Up (val == 0)
                    if (type == 1 && code == 0x74 && val == 0 && sMirrorCurtainActive) {
                        // Safety check: if Android already went non-interactive or locked,
                        // NEVER trap the Power key — immediately release grab/curtain and wake Android natively!
                        boolean awake = isDeviceInteractive();
                        boolean locked = isAndroidKeyguardLocked();
                        if (!awake || locked) {
                            logAction("POWER", "Power key pressed while Android sleeping/locked (awake=" + awake
                                    + ", locked=" + locked + ") -> releasing curtain/grab & waking Android OS");
                            new Thread(() -> {
                                deactivateMirrorCurtainAndGrab();
                                wakeDeviceUp();
                            }, "SamportPowerWake").start();
                            return;
                        }
                        sPhysicalOledToggledOff = !sPhysicalOledToggledOff;
                        logAction("POWER", "Physical Power key toggled phone OLED -> " + (sPhysicalOledToggledOff ? "OFF" : "ON"));
                        setPhysicalScreensPowerMode(sPhysicalOledToggledOff ? 0 : 2);
                    }
                }
            }
        } catch (Throwable t) {
            if (sMirrorCurtainActive) {
                logAction("INPUT_ERR", "Power reader exited unexpectedly (" + pwrPath + "): " + t);
            }
        }
    }

    private static void stopPhysicalTouchGrab() {
        synchronized (sTouchGrabLock) {
            stopPhysicalTouchGrabLocked();
        }
    }

    private static void stopPhysicalTouchGrabLocked() {
        sMirrorCurtainActive = false;
        sTouchGrabGeneration = 0L;
        sPhysicalOledToggledOff = false;
        sCurtainBtnPressed = false;
        for (FileInputStream fis : sGrabbedTouchStreams) {
            try { fis.close(); } catch (Throwable ignored) {}
        }
        sGrabbedTouchStreams.clear();
    }

    private static boolean isInsideDisconnectDownBox(float nx, float ny) {
        // Strictly inside the red "Ngắt kết nối / Disconnect" pill centered at ny = 0.83,
        // excluding top status bar (ny < 0.08) and bottom navigation edge swipe zone (ny > 0.94).
        return (nx >= 0.16f && nx <= 0.84f && ny >= 0.74f && ny <= 0.92f);
    }

    private static boolean isInsideDisconnectUpBox(float nx, float ny) {
        return (nx >= 0.12f && nx <= 0.88f && ny >= 0.71f && ny <= 0.95f);
    }

    private static void readGrabbedTouchLoop(FileInputStream fis, TouchDeviceSpec spec, final long expectedGen) {
        // 64-bit Linux input_event = 24 bytes: [tv_sec:8][tv_usec:8][type:2][code:2][value:4] (Little-Endian)
        byte[] buf = new byte[24 * 32];
        final int MAX_SLOTS = 10;
        TouchSlotState[] slots = new TouchSlotState[MAX_SLOTS];
        for (int i = 0; i < MAX_SLOTS; i++) {
            slots[i] = new TouchSlotState();
        }
        int curSlot = 0;
        boolean anyPressedOnBtn = false;
        try {
            while (sMirrorCurtainActive && sTouchGrabGeneration == expectedGen) {
                int n = fis.read(buf);
                if (n < 24) {
                    if (sMirrorCurtainActive) {
                        logAction("INPUT_WARN", "Touch reader EOF (" + spec.path + ", n=" + n + ")");
                    }
                    break;
                }
                int offset = 0;
                while (offset + 24 <= n) {
                    int type = (buf[offset + 16] & 0xFF) | ((buf[offset + 17] & 0xFF) << 8);
                    int code = (buf[offset + 18] & 0xFF) | ((buf[offset + 19] & 0xFF) << 8);
                    int val = (buf[offset + 20] & 0xFF)
                            | ((buf[offset + 21] & 0xFF) << 8)
                            | ((buf[offset + 22] & 0xFF) << 16)
                            | ((buf[offset + 23] & 0xFF) << 24);
                    offset += 24;

                    if (type == 3) { // EV_ABS
                        if (code == 0x2f) { // ABS_MT_SLOT
                            if (val >= 0 && val < MAX_SLOTS) {
                                curSlot = val;
                            }
                        } else if (code == 0x35 || code == 0x00) { // ABS_MT_POSITION_X or ABS_X
                            slots[curSlot].curX = val;
                        } else if (code == 0x36 || code == 0x01) { // ABS_MT_POSITION_Y or ABS_Y
                            slots[curSlot].curY = val;
                        } else if (code == 0x39) { // ABS_MT_TRACKING_ID
                            TouchSlotState st = slots[curSlot];
                            if (val >= 0) {
                                st.active = true;
                                st.haveDownCoords = false;
                                st.pressedDisconnect = false;
                                st.downX = -1;
                                st.downY = -1;
                                st.downTimeMs = SystemClock.uptimeMillis();
                                // Keep st.curX/st.curY across taps because evdev Protocol B omits unchanged axes
                            } else if (st.active) {
                                st.active = false;
                                if (!st.haveDownCoords && st.curX >= 0 && st.curY >= 0) {
                                    st.downX = st.curX;
                                    st.downY = st.curY;
                                    st.haveDownCoords = true;
                                }
                                st.pressedDisconnect = false;
                                checkDisconnectButtonTap(curSlot, st.downX, st.downY, st.curX, st.curY, spec, expectedGen);
                                st.haveDownCoords = false;
                            }
                        }
                    } else if (type == 0 && code == 0) { // EV_SYN SYN_REPORT
                        boolean nowPressedBtn = false;
                        for (int i = 0; i < MAX_SLOTS; i++) {
                            TouchSlotState st = slots[i];
                            if (st.active) {
                                if (!st.haveDownCoords && st.curX >= 0 && st.curY >= 0) {
                                    st.downX = st.curX;
                                    st.downY = st.curY;
                                    st.haveDownCoords = true;
                                    float dNx = (float) st.downX / (float) spec.maxX;
                                    float dNy = (float) st.downY / (float) spec.maxY;
                                    st.pressedDisconnect = !sPhysicalOledToggledOff && isInsideDisconnectDownBox(dNx, dNy);
                                }
                                if (st.pressedDisconnect && st.curX >= 0 && st.curY >= 0) {
                                    float uNx = (float) st.curX / (float) spec.maxX;
                                    float uNy = (float) st.curY / (float) spec.maxY;
                                    if (isInsideDisconnectUpBox(uNx, uNy)) {
                                        nowPressedBtn = true;
                                    }
                                }
                            }
                        }
                        if (nowPressedBtn != anyPressedOnBtn) {
                            anyPressedOnBtn = nowPressedBtn;
                            setCurtainDisconnectPressed(nowPressedBtn);
                        }
                    } else if (type == 1 && code == 0x14a) { // EV_KEY BTN_TOUCH (single-touch fallback)
                        TouchSlotState st = slots[0];
                        if (val == 1 && !st.active) {
                            st.active = true;
                            st.haveDownCoords = false;
                            st.pressedDisconnect = false;
                            st.downX = -1;
                            st.downY = -1;
                            st.downTimeMs = SystemClock.uptimeMillis();
                        } else if (val == 0) {
                            boolean anyReleased = false;
                            for (int i = 0; i < MAX_SLOTS; i++) {
                                TouchSlotState s = slots[i];
                                if (s.active) {
                                    s.active = false;
                                    s.pressedDisconnect = false;
                                    if (!s.haveDownCoords && s.curX >= 0 && s.curY >= 0) {
                                        s.downX = s.curX;
                                        s.downY = s.curY;
                                        s.haveDownCoords = true;
                                    }
                                    checkDisconnectButtonTap(i, s.downX, s.downY, s.curX, s.curY, spec, expectedGen);
                                    s.haveDownCoords = false;
                                    anyReleased = true;
                                }
                            }
                            if (anyReleased && anyPressedOnBtn) {
                                anyPressedOnBtn = false;
                                setCurtainDisconnectPressed(false);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (sMirrorCurtainActive) {
                logAction("INPUT_ERR", "Touch reader exited unexpectedly (" + spec.path + "): " + t);
            }
        } finally {
            setCurtainDisconnectPressed(false);
        }
    }

    private static void checkDisconnectButtonTap(int slot, int downX, int downY, int upX, int upY, TouchDeviceSpec spec, final long expectedGen) {
        if (!sMirrorCurtainActive) return;
        if (downX < 0 || downY < 0 || upX < 0 || upY < 0) return;

        float dNx = (float) downX / (float) spec.maxX;
        float dNy = (float) downY / (float) spec.maxY;
        float uNx = (float) upX / (float) spec.maxX;
        float uNy = (float) upY / (float) spec.maxY;
        float travel = (float) Math.hypot(uNx - dNx, uNy - dNy);

        if (sPhysicalOledToggledOff) {
            logAction("CURTAIN_TOUCH", "Ignored tap while OLED toggled off (dev=" + spec.name
                    + ", slot=" + slot + ", pos=" + String.format(java.util.Locale.US, "%.2f,%.2f", uNx, uNy) + ")");
            return;
        }

        boolean downInside = isInsideDisconnectDownBox(dNx, dNy);
        boolean upInside   = isInsideDisconnectUpBox(uNx, uNy);
        boolean hit = downInside && upInside && travel < 0.14f;
        logAction("CURTAIN_TOUCH", "dev=" + spec.name + " slot=" + slot
                + " down=(" + String.format(java.util.Locale.US, "%.2f,%.2f", dNx, dNy) + ")"
                + " up=(" + String.format(java.util.Locale.US, "%.2f,%.2f", uNx, uNy) + ")"
                + " travel=" + String.format(java.util.Locale.US, "%.3f", travel)
                + " hit=" + hit);

        if (hit) {
            logAction("CURTAIN", "User tapped Disconnect pill on phone status curtain (gen=" + expectedGen + ")");
            new Thread(() -> {
                String res = stopWfdSessionInternal(expectedGen, "CURTAIN_DISCONNECT_TAP");
                if (!"OK:STALE_IGNORED".equals(res)) {
                    sendLocalApkUdp("PHONE_CURTAIN_STOPPED");
                }
            }, "SamportOverlayDisconnect").start();
        }
    }

    private static void writeHighQualityWfdConfig(int width, int height, int fps, boolean isWifi) {
        // Tune bitrate & QP per resolution and transport:
        // - USB Cable: high bitrate + tight QP (8..18) for razor-sharp text / Linux-on-DeX / 5K displays
        // - Wi-Fi LAN: crisp balanced bitrate (prevents TCP Wi-Fi bufferbloat so mouse & video stay low-latency)
        long brMin;
        long brInit;
        long brMax;
        int qpMin;
        int qpMax;
        if (width >= 3840) {
            if (isWifi) {
                brMin = 16777216L;  // 16 Mbps
                brInit = 25165824L; // 24 Mbps
                brMax = 37748736L;  // 36 Mbps
                qpMin = 13;
                qpMax = 25;
            } else {
                brMin = 35651584L;  // 34 Mbps
                brInit = 48234496L; // 46 Mbps
                brMax = 65011712L;  // 62 Mbps
                qpMin = 9;
                qpMax = 20;
            }
        } else if (width >= 2560) {
            if (isWifi) {
                brMin = 14680064L;  // 14 Mbps
                brInit = 20971520L; // 20 Mbps
                brMax = 31457280L;  // 30 Mbps
                qpMin = 12;
                qpMax = 24;
            } else {
                brMin = 29360128L;  // 28 Mbps
                brInit = 41943040L; // 40 Mbps
                brMax = 56623104L;  // 54 Mbps
                qpMin = 8;
                qpMax = 18;
            }
        } else {
            if (isWifi) {
                brMin = 10485760L;  // 10 Mbps
                brInit = 16777216L; // 16 Mbps
                brMax = 23068672L;  // 22 Mbps
                qpMin = 12;
                qpMax = 23;
            } else {
                brMin = 24117248L;  // 23 Mbps
                brInit = 33554432L; // 32 Mbps
                brMax = 44040192L;  // 42 Mbps
                qpMin = 8;
                qpMax = 18;
            }
        }
        String content =
                "width " + width + "\n" +
                "height " + height + "\n" +
                "fps " + fps + "\n" +
                "video_codec R1_H.264\n" +
                "audio_codec LPCM\n" +
                "hdcp 0\n" +
                "r2 0\n" +
                "bitrate_min " + brMin + "\n" +
                "bitrate_init " + brInit + "\n" +
                "bitrate_max " + brMax + "\n" +
                "qp_min " + qpMin + "\n" +
                "qp_max " + qpMax + "\n";
        String[] dirs = new String[]{ "/data/media/0/Documents/wfd", "/sdcard/Documents/wfd" };
        for (String dirPath : dirs) {
            try {
                File dir = new File(dirPath);
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                dir.setReadable(true, false);
                dir.setExecutable(true, false);
                File cfg = new File(dir, "wfdconfig.txt");
                try (FileOutputStream fos = new FileOutputStream(cfg)) {
                    fos.write(content.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                cfg.setReadable(true, false);
                break;
            } catch (Throwable ignored) {}
        }
        runShell("chmod 755 /sdcard/Documents/wfd >/dev/null 2>&1; chmod 644 /sdcard/Documents/wfd/wfdconfig.txt >/dev/null 2>&1");
    }

    private static void clearHighQualityWfdConfig() {
        try {
            File cfg1 = new File("/data/media/0/Documents/wfd/wfdconfig.txt");
            if (cfg1.exists()) cfg1.delete();
        } catch (Throwable ignored) {}
        try {
            File cfg2 = new File("/sdcard/Documents/wfd/wfdconfig.txt");
            if (cfg2.exists()) cfg2.delete();
        } catch (Throwable ignored) {}
    }

    private static void saveOriginalMusicVolumeIfNeeded() {
        try {
            if (sSavedMusicVolume < 0 && sAudioService != null) {
                Method getVol = sAudioService.getClass().getMethod("getStreamVolume", int.class);
                Object v = getVol.invoke(sAudioService, 3); // STREAM_MUSIC = 3
                if (v instanceof Integer) {
                    sSavedMusicVolume = (Integer) v;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void restoreOriginalMusicVolumeIfNeeded() {
        try {
            if (sAudioService != null) {
                try {
                    Method forceSubmix = sAudioService.getClass().getMethod("forceRemoteSubmixFullVolume", boolean.class, IBinder.class);
                    forceSubmix.invoke(sAudioService, false, sAudioBinderToken);
                } catch (Throwable ignored) {}
                if (sSavedMusicVolume >= 0) {
                    try {
                        Method setVol = sAudioService.getClass().getMethod("setStreamVolume", int.class, int.class, int.class, String.class);
                        setVol.invoke(sAudioService, 3, sSavedMusicVolume, 0, "com.android.shell");
                    } catch (Throwable ignored) {
                        runShell("cmd media_session volume --stream 3 --set " + sSavedMusicVolume + " >/dev/null 2>&1");
                    }
                    sSavedMusicVolume = -1;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void scheduleWfdAudioUnmute(final boolean powerOffPhysicalScreen, final long expectedGen) {
        new Thread(() -> {
            int[] delaysMs = new int[]{ 800, 1700, 3000 };
            for (int d : delaysMs) {
                try { Thread.sleep(d); } catch (InterruptedException ignored) {}
                if (sWfdSessionGeneration != expectedGen) return;
                ensureWfdAudioRoutedAndUnmuted();
            }
        }, "SamportWfdAudioUnmute").start();
    }

    private static void ensureWfdAudioRoutedAndUnmuted() {
        try {
            try {
                Class<?> audioSys = Class.forName("android.media.AudioSystem");
                Method setParams = audioSys.getMethod("setParameters", String.class);
                setParams.invoke(null, "screen_state=on");
            } catch (Throwable ignored) {}
            try {
                Class<?> semAudio = Class.forName("com.samsung.android.media.SemAudioSystem");
                Method setPolicy = semAudio.getMethod("setPolicyParameters", String.class);
                setPolicy.invoke(null, "l_dex_key;path=dex");
            } catch (Throwable ignored) {}
            if (sAudioService != null) {
                try {
                    Method forceSubmix = sAudioService.getClass().getMethod("forceRemoteSubmixFullVolume", boolean.class, IBinder.class);
                    forceSubmix.invoke(sAudioService, true, sAudioBinderToken);
                } catch (Throwable ignored) {}
                try {
                    // Device 25 / 0x8000 = AUDIO_DEVICE_OUT_REMOTE_SUBMIX
                    Method semSetVol = sAudioService.getClass().getMethod("semSetStreamVolume", int.class, int.class, int.class, int.class);
                    semSetVol.invoke(sAudioService, 3, 15, 0, 25);
                } catch (Throwable ignored) {}
                try {
                    Method setVol = sAudioService.getClass().getMethod("setStreamVolume", int.class, int.class, int.class, String.class);
                    setVol.invoke(sAudioService, 3, 15, 0, "com.android.shell");
                } catch (Throwable ignored) {
                    runShell("cmd media_session volume --stream 3 --set 15 >/dev/null 2>&1");
                }
            } else {
                runShell("cmd media_session volume --stream 3 --set 15 >/dev/null 2>&1");
            }
        } catch (Throwable ignored) {}
    }

    private static void sendKeyTapOnDisplay(int displayId, int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        injectKeyEventOnDisplay(displayId, now, now, KeyEvent.ACTION_DOWN, keyCode, metaState);
        injectKeyEventOnDisplay(displayId, now, now + 1, KeyEvent.ACTION_UP, keyCode, metaState);
    }

    private static int[] getActiveDisplayMetrics() {
        int displayId = getDeXDisplayId();
        int w = 1920;
        int h = 1080;
        try {
            if (sDisplayManagerGlobal != null && sGetDisplayInfoMethod != null
                    && sDisplayInfoLogicalWidthField != null && sDisplayInfoLogicalHeightField != null) {
                Object info = sGetDisplayInfoMethod.invoke(sDisplayManagerGlobal, displayId);
                if (info != null) {
                    int lw = sDisplayInfoLogicalWidthField.getInt(info);
                    int lh = sDisplayInfoLogicalHeightField.getInt(info);
                    if (lw > 0 && lh > 0) {
                        w = lw;
                        h = lh;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return new int[]{ displayId, w, h };
    }

    /**
     * Persistent TCP_NODELAY binary input stream on TCP :7240 (magic "INPT").
     * Packet layout (17 bytes each, Big-Endian):
     *   [type: 1B] [normX: 4B float] [normY: 4B float] [valX: 4B float] [valY: 4B float]
     *   type 1 = Mouse Hover (ACTION_HOVER_MOVE, SOURCE_MOUSE)
     *   type 2 = Native Physical Mouse Wheel Scroll (ACTION_SCROLL, AXIS_HSCROLL/AXIS_VSCROLL, SOURCE_MOUSE)
     *   type 3 = Native Right-Click (BUTTON_SECONDARY, SOURCE_MOUSE)
     */
    private static void handlePersistentInputStream(Socket sock, DataInputStream in) {
        try {
            sock.setSoTimeout(0);
            sock.setTcpNoDelay(true);
            try { sock.setTrafficClass(0xB8); } catch (Throwable ignored) {} // DSCP EF -> Wi-Fi WMM AC_VO priority
            int cachedDisplayId = 0;
            int cachedW = 1920;
            int cachedH = 1080;
            long lastDisplayRefreshMs = 0L;
            while (!sock.isClosed()) {
                int type = in.read();
                if (type < 0) break;
                float nx = in.readFloat();
                float ny = in.readFloat();
                float vx = in.readFloat();
                float vy = in.readFloat();

                long now = SystemClock.uptimeMillis();
                if (now - lastDisplayRefreshMs >= 300L) {
                    int[] dim = getActiveDisplayMetrics();
                    cachedDisplayId = dim[0];
                    cachedW = dim[1];
                    cachedH = dim[2];
                    lastDisplayRefreshMs = now;
                }
                // Clamp strictly inside [0 .. W-1] x [0 .. H-1] because Android Region::contains() is right/bottom exclusive;
                // hitting x == cachedW or y == cachedH falls through to ActivityRecordInputSink (NO_INPUT_CHANNEL).
                float clampedX = Math.max(0.0f, Math.min((float) Math.max(1, cachedW - 1), nx * cachedW));
                float clampedY = Math.max(0.0f, Math.min((float) Math.max(1, cachedH - 1), ny * cachedH));

                if (type == 1) {
                    // Only inject desktop hover (ACTION_HOVER_MOVE) on DeX external displays (displayId > 0);
                    // on Display 0 (Phone Mirror), 60Hz mouse hover collides with touch UIBC (HOVER_ENTER/EXIT churn).
                    if (cachedDisplayId > 0) {
                        injectMouseHoverOnDisplay(cachedDisplayId, clampedX, clampedY);
                    }
                } else if (type == 2) {
                    pokeUserActivityThrottled(true);
                    injectMouseScrollOnDisplay(cachedDisplayId, clampedX, clampedY, vx, vy);
                } else if (type == 3) {
                    pokeUserActivityThrottled(true);
                    injectRightClickOnDisplay(cachedDisplayId, clampedX, clampedY);
                } else if (type == 4) {
                    // Explicit user-activity heartbeat sent by Desktop on real click/drag/key in Mirror mode:
                    // resets Android's inactivity sleep timer while actively used (respecting Keyguard & Device Admin).
                    pokeUserActivityThrottled(true);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void injectMouseHoverOnDisplay(int displayId, float x, float y) {
        try {
            if (sInputManager == null || sInjectInputEventMethod == null) {
                initReflectionHandles();
            }
            long now = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = 0.0f;
            coords[0].size = 0.0f;

            // InputDevice.SOURCE_MOUSE = 8194 (0x2002); tag Display 0 with MOTION_FLAG_FROM_WFD so Samsung
            // InputDispatcher skips INTERNAL_PRESENTATION_ONLY overlays (like BlackScreenView).
            int flags = (displayId == 0) ? MOTION_FLAG_FROM_WFD : 0;
            MotionEvent ev = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_HOVER_MOVE, 1, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0, 8194, flags
            );
            if (sKeyEventSetDisplayIdMethod != null) {
                sKeyEventSetDisplayIdMethod.invoke(ev, displayId);
            }
            if (sInputManager != null && sInjectInputEventMethod != null) {
                sInjectInputEventMethod.invoke(sInputManager, ev, 0);
            }
            ev.recycle();
        } catch (Throwable ignored) {}
    }

    private static void injectMouseScrollOnDisplay(int displayId, float x, float y, float hscroll, float vscroll) {
        try {
            if (sInputManager == null || sInjectInputEventMethod == null) {
                initReflectionHandles();
            }
            long now = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = 0.0f;
            coords[0].size = 0.0f;
            coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
            coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);

            int flags = (displayId == 0) ? MOTION_FLAG_FROM_WFD : 0;
            MotionEvent ev = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_SCROLL, 1, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0, 8194, flags
            );
            if (sKeyEventSetDisplayIdMethod != null) {
                sKeyEventSetDisplayIdMethod.invoke(ev, displayId);
            }
            if (sInputManager != null && sInjectInputEventMethod != null) {
                sInjectInputEventMethod.invoke(sInputManager, ev, 0);
            }
            ev.recycle();
        } catch (Throwable ignored) {}
    }

    private static void injectRightClickOnDisplay(int displayId, float x, float y) {
        try {
            if (sInputManager == null || sInjectInputEventMethod == null) {
                initReflectionHandles();
            }
            long downTime = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE; // 3

            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = 1.0f;
            coords[0].size = 1.0f;

            // Source 12290 = SOURCE_MOUSE (8194) | SOURCE_TOUCHSCREEN (4098), matching Samsung DeXMode.java
            int source = 12290;
            int flags = (displayId == 0) ? MOTION_FLAG_FROM_WFD : 0;
            int[][] steps = new int[][] {
                { MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_SECONDARY },
                { MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_SECONDARY },
                { MotionEvent.ACTION_BUTTON_RELEASE, 0 },
                { MotionEvent.ACTION_UP, 0 }
            };
            for (int i = 0; i < steps.length; i++) {
                MotionEvent ev = MotionEvent.obtain(
                        downTime, downTime + i, steps[i][0], 1, props, coords,
                        0, steps[i][1], 1.0f, 1.0f, 0, 0, source, flags
                );
                if (sKeyEventSetDisplayIdMethod != null) {
                    sKeyEventSetDisplayIdMethod.invoke(ev, displayId);
                }
                if (sInputManager != null && sInjectInputEventMethod != null) {
                    sInjectInputEventMethod.invoke(sInputManager, ev, 0);
                }
                ev.recycle();
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static void injectKeyEventOnDisplay(int displayId, long downTime, long eventTime, int action, int keyCode, int metaState) {
        try {
            if (sInputManager == null || sInjectInputEventMethod == null) {
                initReflectionHandles();
            }
            KeyEvent ev = null;
            if (sKeyEventObtainMethod != null) {
                ev = (KeyEvent) sKeyEventObtainMethod.invoke(
                        null,
                        downTime, eventTime, action, keyCode, 0, metaState,
                        0, 0, 134217728, 257, displayId, null
                );
            }
            if (ev == null) {
                ev = new KeyEvent(downTime, eventTime, action, keyCode, 0, metaState, 0, 0, 134217728, 257);
                if (sKeyEventSetDisplayIdMethod != null) {
                    sKeyEventSetDisplayIdMethod.invoke(ev, displayId);
                }
            }
            if (sInputManager != null && sInjectInputEventMethod != null) {
                sInjectInputEventMethod.invoke(sInputManager, ev, 0);
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static boolean setClipboardText(String text) {
        try {
            if (sClipboardService == null) initReflectionHandles();
            if (sClipboardService == null) return false;
            ClipData clip = ClipData.newPlainText("Samport", text != null ? text : "");
            for (Method m : sClipboardService.getClass().getMethods()) {
                if ("setPrimaryClip".equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    Object[] args = new Object[pts.length];
                    boolean firstString = true;
                    for (int i = 0; i < pts.length; i++) {
                        Class<?> pt = pts[i];
                        if (ClipData.class.isAssignableFrom(pt)) {
                            args[i] = clip;
                        } else if (pt == String.class) {
                            if (firstString) {
                                args[i] = "com.android.shell";
                                firstString = false;
                            } else {
                                args[i] = null;
                            }
                        } else if (pt == int.class) {
                            args[i] = 0;
                        } else if (pt == boolean.class) {
                            args[i] = true;
                        } else {
                            args[i] = null;
                        }
                    }
                    m.invoke(sClipboardService, args);
                    return true;
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
        return false;
    }

    private static String getClipboardText() {
        try {
            if (sClipboardService == null) initReflectionHandles();
            if (sClipboardService == null) return "";
            for (Method m : sClipboardService.getClass().getMethods()) {
                if ("getPrimaryClip".equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    Object[] args = new Object[pts.length];
                    boolean firstString = true;
                    for (int i = 0; i < pts.length; i++) {
                        Class<?> pt = pts[i];
                        if (pt == String.class) {
                            if (firstString) {
                                args[i] = "com.android.shell";
                                firstString = false;
                            } else {
                                args[i] = null;
                            }
                        } else if (pt == int.class) {
                            args[i] = 0;
                        } else if (pt == boolean.class) {
                            args[i] = true;
                        } else {
                            args[i] = null;
                        }
                    }
                    Object res = m.invoke(sClipboardService, args);
                    if (res instanceof ClipData) {
                        ClipData cd = (ClipData) res;
                        if (cd.getItemCount() > 0 && cd.getItemAt(0).getText() != null) {
                            return cd.getItemAt(0).getText().toString();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
        return "";
    }

    // -----------------------------------------------------------------------
    // Samport Continuity Suite Engine (Telemetry, Calls, Media, Hotspot, DND, Screenshot & Image Clipboard)
    // -----------------------------------------------------------------------

    private static void startContinuityMonitorThread() {
        Thread t = new Thread(() -> {
            try {
                // Auto-grant NotificationListenerService permission once on startup
                runShell("cmd notification allow_listener com.fold8.dex/com.fold8.dex.SamportNotificationService >/dev/null 2>&1");
            } catch (Throwable ignored) {}

            while (true) {
                try {
                    long now = System.currentTimeMillis();
                    // Zero-CPU Idle Sleep: when no Mac/PC has polled in the last 12 seconds, do ZERO work!
                    if (sLastClientPollTime > 0L && (now - sLastClientPollTime) <= 12000L) {
                        updateFastSysfsTelemetry();
                        updateZeroForkBinderTelemetry(now);
                    }
                    Thread.sleep(5000);
                } catch (Throwable ignored) {
                    try { Thread.sleep(3000); } catch (InterruptedException ignored2) {}
                }
            }
        }, "SamportContinuityMonitor");
        t.setDaemon(true);
        t.start();
    }

    private static String readFirstLineFast(String path) {
        File f = new File(path);
        if (!f.exists() || !f.canRead()) return "";
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line = br.readLine();
            return line != null ? line.trim() : "";
        } catch (Throwable e) {
            return "";
        }
    }

    private static void updateFastSysfsTelemetry() {
        boolean gotBattery = false;
        boolean gotStatus = false;

        // 1. Primary (0 forks, ~0.1ms, bypasses sysfs SELinux denials on Galaxy S23/S24/S25/Fold6/7/8):
        //    In-process Binder IBatteryPropertiesRegistrar.getProperty(CAPACITY=4, STATUS=6)
        if (sBatteryPropertiesRegistrar != null && sBatteryGetPropertyMethod != null
                && sBatteryPropertyClass != null && sBatteryPropertyGetLongMethod != null) {
            try {
                Object capProp = sBatteryPropertyClass.getDeclaredConstructor().newInstance();
                Object resCap = sBatteryGetPropertyMethod.invoke(sBatteryPropertiesRegistrar, 4, capProp);
                if (!(resCap instanceof Integer) || ((Integer) resCap) == 0) {
                    long capVal = (Long) sBatteryPropertyGetLongMethod.invoke(capProp);
                    if (capVal >= 0 && capVal <= 100) {
                        sBatteryPct = (int) capVal;
                        gotBattery = true;
                    }
                }
                Object stProp = sBatteryPropertyClass.getDeclaredConstructor().newInstance();
                Object resSt = sBatteryGetPropertyMethod.invoke(sBatteryPropertiesRegistrar, 6, stProp);
                if (!(resSt instanceof Integer) || ((Integer) resSt) == 0) {
                    long stVal = (Long) sBatteryPropertyGetLongMethod.invoke(stProp);
                    // BatteryManager.BATTERY_STATUS_CHARGING = 2, BATTERY_STATUS_FULL = 5
                    if (stVal >= 1 && stVal <= 5) {
                        sIsCharging = (stVal == 2 || stVal == 5) ? 1 : 0;
                        gotStatus = true;
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 2. Secondary (0 forks): direct sysfs read when permitted by kernel SELinux
        if (!gotBattery) {
            String cap = readFirstLineFast("/sys/class/power_supply/battery/capacity");
            if (!cap.isEmpty()) {
                try {
                    int v = Integer.parseInt(cap);
                    if (v >= 0 && v <= 100) {
                        sBatteryPct = v;
                        gotBattery = true;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (!gotStatus) {
            String st = readFirstLineFast("/sys/class/power_supply/battery/status").toLowerCase();
            if (!st.isEmpty()) {
                sIsCharging = (st.contains("charging") || st.contains("full")) ? 1 : 0;
                gotStatus = true;
            }
        }

        // 3. Final fallback (throttled to max once per 15s): `dumpsys battery`
        if (!gotBattery || !gotStatus) {
            long now = System.currentTimeMillis();
            if (now - sLastBatteryDumpsysTime >= 15000L || sBatteryPct < 0) {
                sLastBatteryDumpsysTime = now;
                try {
                    String out = runShellMultiline("dumpsys battery 2>/dev/null");
                    for (String line : out.split("\n")) {
                        String t = line.trim();
                        if (t.startsWith("level:")) {
                            int v = Integer.parseInt(t.substring("level:".length()).trim());
                            if (v >= 0 && v <= 100) sBatteryPct = v;
                        } else if (t.startsWith("status:")) {
                            int stCode = Integer.parseInt(t.substring("status:".length()).trim());
                            sIsCharging = (stCode == 2 || stCode == 5) ? 1 : 0;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }

        boolean apUp = "up".equalsIgnoreCase(readFirstLineFast("/sys/class/net/swlan0/operstate"))
                || "up".equalsIgnoreCase(readFirstLineFast("/sys/class/net/ap0/operstate"))
                || "up".equalsIgnoreCase(readFirstLineFast("/sys/class/net/wlan1/operstate"));
        sHotspotActive = apUp ? 1 : 0;
    }

    /**
     * Zero-fork in-process Binder reflection telemetry (0 shell forks, ~0.0% CPU):
     * - DND via INotificationManager.getZenMode()
     * - Incoming call via ITelecomService.isRinging() (only queries caller number if actually ringing)
     * - Media via IAudioService.isMusicActive() (only refreshes track metadata when audio is actively playing, max once per 12s)
     */
    private static void updateZeroForkBinderTelemetry(long nowMs) {
        // 1. Do Not Disturb (0 forks)
        if (sNotificationManager != null) {
            try {
                Method m = sNotificationManager.getClass().getMethod("getZenMode");
                Object res = m.invoke(sNotificationManager);
                if (res instanceof Integer) {
                    sDndActive = (((Integer) res) > 0) ? 1 : 0;
                }
            } catch (Throwable ignored) {}
        }

        // 2. Incoming Call State (0 forks while idle; only reads caller ID when phone is actually ringing)
        boolean ringing = false;
        if (sTelecomService != null) {
            try {
                for (Method m : sTelecomService.getClass().getMethods()) {
                    if ("isRinging".equals(m.getName())) {
                        Class<?>[] pts = m.getParameterTypes();
                        Object res = (pts.length == 1 && pts[0] == String.class)
                                ? m.invoke(sTelecomService, "com.android.shell")
                                : (pts.length == 0 ? m.invoke(sTelecomService) : null);
                        if (res instanceof Boolean) {
                            ringing = (Boolean) res;
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (ringing) {
            if (sCallState != 1) {
                String foundNum = "";
                try {
                    String callOut = runShell("dumpsys telephony.registry | grep -E 'mCallIncomingNumber=' | head -n 2");
                    for (String token : callOut.split("\\s+")) {
                        if (token.startsWith("mCallIncomingNumber=")) {
                            String num = token.substring("mCallIncomingNumber=".length()).trim();
                            if (!num.isEmpty()) { foundNum = num; break; }
                        }
                    }
                } catch (Throwable ignored) {}
                sCallerNumber = foundNum;
            }
            sCallState = 1;
        } else {
            sCallState = 0;
            sCallerNumber = "";
        }

        // 3. Music Playing & Metadata (0 forks when no audio is playing; throttled to 12s when playing)
        boolean musicActive = false;
        if (sAudioService != null) {
            try {
                Method m = sAudioService.getClass().getMethod("isMusicActive");
                Object res = m.invoke(sAudioService);
                if (res instanceof Boolean) {
                    musicActive = (Boolean) res;
                }
            } catch (Throwable ignored) {}
        }
        sMediaPlaying = musicActive ? 1 : 0;
        if (musicActive && (nowMs - sLastMediaShellPollTime) >= 12000L) {
            sLastMediaShellPollTime = nowMs;
            try {
                String mediaOut = runShell("dumpsys media_session | grep -E 'description=' | head -n 2");
                int descIdx = mediaOut.indexOf("description=");
                if (descIdx >= 0) {
                    String sub = mediaOut.substring(descIdx + "description=".length()).trim();
                    String[] parts = sub.split(",");
                    String title = (parts.length >= 1) ? parts[0].trim() : "";
                    String artist = (parts.length >= 2) ? parts[1].trim() : "";
                    if (!title.isEmpty() && !"null".equalsIgnoreCase(title)) {
                        sMediaTitle = title;
                        sMediaArtist = (!"null".equalsIgnoreCase(artist)) ? artist : "";
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void setWifiHotspotEnabled(boolean enable) {
        sHotspotActive = enable ? 1 : 0;
        new Thread(() -> {
            if (enable) {
                runShell("cmd connectivity start-tethering wifi >/dev/null 2>&1 || cmd wifi start-softap >/dev/null 2>&1");
            } else {
                runShell("cmd connectivity stop-tethering wifi >/dev/null 2>&1; cmd wifi stop-softap >/dev/null 2>&1");
            }
        }, "SamportHotspotToggle").start();
    }

    private static void setDoNotDisturbEnabled(boolean enable) {
        sDndActive = enable ? 1 : 0;
        new Thread(() -> {
            if (enable) {
                runShell("cmd notification set_dnd priority >/dev/null 2>&1 || settings put global zen_mode 1");
            } else {
                runShell("cmd notification set_dnd off >/dev/null 2>&1; settings put global zen_mode 0");
            }
        }, "SamportDndToggle").start();
    }

    private static void triggerFindMyPhoneRing(boolean startRing) {
        if (!startRing) {
            sIsRingingFindPhone = false;
            return;
        }
        if (sIsRingingFindPhone) return;
        sIsRingingFindPhone = true;
        new Thread(() -> {
            saveOriginalMusicVolumeIfNeeded();
            runShell("cmd media_session volume --stream 3 --set 15 >/dev/null 2>&1; cmd media_session volume --stream 2 --set 15 >/dev/null 2>&1");
            for (int i = 0; i < 6 && sIsRingingFindPhone; i++) {
                runShell("input keyevent 224; cmd vibrator_manager synced -d 800 oneshot 800 255 >/dev/null 2>&1; "
                        + "am start -a android.intent.action.VIEW -d \"content://settings/system/ringtone\" >/dev/null 2>&1 || "
                        + "cmd notification post -S bigtext -t \"Samport Find My Fold8\" \"samport_ring\" \"Đang đổ chuông tìm điện thoại từ máy tính!\" >/dev/null 2>&1");
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
            }
            sIsRingingFindPhone = false;
        }, "SamportFindPhoneThread").start();
    }

    private static void handleIncomingCallAction(final String action) {
        new Thread(() -> {
            if ("ANSWER_SPEAKER".equals(action)) {
                runShell("cmd telecom accept-ringing-call >/dev/null 2>&1 || input keyevent 5");
                try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                if (sAudioService != null) {
                    try {
                        Method setSpeaker = sAudioService.getClass().getMethod("setSpeakerphoneOn", boolean.class);
                        setSpeaker.invoke(sAudioService, true);
                    } catch (Throwable ignored) {}
                }
            } else if ("REJECT".equals(action)) {
                runShell("cmd telecom end-call >/dev/null 2>&1 || input keyevent 6");
            } else if ("REJECT_SMS".equals(action)) {
                String caller = sCallerNumber;
                runShell("cmd telecom end-call >/dev/null 2>&1 || input keyevent 6");
                if (caller != null && !caller.isEmpty() && caller.matches("^[+0-9\\- ]+$")) {
                    String cleanNum = caller.replaceAll("\\s+", "");
                    boolean isVi = "vi".equalsIgnoreCase(java.util.Locale.getDefault().getLanguage());
                    String smsText = isVi
                            ? "Tôi đang bận, tôi sẽ gọi lại cho bạn sau nhé!"
                            : "I'm busy right now. I'll call you back shortly.";
                    runShell("am start -a android.intent.action.SENDTO -d \"smsto:" + cleanNum
                            + "\" --es sms_body \"" + smsText + "\" >/dev/null 2>&1");
                }
            }
        }, "SamportCallAction").start();
    }

    private static String detectActivePhoneUrl() {
        // Zero-fork clipboard URL extraction (avoids heavy `dumpsys activity` forks & broken-pipe stderr noise)
        String clip = getClipboardText();
        if (clip != null && !clip.isEmpty()) {
            Matcher m = URL_EXTRACT_PATTERN.matcher(clip);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "";
    }

    private static byte[] captureDisplayPngBytes(int displayId) {
        try {
            runShell("rm -f /data/local/tmp/samport_sc*.png; /system/bin/screencap -a -p /data/local/tmp/samport_sc.png >/dev/null 2>&1 || /system/bin/screencap -p /data/local/tmp/samport_sc.png >/dev/null 2>&1");
            File tmpDir = new File("/data/local/tmp");
            File[] files = tmpDir.listFiles();
            File bestFile = null;
            long bestSize = 0L;
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    if (name.startsWith("samport_sc") && name.endsWith(".png") && f.isFile()) {
                        long len = f.length();
                        if (len > bestSize) {
                            bestSize = len;
                            bestFile = f;
                        }
                    }
                }
            }
            if (bestFile == null) {
                runShell("/system/bin/screencap -p /data/local/tmp/samport_sc.png >/dev/null 2>&1");
                File single = new File("/data/local/tmp/samport_sc.png");
                if (single.exists() && single.length() > 64) {
                    bestFile = single;
                    bestSize = single.length();
                }
            }
            if (bestFile != null && bestSize > 64) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream((int) bestSize);
                try (FileInputStream fis = new FileInputStream(bestFile)) {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = fis.read(buf)) >= 0) {
                        bos.write(buf, 0, r);
                    }
                }
                runShell("rm -f /data/local/tmp/samport_sc*.png");
                byte[] out = bos.toByteArray();
                if (out.length > 64 && out[0] == (byte) 0x89 && out[1] == (byte) 0x50) {
                    return out;
                }
            }
            runShell("rm -f /data/local/tmp/samport_sc*.png");
        } catch (Throwable t) {
            t.printStackTrace();
        }
        return null;
    }

    private static byte[] readLatestPhoneImageBytes() {
        String[] dirs = new String[]{
            "/sdcard/Pictures/Samport",
            "/sdcard/DCIM/Screenshots",
            "/sdcard/Pictures/Screenshots",
            "/sdcard/Download"
        };
        File newest = null;
        long newestTime = 0L;
        for (String d : dirs) {
            File dir = new File(d);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile()) continue;
                String low = f.getName().toLowerCase();
                if (low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".webp")) {
                    long mtime = f.lastModified();
                    if (mtime > newestTime && f.length() > 64 && f.length() < 35 * 1024 * 1024) {
                        newestTime = mtime;
                        newest = f;
                    }
                }
            }
        }
        if (newest == null) {
            return captureDisplayPngBytes(getDeXDisplayId());
        }
        try (FileInputStream fis = new FileInputStream(newest);
             ByteArrayOutputStream bos = new ByteArrayOutputStream((int) newest.length())) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = fis.read(buf)) >= 0) {
                bos.write(buf, 0, r);
            }
            return bos.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    private static String saveAndPasteClipboardImageOnPhone(byte[] imgBytes) {
        try {
            File dir = new File("/sdcard/Pictures/Samport");
            if (!dir.exists()) dir.mkdirs();
            String fileName = "Samport_Clipboard_" + System.currentTimeMillis() + ".png";
            File dest = new File(dir, fileName);
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                fos.write(imgBytes);
                fos.flush();
            }
            File latest = new File("/sdcard/Download/Samport_Clipboard.png");
            try (FileOutputStream fos2 = new FileOutputStream(latest)) {
                fos2.write(imgBytes);
                fos2.flush();
            }
            final String absPath = dest.getAbsolutePath();
            new Thread(() -> {
                runShell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file://" + absPath + "\" >/dev/null 2>&1");
                runShell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file:///sdcard/Download/Samport_Clipboard.png\" >/dev/null 2>&1");
            }).start();
            return absPath;
        } catch (Throwable t) {
            t.printStackTrace();
            return "";
        }
    }

    private static String encodeBase64Utf8(String s) {
        if (s == null || s.isEmpty()) return "";
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String decodeBase64Utf8(String b64) {
        if (b64 == null || b64.isEmpty()) return "";
        try {
            return new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "";
        }
    }

    private static boolean isDeviceInteractive() {
        if (sPowerManagerService != null && sIsInteractiveMethod != null) {
            try {
                Object res = sIsInteractiveMethod.invoke(sPowerManagerService);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            } catch (Throwable ignored) {}
        }
        try {
            String out = runShell("dumpsys power 2>/dev/null | grep -m1 'mWakefulness='");
            return out != null && out.contains("Awake");
        } catch (Throwable ignored) {}
        return true;
    }

    private static void wakeDeviceUp() {
        runShell("input keyevent 224 >/dev/null 2>&1");
    }

    private static void pokeUserActivityThrottled(boolean wakeIfDozingUnlocked) {
        if (sActiveWfdMode != 0) return;
        long now = SystemClock.uptimeMillis();
        if (now - sLastUserActivityPokeMs < 8000L) return;
        sLastUserActivityPokeMs = now;
        if (wakeIfDozingUnlocked && !isDeviceInteractive()) {
            // Wake screen natively (NEVER dismisses Keyguard! If Keyguard is locked, user sees real Android Lockscreen)
            logAction("POWER", "Desktop input while phone Dozing -> waking display natively (keyguard=" + isAndroidKeyguardLocked() + ")");
            wakeDeviceUp();
            return;
        }
        if (sPowerManagerService != null && sUserActivityMethod != null) {
            try {
                if (sUserActivityArity == 4) {
                    sUserActivityMethod.invoke(sPowerManagerService, 0, now, 0, 0);
                } else if (sUserActivityArity == 3) {
                    sUserActivityMethod.invoke(sPowerManagerService, now, 0, 0);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isAndroidKeyguardLocked() {
        if (sWindowManagerService != null && sIsKeyguardLockedMethod != null) {
            try {
                Object res = sIsKeyguardLockedMethod.invoke(sWindowManagerService);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            } catch (Throwable ignored) {}
        }
        try {
            String out = runShell("dumpsys window policy 2>/dev/null | grep -m1 'showing='");
            return out != null && out.contains("showing=true");
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Continuous Mirror Lifecycle Watcher (runs for the ENTIRE Mirror session expectedGen):
     * - Watches Android OS's real wakefulness (IPowerManager.isInteractive()) and Lockscreen
     *   (IWindowManager.isKeyguardLocked()) via zero-fork Binder reflection every 250ms.
     * - Whenever Android sleeps, enters AOD/Dozing, or locks (timeout, Device Admin policy, etc.):
     *   IMMEDIATELY releases EVIOCGRAB (touch + Power key), StatusBar disable, and SurfaceControl curtain
     *   so the user can always wake & unlock natively with Power / Fingerprint / Face / PIN!
     * - Whenever Android is awake & unlocked again: raises the curtain & input isolation,
     *   and automatically resizes the curtain if the user folds/unfolds Display 0 mid-session.
     */
    private static void startMirrorLifecycleWatcher(final long expectedGen) {
        Thread t = new Thread(() -> {
            logAction("MIRROR_STATE", "Started continuous Mirror lifecycle watcher (gen=" + expectedGen + ")");
            boolean lastDeferred = !sMirrorCurtainActive;
            while (sWfdSessionGeneration == expectedGen && sActiveWfdMode == 0) {
                try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                if (sWfdSessionGeneration != expectedGen || sActiveWfdMode != 0) return;

                boolean awake = isDeviceInteractive();
                boolean locked = isAndroidKeyguardLocked();
                if (!awake || locked) {
                    if (sMirrorCurtainActive || sCurtainSurfaceControl != null || !lastDeferred) {
                        lastDeferred = true;
                        logAction("MIRROR_STATE", "Android sleeping/locked (awake=" + awake + ", locked=" + locked
                                + ", gen=" + expectedGen + ") -> releasing curtain & EVIOCGRAB for native wake/unlock");
                        deactivateMirrorCurtainAndGrab();
                    }
                } else {
                    if (!sMirrorCurtainActive || sCurtainSurfaceControl == null) {
                        lastDeferred = false;
                        logAction("MIRROR_STATE", "Android awake & unlocked (gen=" + expectedGen
                                + ") -> raising remote status curtain & input isolation");
                        activateMirrorCurtainAndGrab(expectedGen);
                    } else {
                        // Detect fold / unfold panel dimension changes while Mirror curtain is active
                        int[] dims = getCurrentPanelDimensions();
                        if (dims[0] > 0 && dims[1] > 0 && (dims[0] != sCurtainWidth || dims[1] != sCurtainHeight)) {
                            logAction("CURTAIN", "Display 0 panel size changed (" + sCurtainWidth + "x" + sCurtainHeight
                                    + " -> " + dims[0] + "x" + dims[1] + ") -> resizing curtain");
                            showSurfaceControlMirrorCurtain();
                        }
                    }
                }
            }
            logAction("MIRROR_STATE", "Mirror lifecycle watcher stopped (gen=" + expectedGen + ")");
        }, "SamportMirrorLifecycle-" + expectedGen);
        t.setDaemon(true);
        t.start();
    }

    private static void loadPersistedRemoteConfig() {
        try {
            File f = new File("/data/local/tmp/samport_state.conf");
            if (!f.exists() || !f.canRead()) return;
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("ready=")) {
                        sRemoteReady = "1".equals(line.substring("ready=".length()).trim()) ? 1 : 0;
                    } else if (line.startsWith("mode=")) {
                        sPreferredWfdMode = "0".equals(line.substring("mode=".length()).trim()) ? 0 : 2;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void savePersistedRemoteConfig() {
        try {
            File f = new File("/data/local/tmp/samport_state.conf");
            String content = "ready=" + sRemoteReady + "\nmode=" + sPreferredWfdMode + "\n";
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (Throwable ignored) {}
    }

    private static void logAction(String category, String message) {
        if (message == null) return;
        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date());
        String cat = (category != null && !category.isEmpty()) ? category.toUpperCase(java.util.Locale.US) : "INFO";
        String line = ts + " [" + cat + "] " + message.replace('\n', ' ').replace('\r', ' ') + "\n";
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        synchronized (sLogLock) {
            String[] paths = new String[]{
                "/sdcard/Documents/Samport/samport_phone.log",
                "/data/local/tmp/samport_actions.log"
            };
            for (String p : paths) {
                try {
                    File f = new File(p);
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    if (f.exists() && f.length() > 2 * 1024 * 1024L) {
                        File rot = new File(p + ".1");
                        if (rot.exists()) rot.delete();
                        f.renameTo(rot);
                    }
                    try (FileOutputStream fos = new FileOutputStream(f, true)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    private static byte[] readPhoneLogTailBytes(int maxBytes) {
        synchronized (sLogLock) {
            String[] paths = new String[]{
                "/sdcard/Documents/Samport/samport_phone.log",
                "/data/local/tmp/samport_actions.log"
            };
            for (String p : paths) {
                File f = new File(p);
                if (!f.exists() || !f.canRead() || f.length() <= 0) continue;
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    long len = raf.length();
                    int toRead = (int) Math.min(len, maxBytes);
                    raf.seek(len - toRead);
                    byte[] buf = new byte[toRead];
                    raf.readFully(buf);
                    return buf;
                } catch (Throwable ignored) {}
            }
        }
        return new byte[0];
    }

    private static String runShellMultiline(String command) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            p.waitFor();
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    // -----------------------------------------------------------------------
    // Pairing authentication and encryption
    //
    // A computer installs a random 32-byte key over ADB (an already-authenticated channel)
    // into PAIRING_KEYS_DIR, which is only accessible to the shell user. Remote TCP clients
    // then run a mutual challenge-response (ctx = "samport-auth-v2"):
    //   C -> S: "AUT2" || keyId(8) || cNonce(16)
    //   S -> C: "CHAL" || sNonce(16) || HMAC(key, ctx || cNonce || sNonce || "server")
    //   C -> S: HMAC(key, ctx || cNonce || sNonce || "client")
    //   S -> C: "AUOK"  (or "AUNO" and close)
    // Both sides then derive per-direction session keys
    //   kC2S = HMAC(key, "samport-tcp-v1|c2s" || cNonce || sNonce), kS2C likewise with "s2c"
    // and exchange AES-256-GCM records: length(4, BE) || ciphertext || tag(16), with nonce =
    // 4 zero bytes || 8-byte record counter (separate counter per direction).
    // -----------------------------------------------------------------------

    private static final String PAIRING_KEYS_DIR = "/data/local/tmp/samport_keys";
    private static final byte[] AUTH_CONTEXT = "samport-auth-v2".getBytes(StandardCharsets.US_ASCII);
    private static final int PAIRING_KEY_LEN = 32;
    private static final int AUTH_NONCE_LEN = 16;
    private static final int KEY_ID_LEN = 8;
    static final int GCM_TAG_LEN = 16;
    static final int MAX_RECORD_PLAINTEXT = 16384;
    private static final java.security.SecureRandom sSecureRandom = new java.security.SecureRandom();
    private static volatile long sLastUdpRejectLogMs = 0;

    private static boolean isLoopbackPeer(Socket sock) {
        InetAddress addr = sock.getInetAddress();
        return addr != null && addr.isLoopbackAddress();
    }

    private static String peerDescription(Socket sock) {
        InetAddress addr = sock.getInetAddress();
        return addr != null ? addr.getHostAddress() : "?";
    }

    private static String sanitizeHeaderForLog(byte[] magic) {
        StringBuilder sb = new StringBuilder();
        for (byte b : magic) {
            int c = b & 0xff;
            sb.append(c >= 0x20 && c < 0x7f ? (char) c : '.');
        }
        return sb.toString();
    }

    private static void logUnauthenticatedUdpRejection(InetAddress from) {
        long now = SystemClock.elapsedRealtime();
        if (now - sLastUdpRejectLogMs < 10000L) return; // avoid log flooding
        sLastUdpRejectLogMs = now;
        logAction("SECURITY", "Rejected unauthenticated UDP command from " + (from != null ? from.getHostAddress() : "?"));
    }

    private static List<byte[]> loadPairingKeys() {
        List<byte[]> keys = new ArrayList<>();
        File[] files = new File(PAIRING_KEYS_DIR).listFiles();
        if (files == null) return keys;
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".key") || f.length() != PAIRING_KEY_LEN) continue;
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] k = new byte[PAIRING_KEY_LEN];
                int off = 0;
                while (off < k.length) {
                    int r = fis.read(k, off, k.length - off);
                    if (r < 0) break;
                    off += r;
                }
                if (off == k.length) keys.add(k);
            } catch (Throwable ignored) {}
        }
        return keys;
    }

    private static byte[] hmacSha256(byte[] key, byte[]... parts) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] pairingKeyId(byte[] key) throws Exception {
        return java.util.Arrays.copyOf(java.security.MessageDigest.getInstance("SHA-256").digest(key), KEY_ID_LEN);
    }

    /** Runs the mutual handshake; returns {kC2S, kS2C} on success, or null. */
    private static byte[][] performAuthHandshake(DataInputStream in, OutputStream out) throws java.io.IOException {
        byte[] keyId = new byte[KEY_ID_LEN];
        byte[] cNonce = new byte[AUTH_NONCE_LEN];
        in.readFully(keyId);
        in.readFully(cNonce);
        try {
            byte[] key = null;
            for (byte[] k : loadPairingKeys()) {
                if (java.security.MessageDigest.isEqual(pairingKeyId(k), keyId)) key = k;
            }
            if (key == null) {
                out.write(ascii("AUNO"));
                out.flush();
                return null;
            }
            byte[] sNonce = new byte[AUTH_NONCE_LEN];
            sSecureRandom.nextBytes(sNonce);
            out.write(ascii("CHAL"));
            out.write(sNonce);
            out.write(hmacSha256(key, AUTH_CONTEXT, cNonce, sNonce, ascii("server")));
            out.flush();

            byte[] clientProof = new byte[32];
            in.readFully(clientProof);
            boolean ok = java.security.MessageDigest.isEqual(
                    hmacSha256(key, AUTH_CONTEXT, cNonce, sNonce, ascii("client")), clientProof);
            out.write(ascii(ok ? "AUOK" : "AUNO"));
            out.flush();
            if (!ok) return null;
            return new byte[][] {
                    hmacSha256(key, ascii("samport-tcp-v1|c2s"), cNonce, sNonce),
                    hmacSha256(key, ascii("samport-tcp-v1|s2c"), cNonce, sNonce)
            };
        } catch (java.io.IOException e) {
            throw e;
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] recordNonce(long counter) {
        byte[] n = new byte[12];
        for (int i = 0; i < 8; i++) n[4 + i] = (byte) (counter >>> (56 - 8 * i));
        return n;
    }

    /** Decrypts AES-256-GCM records; any tampering, reordering or replay throws IOException. */
    static final class GcmRecordInputStream extends InputStream {
        private final DataInputStream src;
        private final javax.crypto.spec.SecretKeySpec key;
        private long counter = 0;
        private byte[] buf = new byte[0];
        private int pos = 0;
        private boolean eof = false;

        GcmRecordInputStream(DataInputStream src, byte[] key) {
            this.src = src;
            this.key = new javax.crypto.spec.SecretKeySpec(key, "AES");
        }

        private boolean fill() throws java.io.IOException {
            while (pos >= buf.length) {
                if (eof) return false;
                int len;
                try {
                    len = src.readInt();
                } catch (java.io.EOFException e) {
                    eof = true;
                    return false;
                }
                if (len < GCM_TAG_LEN || len > MAX_RECORD_PLAINTEXT + GCM_TAG_LEN) {
                    throw new java.io.IOException("bad record length");
                }
                byte[] ct = new byte[len];
                src.readFully(ct);
                try {
                    javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(javax.crypto.Cipher.DECRYPT_MODE, key,
                            new javax.crypto.spec.GCMParameterSpec(GCM_TAG_LEN * 8, recordNonce(counter++)));
                    buf = c.doFinal(ct);
                } catch (Throwable t) {
                    throw new java.io.IOException("record authentication failed");
                }
                pos = 0;
            }
            return true;
        }

        @Override
        public int read() throws java.io.IOException {
            if (!fill()) return -1;
            return buf[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            if (len == 0) return 0;
            if (!fill()) return -1;
            int n = Math.min(len, buf.length - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public int available() {
            return buf.length - pos;
        }
    }

    /** Encrypts each write into one or more AES-256-GCM records (wrap in a BufferedOutputStream). */
    static final class GcmRecordOutputStream extends OutputStream {
        private final OutputStream dst;
        private final javax.crypto.spec.SecretKeySpec key;
        private long counter = 0;

        GcmRecordOutputStream(OutputStream dst, byte[] key) {
            this.dst = dst;
            this.key = new javax.crypto.spec.SecretKeySpec(key, "AES");
        }

        @Override
        public void write(int b) throws java.io.IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws java.io.IOException {
            while (len > 0) {
                int n = Math.min(len, MAX_RECORD_PLAINTEXT);
                byte[] ct;
                try {
                    javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(javax.crypto.Cipher.ENCRYPT_MODE, key,
                            new javax.crypto.spec.GCMParameterSpec(GCM_TAG_LEN * 8, recordNonce(counter++)));
                    ct = c.doFinal(b, off, n);
                } catch (Throwable t) {
                    throw new java.io.IOException("record encryption failed");
                }
                dst.write(new byte[] {(byte) (ct.length >>> 24), (byte) (ct.length >>> 16), (byte) (ct.length >>> 8), (byte) ct.length});
                dst.write(ct);
                off += n;
                len -= n;
            }
        }

        @Override
        public void flush() throws java.io.IOException {
            dst.flush();
        }
    }

    /**
     * Runs a program directly with the given argv, without /system/bin/sh.
     * Use this whenever any argument can contain data received from the network.
     */
    private static String runCommand(String... argv) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(line.trim());
                }
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("EXC:").append(t.getMessage());
        }
        return sb.toString();
    }

    /**
     * Returns a normalized http(s) URL, or null if the input is not a well-formed
     * http/https URL with a host, or contains control characters.
     */
    private static String sanitizeHttpUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > 8192) return null;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c < 0x20 || c == 0x7f) return null;
        }
        try {
            java.net.URI uri = new java.net.URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(java.util.Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            return uri.toASCIIString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String runShell(String command) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(line.trim());
                }
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("EXC:").append(t.getMessage());
        }
        return sb.toString();
    }
}
