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
import android.graphics.Bitmap;
import android.graphics.Canvas;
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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;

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
        startForegroundWithNotif(buildNotifText());
        DeXController.syncRemoteConfigToDaemon(this);
        startUdpListener();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundWithNotif(buildNotifText());
        DeXController.syncRemoteConfigToDaemon(this);
        if (!isRunning) {
            startUdpListener();
        }
        return START_STICKY;
    }

    private String buildNotifText() {
        boolean ready = DeXController.isRemoteReady(this);
        boolean active = DeXController.isDeXMarkedActive(this);
        String modeLabel = (DeXController.getSelectedWfdMode(this) == 0) ? "Mirror" : "DeX";
        if (active && ready) {
            return DeXController.tr("Đang kết nối từ xa (" + modeLabel + ")", "Remote session active (" + modeLabel + ")");
        }
        if (ready) {
            return DeXController.tr("Sẵn sàng kết nối (" + modeLabel + ")", "Ready for connection (" + modeLabel + ")");
        }
        return DeXController.tr("Samport đang chờ bật Sẵn sàng", "Samport standing by");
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
                byte[] buf = new byte[65507];

                while (isRunning && !sock.isClosed()) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                    String senderIP = pkt.getAddress().getHostAddress();
                    boolean fromLoopback = pkt.getAddress().isLoopbackAddress();

                    // Messages from the network must be sealed with a paired computer's key
                    // (SamportCrypto). Plaintext is accepted only from the phone itself (daemon).
                    String msg;
                    byte[] replyKey = null;
                    if (SamportCrypto.isSealed(raw)) {
                        SamportCrypto.Opened opened = SamportCrypto.open(
                                SamportCrypto.loadPairingKeys(DeXBridgeService.this), raw, SamportCrypto.DIR_TO_PHONE);
                        if (opened == null) {
                            logRejectedUdp(senderIP, "invalid or expired sealed message");
                            continue;
                        }
                        if (opened.message == null) continue; // duplicate copy of a message already handled
                        msg = opened.message.trim();
                        replyKey = opened.key;
                    } else if (fromLoopback) {
                        msg = raw;
                    } else {
                        logRejectedUdp(senderIP, "unsealed message (computer not paired?)");
                        continue;
                    }

                    if (replyKey != null && senderIP != null && !senderIP.isEmpty() && !fromLoopback) {
                        DeXController.saveMacIP(DeXBridgeService.this, senderIP);
                    }
                    currentReplyKey = replyKey;
                    try {
                        handleIncomingUdp(sock, pkt, msg, senderIP);
                    } finally {
                        currentReplyKey = null;
                    }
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
        boolean ready = DeXController.isRemoteReady(this);
        int selectedMode = DeXController.getSelectedWfdMode(this);

        if (msg.startsWith("MAC_DISCOVER")) {
            String reply = "FOLD8_APK_HERE:" + phoneIP + ":" + (hasPerm ? 1 : 0) + ":" + (daemonAlive ? 1 : 0)
                    + ":" + (active ? 1 : 0) + ":" + (ready ? 1 : 0) + ":" + selectedMode;
            sendReply(sock, pkt, reply);
            return;
        }

        if (msg.startsWith("MAC_REQUEST_BOOTSTRAP")) {
            DeXController.logPhoneAction("BOOTSTRAP", "Computer requested passive wireless daemon bootstrap (" + senderIP + ")");
            if (DeXController.isLocalDaemonAlive()) {
                DeXController.syncRemoteConfigToDaemonSync(this);
                sendReply(sock, pkt, "OK:DAEMON_ALREADY_ALIVE:" + phoneIP);
                return;
            }
            String bootRes = DeXController.openWirelessBootstrapIfPermitted(this);
            sendReply(sock, pkt, bootRes);
            return;
        }

        if (msg.startsWith("MAC_SYNC_CONFIG")) {
            boolean synced = DeXController.syncRemoteConfigToDaemonSync(this);
            sendReply(sock, pkt, (synced ? "OK:SYNCED:" : "ERR:SYNC_FAILED:") + (ready ? 1 : 0) + ":" + selectedMode);
            return;
        }

        if (msg.startsWith("MAC_REQUEST_START")) {
            if (!ready) {
                DeXController.logPhoneAction("CONNECT", "Rejected UDP start from " + senderIP + ": phone not Ready");
                sendReply(sock, pkt, "ERR:PHONE_NOT_READY");
                return;
            }
            // Computer drives the connection directly via TCP :7240 START_WFD_DEX so Mirror auth is enforced.
            boolean synced = DeXController.syncRemoteConfigToDaemonSync(this);
            sendReply(sock, pkt, synced ? ("ACK:READY:" + selectedMode) : "ERR:DAEMON_UNREACHABLE");
            return;
        }

        if (msg.startsWith("MAC_DEX_CONNECTED")) {
            DeXController.setDeXMarkedActive(this, true);
            if (hasPerm) {
                try {
                    Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
                } catch (Throwable ignored) {}
            }
            startForegroundWithNotif(buildNotifText());
            notifyTileUpdate(this);
            DeXController.logPhoneAction("SESSION", "Computer connected (" + senderIP + ", mode=" + (selectedMode == 0 ? "Mirror" : "DeX") + ")");
            sendReply(sock, pkt, "ACK:CONNECTED");
            return;
        }

        if (msg.startsWith("RENDER_CURTAIN:")) {
            String[] p = msg.split(":");
            final int w = (p.length >= 2) ? parseIntSafe(p[1], 1248) : 1248;
            final int h = (p.length >= 3) ? parseIntSafe(p[2], 1972) : 1972;
            new Thread(() -> renderAndUploadCurtainPng(w, h), "SamportRenderCurtain").start();
            sendReply(sock, pkt, "OK:RENDERING");
            return;
        }

        if (msg.equals("PHONE_CURTAIN_STOPPED")) {
            // Fold8DeXDaemon already stopped the exact session generation; only update APK UI & notify Mac (no duplicate STOP_WFD_DEX!).
            DeXController.setDeXMarkedActive(this, false);
            new Thread(() -> {
                DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_WFD_STOPPED");
            }, "SamportCurtainNotifyMac").start();
            startForegroundWithNotif(buildNotifText());
            notifyTileUpdate(this);
            sendReply(sock, pkt, "OK:NOTIFIED");
            return;
        }

        if (msg.equals("PHONE_OVERLAY_DISCONNECT")) {
            DeXController.logPhoneAction("SESSION", "User tapped Disconnect on Mirror curtain");
            DeXController.setDeXMarkedActive(this, false);
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand("STOP_WFD_DEX", 2500);
                DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_WFD_STOPPED");
            }, "SamportCurtainDisconnect").start();
            startForegroundWithNotif(buildNotifText());
            notifyTileUpdate(this);
            sendReply(sock, pkt, "OK:DISCONNECTING");
            return;
        }

        if (msg.startsWith("MAC_REQUEST_STOP") || msg.startsWith("MAC_DEX_DISCONNECTED")) {
            DeXController.logPhoneAction("SESSION", "Computer disconnected (" + senderIP + ")");
            DeXController.setDeXMarkedActive(this, false);
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand("STOP_WFD_DEX", 2500);
            }, "SamportRemoteStop").start();
            startForegroundWithNotif(buildNotifText());
            notifyTileUpdate(this);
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

    /** Key of the paired computer whose sealed request is being handled (listener thread only). */
    private byte[] currentReplyKey;
    private long lastRejectLogMs;

    private void logRejectedUdp(String senderIP, String reason) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRejectLogMs < 10000L) return; // avoid log flooding
        lastRejectLogMs = now;
        DeXController.logPhoneAction("SECURITY", "Rejected UDP from " + senderIP + ": " + reason);
    }

    private void sendReply(DatagramSocket sock, DatagramPacket req, String reply) {
        try {
            if (currentReplyKey != null) {
                String sealed = SamportCrypto.seal(currentReplyKey, reply, SamportCrypto.DIR_TO_DESKTOP);
                if (sealed == null) return;
                reply = sealed;
            }
            byte[] data = reply.getBytes(StandardCharsets.UTF_8);
            DatagramPacket resp = new DatagramPacket(data, data.length, req.getAddress(), req.getPort());
            sock.send(resp);
        } catch (Throwable ignored) {}
    }

    private static int parseIntSafe(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return fallback; }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    /**
     * Renders the iPhone-Mirroring-style status screen offscreen using real Android Views,
     * real S-ribbon logo (R.drawable.ic_samport_logo), and real Samsung One UI Vietnamese fonts,
     * then uploads the PNG to Fold8DeXDaemon (TCP 127.0.0.1:7240 "SCRT") so Fold8DeXDaemon blits
     * it directly onto a SurfaceFlinger layer (Z=2B, METADATA_SEC_INTERNAL_ONLY=32) above
     * StatusBar, Heads-Up Notifications, and NavigationBar while staying 100% invisible on Mac.
     */
    private void renderAndUploadCurtainPng(int panelW, int panelH) {
        try {
            int w = Math.max(480, Math.min(3200, panelW));
            int h = Math.max(480, Math.min(3200, panelH));
            FrameLayout root = new FrameLayout(this);
            root.setBackgroundColor(Color.parseColor("#060A2E"));

            LinearLayout centerBox = new LinearLayout(this);
            centerBox.setOrientation(LinearLayout.VERTICAL);
            centerBox.setGravity(Gravity.CENTER_HORIZONTAL);

            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.ic_samport_logo);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(92), dp(92));
            logoLp.bottomMargin = dp(24);
            centerBox.addView(logo, logoLp);

            LinearLayout badge = new LinearLayout(this);
            badge.setOrientation(LinearLayout.HORIZONTAL);
            badge.setGravity(Gravity.CENTER_VERTICAL);
            badge.setPadding(dp(16), dp(7), dp(16), dp(7));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#1F3B82F6"));
            badgeBg.setCornerRadius(dp(999));
            badgeBg.setStroke(dp(1), Color.parseColor("#5560A5FA"));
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
            badgeTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            badgeTxt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            badge.addView(badgeTxt);

            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            badgeLp.bottomMargin = dp(20);
            centerBox.addView(badge, badgeLp);

            TextView title = new TextView(this);
            title.setText(DeXController.tr("Điện thoại đang được sử dụng\ntừ xa qua Samport", "Phone is in use\nremotely via Samport"));
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            title.setGravity(Gravity.CENTER);
            title.setLineSpacing(dp(4), 1.0f);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            titleLp.bottomMargin = dp(12);
            centerBox.addView(title, titleLp);

            TextView sub = new TextView(this);
            sub.setText(DeXController.tr("Nhấn nút Nguồn để tắt / bật màn hình", "Press Power button to toggle screen"));
            sub.setTextColor(Color.parseColor("#94A3B8"));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            sub.setGravity(Gravity.CENTER);
            centerBox.addView(sub);

            FrameLayout.LayoutParams centerLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            centerLp.leftMargin = dp(32);
            centerLp.rightMargin = dp(32);
            centerLp.bottomMargin = dp(60);
            root.addView(centerBox, centerLp);

            // Red "Disconnect" pill centered at ~83% height (exact match for Fold8DeXDaemon tap hit-box ny in [0.77..0.89])
            TextView btnDisconnect = new TextView(this);
            btnDisconnect.setText(DeXController.tr("Ngắt kết nối", "Disconnect"));
            btnDisconnect.setTextColor(Color.WHITE);
            btnDisconnect.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
            btnDisconnect.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            btnDisconnect.setGravity(Gravity.CENTER);
            GradientDrawable btnBg = new GradientDrawable();
            btnBg.setColor(Color.parseColor("#DC2626"));
            btnBg.setCornerRadius(dp(999));
            btnBg.setStroke(dp(1), Color.parseColor("#66FCA5A5"));
            btnDisconnect.setBackground(btnBg);

            int btnW = (int) (w * 0.52f);
            int btnH = Math.min((int) (h * 0.082f), dp(56));
            int btnTop = (int) (h * 0.83f - btnH / 2f);
            FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(btnW, btnH, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            btnLp.topMargin = btnTop;
            root.addView(btnDisconnect, btnLp);

            int mw = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY);
            int mh = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY);
            root.measure(mw, mh);
            root.layout(0, 0, w, h);

            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            root.draw(canvas);

            ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
            bmp.compress(Bitmap.CompressFormat.PNG, 90, bos);
            bmp.recycle();
            byte[] pngBytes = bos.toByteArray();
            if (pngBytes.length < 64) return;

            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress("127.0.0.1", 7240), 1000);
                sock.setSoTimeout(2000);
                DataOutputStream dos = new DataOutputStream(sock.getOutputStream());
                dos.writeBytes("SCRT");
                dos.writeInt(w);
                dos.writeInt(h);
                dos.writeInt(pngBytes.length);
                dos.write(pngBytes);
                dos.flush();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        isRunning = false;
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
