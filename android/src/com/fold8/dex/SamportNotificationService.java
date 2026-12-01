package com.fold8.dex;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real-time Notification Sync Listener for Samport Continuity Suite.
 * Automatically authorized by Fold8DeXDaemon (UID 2000) via:
 * `cmd notification allow_listener com.fold8.dex/com.fold8.dex.SamportNotificationService`
 */
public final class SamportNotificationService extends NotificationListenerService {

    private final ConcurrentHashMap<String, Long> recentSigs = new ConcurrentHashMap<>();
    private final Set<String> uploadedIconPkgs = Collections.newSetFromMap(new ConcurrentHashMap<>());

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            final String pkg = sbn.getPackageName();
            if (pkg == null || pkg.isEmpty()) return;
            if ("com.fold8.dex".equals(pkg) || "android".equals(pkg) || "com.android.systemui".equals(pkg)) {
                return;
            }
            if (sbn.isOngoing()) {
                return;
            }
            Notification notif = sbn.getNotification();
            if (notif == null) return;
            if ((notif.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
                return;
            }

            Bundle extras = notif.extras;
            if (extras == null) return;

            CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence textCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (textCs == null || textCs.length() == 0) {
                textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
            }

            String title = titleCs != null ? titleCs.toString().trim() : "";
            String text = textCs != null ? textCs.toString().trim() : "";
            if (title.isEmpty() && text.isEmpty()) return;

            long now = System.currentTimeMillis();
            String sig = pkg + "|" + title + "|" + text;
            Long prevTs = recentSigs.get(sig);
            if (prevTs != null && (now - prevTs) < 6000L) {
                return;
            }
            recentSigs.put(sig, now);
            if (recentSigs.size() > 64) {
                recentSigs.clear();
                recentSigs.put(sig, now);
            }

            String appLabel = resolveAppLabel(pkg);

            final String payload = b64(appLabel) + ":" + b64(title) + ":" + b64(text) + "::" + b64(pkg);
            new Thread(() -> {
                ensureAppIconUploadedToDaemon(pkg);
                DeXController.sendLocalDaemonCommand("PUSH_NOTIF:" + payload, 600);
                DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_NOTIF:" + payload);
            }, "SamportNotifPush").start();
        } catch (Throwable ignored) {}
    }

    private void ensureAppIconUploadedToDaemon(String pkg) {
        if (pkg == null || pkg.isEmpty() || uploadedIconPkgs.contains(pkg)) return;
        try {
            PackageManager pm = getPackageManager();
            Drawable d = pm.getApplicationIcon(pkg);
            if (d == null) return;
            Bitmap bmp;
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                Bitmap orig = ((BitmapDrawable) d).getBitmap();
                bmp = Bitmap.createScaledBitmap(orig, 72, 72, true);
            } else {
                bmp = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                d.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
                d.draw(canvas);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            bmp.compress(Bitmap.CompressFormat.PNG, 90, bos);
            byte[] pngBytes = bos.toByteArray();
            if (pngBytes.length < 32 || pngBytes.length > 256 * 1024) return;

            byte[] pkgBytes = pkg.getBytes(StandardCharsets.UTF_8);
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress("127.0.0.1", 7240), 600);
                sock.setSoTimeout(1000);
                DataOutputStream dos = new DataOutputStream(sock.getOutputStream());
                dos.writeBytes("SICO");
                dos.writeInt(pkgBytes.length);
                dos.write(pkgBytes);
                dos.writeInt(pngBytes.length);
                dos.write(pngBytes);
                dos.flush();
                uploadedIconPkgs.add(pkg);
            }
        } catch (Throwable ignored) {}
    }

    private String resolveAppLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) {
                return label.toString();
            }
        } catch (Throwable ignored) {}
        return pkg;
    }

    private static String b64(String s) {
        if (s == null || s.isEmpty()) return "";
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }
}
