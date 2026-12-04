package com.fold8.dex;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sealed UDP messages between the phone APK and paired computers.
 *
 * Wire format: "SP1:" + base64( keyId(8) || nonce(12) || AES-256-GCM(ciphertext || tag(16)) )
 *   plaintext = timestampMillis (8 bytes, big-endian) || UTF-8 message
 *   AES key   = HMAC-SHA256(pairingKey, "samport-udp-v1-enc")
 *   AAD       = "samport-udp-v1|" + direction   ("to-phone" or "to-desktop")
 *   keyId     = first 8 bytes of SHA-256(pairingKey)
 *
 * The receiver accepts a message only if it decrypts with a known pairing key, the timestamp
 * is within MAX_CLOCK_SKEW_MS, and the nonce has not been seen before (replay protection).
 *
 * Pairing keys reach the APK from a computer over ADB (PairingReceiver, callable only by the
 * shell user) and are stored in the app's private files directory.
 */
public final class SamportCrypto {
    public static final String PREFIX = "SP1:";
    public static final String DIR_TO_PHONE = "to-phone";
    public static final String DIR_TO_DESKTOP = "to-desktop";
    public static final int PAIRING_KEY_LEN = 32;
    private static final long MAX_CLOCK_SKEW_MS = 120_000L;
    private static final int KEY_ID_LEN = 8;
    private static final int NONCE_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final byte[] ENC_LABEL = "samport-udp-v1-enc".getBytes(StandardCharsets.US_ASCII);
    private static final String AAD_PREFIX = "samport-udp-v1|";
    private static final String KEYS_DIR_NAME = "pairing_keys";
    private static final SecureRandom RNG = new SecureRandom();

    /** Recently seen nonces (hex) -> expiry time, for replay protection. */
    private static final Map<String, Long> sSeenNonces = new LinkedHashMap<>();

    private SamportCrypto() {}

    /**
     * Result of opening a sealed message: the plaintext and the key that authenticated it.
     * An authentic message that was already received (e.g. the same datagram sent to both the
     * unicast and broadcast address) is returned with message == null so callers drop it quietly.
     */
    public static final class Opened {
        public final String message;
        public final byte[] key;

        Opened(String message, byte[] key) {
            this.message = message;
            this.key = key;
        }
    }

    // ------------------------------------------------------------------ key store

    private static File keysDir(Context context) {
        return new File(context.getFilesDir(), KEYS_DIR_NAME);
    }

    public static synchronized boolean addPairingKey(Context context, byte[] key) {
        if (key == null || key.length != PAIRING_KEY_LEN) return false;
        try {
            File dir = keysDir(context);
            if (!dir.exists() && !dir.mkdirs()) return false;
            File f = new File(dir, hex(keyId(key)) + ".key");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(key);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized List<byte[]> loadPairingKeys(Context context) {
        List<byte[]> keys = new ArrayList<>();
        File[] files = keysDir(context).listFiles();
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

    // ------------------------------------------------------------------ seal / open

    public static boolean isSealed(String wire) {
        return wire != null && wire.startsWith(PREFIX);
    }

    public static String seal(byte[] key, String message, String direction) {
        try {
            byte[] nonce = new byte[NONCE_LEN];
            RNG.nextBytes(nonce);
            byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
            ByteBuffer plain = ByteBuffer.allocate(8 + msgBytes.length);
            plain.putLong(System.currentTimeMillis());
            plain.put(msgBytes);

            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encKey(key), "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD((AAD_PREFIX + direction).getBytes(StandardCharsets.US_ASCII));
            byte[] ct = c.doFinal(plain.array());

            ByteBuffer out = ByteBuffer.allocate(KEY_ID_LEN + NONCE_LEN + ct.length);
            out.put(keyId(key));
            out.put(nonce);
            out.put(ct);
            return PREFIX + android.util.Base64.encodeToString(out.array(), android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Returns the opened message, null if it is not authentic or too old, or an Opened with a null message for a replay. */
    public static Opened open(List<byte[]> keys, String wire, String direction) {
        if (!isSealed(wire) || keys == null || keys.isEmpty()) return null;
        try {
            byte[] raw = android.util.Base64.decode(wire.substring(PREFIX.length()).trim(), android.util.Base64.NO_WRAP);
            if (raw.length < KEY_ID_LEN + NONCE_LEN + TAG_BITS / 8 + 8) return null;
            byte[] id = Arrays.copyOfRange(raw, 0, KEY_ID_LEN);
            byte[] nonce = Arrays.copyOfRange(raw, KEY_ID_LEN, KEY_ID_LEN + NONCE_LEN);
            byte[] ct = Arrays.copyOfRange(raw, KEY_ID_LEN + NONCE_LEN, raw.length);
            for (byte[] key : keys) {
                if (!MessageDigest.isEqual(keyId(key), id)) continue;
                byte[] plain;
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encKey(key), "AES"), new GCMParameterSpec(TAG_BITS, nonce));
                    c.updateAAD((AAD_PREFIX + direction).getBytes(StandardCharsets.US_ASCII));
                    plain = c.doFinal(ct);
                } catch (Throwable authFailed) {
                    continue;
                }
                ByteBuffer bb = ByteBuffer.wrap(plain);
                long ts = bb.getLong();
                long now = System.currentTimeMillis();
                if (Math.abs(now - ts) > MAX_CLOCK_SKEW_MS) return null;
                if (!rememberNonce(hex(nonce), now)) return new Opened(null, key);
                String msg = new String(plain, 8, plain.length - 8, StandardCharsets.UTF_8);
                return new Opened(msg, key);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ------------------------------------------------------------------ helpers

    private static synchronized boolean rememberNonce(String nonceHex, long now) {
        Iterator<Map.Entry<String, Long>> it = sSeenNonces.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < now) it.remove();
        }
        if (sSeenNonces.containsKey(nonceHex)) return false;
        if (sSeenNonces.size() > 4096) return false; // flood guard: refuse rather than forget nonces
        sSeenNonces.put(nonceHex, now + 2 * MAX_CLOCK_SKEW_MS);
        return true;
    }

    private static byte[] encKey(byte[] pairingKey) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pairingKey, "HmacSHA256"));
        return mac.doFinal(ENC_LABEL);
    }

    public static byte[] keyId(byte[] pairingKey) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(pairingKey);
            return Arrays.copyOf(d, KEY_ID_LEN);
        } catch (Throwable t) {
            return new byte[KEY_ID_LEN];
        }
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    public static byte[] unhex(String s) {
        if (s == null || (s.length() % 2) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
