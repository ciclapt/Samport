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
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.service.quicksettings.TileService;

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

        if (msg.startsWith("MAC_REQUEST_STOP") || msg.startsWith("MAC_DEX_DISCONNECTED")) {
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
