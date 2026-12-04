package com.fold8.dex;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives a computer's pairing key over ADB:
 *   adb shell am broadcast -n com.fold8.dex/.PairingReceiver -a com.fold8.dex.ADD_PAIRING_KEY --es key <64 hex chars>
 *
 * The manifest protects this receiver with android.permission.DUMP, which the shell user (ADB)
 * holds and third-party apps cannot obtain, so only an ADB-authorized computer can add keys.
 */
public final class PairingReceiver extends BroadcastReceiver {
    public static final String ACTION_ADD_KEY = "com.fold8.dex.ADD_PAIRING_KEY";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_ADD_KEY.equals(intent.getAction())) return;
        byte[] key = SamportCrypto.unhex(intent.getStringExtra("key"));
        boolean ok = SamportCrypto.addPairingKey(context, key);
        DeXController.logPhoneAction("PAIRING", ok
                ? "Paired computer key " + SamportCrypto.hex(SamportCrypto.keyId(key)).substring(0, 8)
                : "Rejected malformed pairing key");
        setResultCode(ok ? 1 : 0);
    }
}
