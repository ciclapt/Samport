package com.fold8.dex;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real-time Notification & OTP Listener for Samport Continuity Suite.
 * Automatically authorized by Fold8DeXDaemon (UID 2000) via:
 * `cmd notification allow_listener com.fold8.dex/com.fold8.dex.SamportNotificationService`
 */
public final class SamportNotificationService extends NotificationListenerService {

    private static final Pattern OTP_KEYWORD_PATTERN = Pattern.compile(
            "(?i)(otp|code|mã|xác\\s*thực|xác\\s*nhận|verification|passcode|pin|security|token|auth)"
    );
    private static final Pattern OTP_DIGITS_PATTERN = Pattern.compile("\\b(\\d{4,8})\\b");

    private String lastSignature = "";
    private long lastPostTime = 0L;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            String pkg = sbn.getPackageName();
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
            if (sig.equals(lastSignature) && (now - lastPostTime) < 2500L) {
                return;
            }
            lastSignature = sig;
            lastPostTime = now;

            String appLabel = resolveAppLabel(pkg);
            String otp = extractOtpCode(title + " " + text);

            final String payload = b64(appLabel) + ":" + b64(title) + ":" + b64(text) + ":" + b64(otp);
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand("PUSH_NOTIF:" + payload, 600);
                DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_NOTIF:" + payload);
            }, "SamportNotifPush").start();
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

    public static String extractOtpCode(String combined) {
        if (combined == null || combined.isEmpty()) return "";
        if (!OTP_KEYWORD_PATTERN.matcher(combined).find()) {
            return "";
        }
        Matcher m = OTP_DIGITS_PATTERN.matcher(combined);
        while (m.find()) {
            String candidate = m.group(1);
            if (candidate != null && candidate.length() >= 4 && candidate.length() <= 8) {
                // Skip common year numbers like 2025/2026 unless it's 6 digits
                if (candidate.length() == 4 && (candidate.startsWith("19") || candidate.startsWith("20"))) {
                    continue;
                }
                return candidate;
            }
        }
        return "";
    }

    private static String b64(String s) {
        if (s == null || s.isEmpty()) return "";
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }
}
