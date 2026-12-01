package com.fold8.dex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.TileService;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Method;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public final class DeXBridgeService extends Service {
    public static final String ACTION_STATE_UPDATED = "com.fold8.dex.ACTION_STATE_UPDATED";
    private static final String CHANNEL_ID = "fold8_dex_bridge";
    private static final int NOTIF_ID = 7236;

    private volatile boolean isRunning = false;
    private DatagramSocket udpSocket;
    private Thread listenerThread;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private View mirrorOverlayView = null;

    public static void startIfEnabled(Context context) {
        try {
            Intent intent = new Intent(context, DeXBridgeService.class);
            context.startForegroundService(intent);
        } catch (Throwable ignored) {
            try {
                context.startService(new Intent(context, DeXBridgeService.class));
            } catch (Throwable ignored2) {}
        }
    }

    public static void notifyTileUpdate(Context context) {
        try {
            TileService.requestListeningState(context, new ComponentName(context, DeXTileService.class));
        } catch (Throwable ignored) {}
        try {
            Intent bcast = new Intent(ACTION_STATE_UPDATED);
            bcast.setPackage(context.getPackageName());
            context.sendBroadcast(bcast);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundWithNotif(DeXController.tr("Sẵn sàng kết nối Samsung DeX với MacBook", "Ready to connect Samsung DeX to MacBook"));
        startUdpListener();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundWithNotif(DeXController.isDeXMarkedActive(this)
                ? DeXController.tr("Đang phát Samsung DeX sang MacBook", "Streaming Samsung DeX to MacBook")
                : DeXController.tr("Sẵn sàng kết nối Samsung DeX với MacBook", "Ready to connect Samsung DeX to MacBook"));
        if (!isRunning) {
            startUdpListener();
        }
        return START_STICKY;
    }

    private void startForegroundWithNotif(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID,
                        "Samport Wireless DeX Bridge",
                        NotificationManager.IMPORTANCE_LOW
                );
                ch.setDescription("Giữ kết nối tự động giữa Samport và MacBook DeX");
                nm.createNotificationChannel(ch);
            }
            Intent openIntent = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 0, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
            Notification notif = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Samport — Samsung Wireless DeX")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_share)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {}
    }

    private void startUdpListener() {
        isRunning = true;
        listenerThread = new Thread(() -> {
            try {
                DatagramSocket sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.bind(new InetSocketAddress(DeXController.APK_UDP_PORT));
                udpSocket = sock;
                byte[] buf = new byte[1024];

                while (isRunning && !sock.isClosed()) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                    String senderIP = pkt.getAddress().getHostAddress();
                    if (senderIP != null && !senderIP.isEmpty() && !"127.0.0.1".equals(senderIP)) {
                        DeXController.saveMacIP(DeXBridgeService.this, senderIP);
                    }
                    handleIncomingUdp(sock, pkt, msg, senderIP);
                }
            } catch (Throwable ignored) {
            } finally {
                isRunning = false;
            }
        }, "Fold8DeXUdpBridge");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    private void handleIncomingUdp(DatagramSocket sock, DatagramPacket pkt, String msg, String senderIP) {
        String phoneIP = DeXController.getWifiIpAddress(this);
        boolean hasPerm = DeXController.hasWriteSecureSettings(this);
        boolean daemonAlive = DeXController.isLocalDaemonAlive();
        boolean active = DeXController.isDeXMarkedActive(this);

        if (msg.startsWith("MAC_DISCOVER")) {
            String reply = "FOLD8_APK_HERE:" + phoneIP + ":" + (hasPerm ? 1 : 0) + ":" + (daemonAlive ? 1 : 0) + ":" + (active ? 1 : 0);
            sendReply(sock, pkt, reply);
            return;
        }

        if (msg.startsWith("MAC_REQUEST_START")) {
            if (!DeXController.isRemoteWakeEnabled(this)) {
                sendReply(sock, pkt, "ERR:REMOTE_WAKE_DISABLED");
                return;
            }
            if (msg.contains(":")) {
                String[] parts = msg.split(":");
                if (parts.length >= 2) {
                    int m = "0".equals(parts[1].trim()) ? 0 : 2;
                    DeXController.setSelectedWfdMode(getApplicationContext(), m);
                }
            }
            sendReply(sock, pkt, "ACK:STARTING");
            DeXController.startDeXAsync(getApplicationContext(), null);
            return;
        }

        if (msg.startsWith("MAC_DEX_CONNECTED")) {
            if (msg.contains(":")) {
                String[] parts = msg.split(":");
                if (parts.length >= 2) {
                    int m = "0".equals(parts[1].trim()) ? 0 : 2;
                    DeXController.setSelectedWfdMode(getApplicationContext(), m);
                }
            }
            DeXController.setDeXMarkedActive(this, true);
            if (hasPerm) {
                try {
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
                } catch (Throwable ignored) {}
            }
            notifyTileUpdate(this);
            sendReply(sock, pkt, "ACK:CONNECTED");
            return;
        }

        if (msg.equals("SHOW_MIRROR_OVERLAY")) {
            mainHandler.post(this::showMirrorStatusOverlay);
            sendReply(sock, pkt, "OK:OVERLAY_SHOWN");
            return;
        }

        if (msg.equals("HIDE_MIRROR_OVERLAY")) {
            mainHandler.post(this::hideMirrorStatusOverlay);
            sendReply(sock, pkt, "OK:OVERLAY_HIDDEN");
            return;
        }

        if (msg.equals("PHONE_OVERLAY_DISCONNECT")) {
            mainHandler.post(this::hideMirrorStatusOverlay);
            DeXController.stopDeXAsync(getApplicationContext(), null);
            sendReply(sock, pkt, "OK:DISCONNECTING");
            return;
        }

        if (msg.startsWith("MAC_REQUEST_STOP") || msg.startsWith("MAC_DEX_DISCONNECTED")) {
            mainHandler.post(this::hideMirrorStatusOverlay);
            DeXController.stopDeXAsync(getApplicationContext(), null);
            sendReply(sock, pkt, "ACK:STOPPED");
            return;
        }

        if (msg.startsWith("SET_CLIP:") || msg.equals("GET_CLIP") || msg.startsWith("PASTE_CLIP:")
                || msg.equals("COPY_CLIP") || msg.equals("CUT_CLIP") || msg.equals("SELECT_ALL")
                || msg.equals("UNDO") || msg.equals("REDO") || msg.startsWith("COMMIT_TEXT:")
                || msg.startsWith("KEYEVENT:") || msg.startsWith("RIGHT_CLICK:")
                || msg.equals("GET_PHONE_DISPLAY_SIZE") || msg.startsWith("SET_FOLD_SCREEN:")
                || msg.equals("ENSURE_WFD_AUDIO") || msg.equals("GET_CONTINUITY_STATE")
                || msg.startsWith("TOGGLE_HOTSPOT:") || msg.startsWith("SET_DND:")
                || msg.startsWith("RING_PHONE:") || msg.startsWith("MEDIA_CTRL:")
                || msg.startsWith("CALL_ACTION:") || msg.startsWith("OPEN_URL:")
                || msg.equals("GET_BROWSER_URL")) {
            String daemonResp = DeXController.sendLocalDaemonCommand(msg, 1800);
            sendReply(sock, pkt, daemonResp != null ? daemonResp : "ERR:DAEMON_UNREACHABLE");
        }
    }

    private void sendReply(DatagramSocket sock, DatagramPacket req, String reply) {
        try {
            byte[] data = reply.getBytes(StandardCharsets.UTF_8);
            DatagramPacket resp = new DatagramPacket(data, data.length, req.getAddress(), req.getPort());
            sock.send(resp);
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    /**
     * Displays a sleek iPhone-Mirroring-style status curtain on the phone's physical screen at normal brightness.
     * Uses Samsung's SEM_EXTENSION_FLAG_INTERNAL_PRESENTATION_ONLY (0x80000000) so SurfaceFlinger excludes
     * this layer 100% from the WFD stream mirrored to Mac/PC, and FLAG_NOT_TOUCHABLE so 100% of Mac UIBC
     * mouse/touch input passes through cleanly while Fold8DeXDaemon's EVIOCGRAB handles physical finger taps
     * on the "Disconnect" pill button.
     */
    private void showMirrorStatusOverlay() {
        try {
            if (mirrorOverlayView != null) return;
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                return;
            }
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            FrameLayout root = new FrameLayout(this);
            root.setBackgroundColor(Color.parseColor("#060A2E"));

            // Center status block (Logo + Title + Subtitle)
            LinearLayout centerBox = new LinearLayout(this);
            centerBox.setOrientation(LinearLayout.VERTICAL);
            centerBox.setGravity(Gravity.CENTER_HORIZONTAL);

            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.ic_samport_logo);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(84), dp(84));
            logoLp.bottomMargin = dp(24);
            centerBox.addView(logo, logoLp);

            // Live status badge pill ("● Đang kết nối")
            LinearLayout badge = new LinearLayout(this);
            badge.setOrientation(LinearLayout.HORIZONTAL);
            badge.setGravity(Gravity.CENTER_VERTICAL);
            badge.setPadding(dp(14), dp(6), dp(14), dp(6));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#1A3B82F6"));
            badgeBg.setCornerRadius(dp(999));
            badgeBg.setStroke(dp(1), Color.parseColor("#4D60A5FA"));
            badge.setBackground(badgeBg);

            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#38BDF8"));
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
            dotLp.rightMargin = dp(8);
            badge.addView(dot, dotLp);

            TextView badgeTxt = new TextView(this);
            badgeTxt.setText(DeXController.tr("Đang kết nối với máy tính", "Connected to Mac / PC"));
            badgeTxt.setTextColor(Color.parseColor("#BAE6FD"));
            badgeTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            badgeTxt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            badge.addView(badgeTxt);

            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            badgeLp.bottomMargin = dp(18);
            centerBox.addView(badge, badgeLp);

            TextView title = new TextView(this);
            title.setText(DeXController.tr("Điện thoại đang được sử dụng\ntừ xa qua Samport", "Phone is in use\nremotely via Samport"));
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            title.setGravity(Gravity.CENTER);
            title.setLineSpacing(dp(4), 1.0f);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            titleLp.bottomMargin = dp(10);
            centerBox.addView(title, titleLp);

            TextView sub = new TextView(this);
            sub.setText(DeXController.tr("Mọi thao tác đang được điều khiển trên máy tính của bạn", "Controlled directly from your computer"));
            sub.setTextColor(Color.parseColor("#94A3B8"));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            sub.setGravity(Gravity.CENTER);
            centerBox.addView(sub);

            FrameLayout.LayoutParams centerLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            centerLp.leftMargin = dp(32);
            centerLp.rightMargin = dp(32);
            centerLp.bottomMargin = dp(48);
            root.addView(centerBox, centerLp);

            // Single clean "Disconnect" pill button near the bottom (matches Fold8DeXDaemon hit-box ny in [0.76..0.94])
            TextView btnDisconnect = new TextView(this);
            btnDisconnect.setText(DeXController.tr("Ngắt kết nối", "Disconnect"));
            btnDisconnect.setTextColor(Color.WHITE);
            btnDisconnect.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            btnDisconnect.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            btnDisconnect.setGravity(Gravity.CENTER);
            btnDisconnect.setPadding(dp(36), dp(14), dp(36), dp(14));
            GradientDrawable btnBg = new GradientDrawable();
            btnBg.setColor(Color.parseColor("#DC2626"));
            btnBg.setCornerRadius(dp(999));
            btnBg.setStroke(dp(1), Color.parseColor("#55FCA5A5"));
            btnDisconnect.setBackground(btnBg);

            FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(
                    dp(220), dp(52), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            btnLp.bottomMargin = dp(86);
            root.addView(btnDisconnect, btnLp);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_FULLSCREEN
                            | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                    PixelFormat.TRANSLUCENT
            );
            if (Build.VERSION.SDK_INT >= 30) {
                lp.setFitInsetsTypes(0);
                lp.setFitInsetsSides(0);
            }
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            lp.setTitle("SamportMirrorCurtain");
            try {
                Method addExt = WindowManager.LayoutParams.class.getMethod("semAddExtensionFlags", int.class);
                // 0x80000000 = SEM_EXTENSION_FLAG_INTERNAL_PRESENTATION_ONLY (invisible on Mac WFD mirror!)
                addExt.invoke(lp, Integer.MIN_VALUE);
                // 131072 = SEM_EXTENSION_FLAG_FORCE_TRUSTED_OVERLAY
                addExt.invoke(lp, 131072);
            } catch (Throwable ignored) {}

            wm.addView(root, lp);
            mirrorOverlayView = root;
        } catch (Throwable ignored) {}
    }

    private void hideMirrorStatusOverlay() {
        try {
            if (mirrorOverlayView != null) {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) {
                    wm.removeViewImmediate(mirrorOverlayView);
                }
                mirrorOverlayView = null;
            }
        } catch (Throwable ignored) {
            mirrorOverlayView = null;
        }
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        mainHandler.post(this::hideMirrorStatusOverlay);
        if (udpSocket != null) {
            try { udpSocket.close(); } catch (Throwable ignored) {}
            udpSocket = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
