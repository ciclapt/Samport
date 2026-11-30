package com.fold8.dex;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Web & Link Handoff receiver ("Mở trên Mac / PC - Samport") in Android's native Share sheet.
 */
public final class ShareToMacActivity extends Activity {

    private static final Pattern URL_PATTERN = Pattern.compile("(https?://[^\\s\"'<>]+)");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handleShareIntent(getIntent());
        finish();
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
        if ((sharedText == null || sharedText.isEmpty()) && intent.getData() != null) {
            sharedText = intent.getDataString();
        }
        if (sharedText == null || sharedText.trim().isEmpty()) {
            return;
        }
        String raw = sharedText.trim();
        Matcher m = URL_PATTERN.matcher(raw);
        final String targetUrl = m.find() ? m.group(1) : raw;
        final String encoded = Base64.encodeToString(targetUrl.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);

        Toast.makeText(
                this,
                DeXController.tr("Đang mở trên máy tính (Samport)...", "Opening on computer (Samport)..."),
                Toast.LENGTH_SHORT
        ).show();

        new Thread(() -> {
            DeXController.sendLocalDaemonCommand("PUSH_HANDOFF_URL:" + encoded, 800);
            DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_HANDOFF_URL:" + encoded);
        }, "SamportHandoffShare").start();
    }
}
