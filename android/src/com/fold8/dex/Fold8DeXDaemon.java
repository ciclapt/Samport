package com.fold8.dex;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight UID 2000 (shell) local daemon listening on 127.0.0.1:7239.
 * Allows Fold8 DeX.apk to trigger Native Wireless DeX (mode=2) and disconnect (transaction 15)
 * instantaneously without keeping Wireless Debugging enabled.
 */
public final class Fold8DeXDaemon {
    public static final int DAEMON_PORT = 7239;

    public static void main(String[] args) {
        System.out.println("[Fold8DeXDaemon] Starting on 127.0.0.1:" + DAEMON_PORT);
        try (DatagramSocket socket = new DatagramSocket(DAEMON_PORT, InetAddress.getByName("127.0.0.1"))) {
            byte[] buf = new byte[1024];
            while (true) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String cmd = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                    String reply = handleCommand(cmd);
                    byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                    DatagramPacket resp = new DatagramPacket(out, out.length, pkt.getAddress(), pkt.getPort());
                    socket.send(resp);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static String handleCommand(String cmd) {
        if ("PING".equals(cmd)) {
            return "PONG";
        }
        if (cmd.startsWith("START_WFD_DEX:")) {
            String phoneIP = cmd.substring("START_WFD_DEX:".length()).trim();
            if (phoneIP.isEmpty()) {
                return "ERR:EMPTY_IP";
            }
            // Route IME policy to the DeX display (LOCAL) so typing/focusing text fields on Mac
            // never wakes Display 0 (phone screen) or pops up the on-screen soft keyboard on the phone.
            runShell("settings put global touch_keyboard 1; settings put global keyboard_dex 1; settings put secure show_ime_with_hard_keyboard 0");
            runShell("service call display 15");
            try { Thread.sleep(650); } catch (InterruptedException ignored) {}
            runShell("settings put global wifi_display_on 1");
            try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            String binderCmd = "service call display 33 i32 1 s16 \"02:11:22:33:44:55\" s16 \""
                    + phoneIP + "\" s16 \"7236\" s16 \"MacBook DeX\" i32 2 i32 0 i32 2 i32 2 i32 1 "
                    + "s16 \"connection-type\" s16 \"2\" i32 1 s16 \"mode\" s16 \"2\" i32 0 i32 0 null";
            String res = runShell(binderCmd);
            // Turn off wireless debugging notification if it was temporarily turned on for bootstrap
            runShell("settings put global adb_wifi_enabled 0");
            return "OK:STARTED:" + res;
        }
        if ("STOP_WFD_DEX".equals(cmd)) {
            String res = runShell("service call display 15");
            runShell("settings put secure show_ime_with_hard_keyboard 1; settings put global adb_wifi_enabled 0");
            return "OK:STOPPED:" + res;
        }
        if ("STATUS".equals(cmd)) {
            String out = runShell("dumpsys display | grep -E 'mActiveDisplay=|MODE_WIRELESS_DEX'");
            return "OK:STATUS:" + out;
        }
        return "ERR:UNKNOWN";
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
