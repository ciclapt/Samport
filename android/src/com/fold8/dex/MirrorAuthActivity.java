package com.fold8.dex;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native phone-side authentication gate for Samport Phone Mirror mode.
 * Triggered when a computer clicks "Connect" while the phone is Ready in Mirror mode:
 * - If the phone is currently locked (Keyguard active): invokes KeyguardManager.requestDismissKeyguard()
 *   so Samsung One UI prompts the user's real Lockscreen Fingerprint / PIN / Passcode (zero double-prompt).
 * - If the phone is already unlocked: invokes native BiometricPrompt with BIOMETRIC_STRONG | BIOMETRIC_WEAK | DEVICE_CREDENTIAL
 *   so the user authenticates with Fingerprint, Face, PIN, Pattern, or Passcode before Mirror + Curtain activates.
 */
public final class MirrorAuthActivity extends Activity {
    public static final String EXTRA_AUTH_TOKEN = "auth_token";

    private String authToken = "";
    private final AtomicBoolean resultReported = new AtomicBoolean(false);
    private CancellationSignal cancelSignal;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        authToken = getIntent() != null ? getIntent().getStringExtra(EXTRA_AUTH_TOKEN) : "";
        if (authToken == null) authToken = "";

        try {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {}

        DeXController.logPhoneAction("AUTH", "MirrorAuthActivity opened (token=" + authToken + ")");
        startAuthenticationFlow();
    }

    private void startAuthenticationFlow() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            DeXController.logPhoneAction("AUTH", "Phone is locked -> requesting native Keyguard unlock (fingerprint/passcode)");
            km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    DeXController.logPhoneAction("AUTH", "Keyguard unlock succeeded (token=" + authToken + ")");
                    reportAndFinish(true);
                }

                @Override
                public void onDismissCancelled() {
                    DeXController.logPhoneAction("AUTH", "Keyguard unlock cancelled by user (token=" + authToken + ")");
                    reportAndFinish(false);
                }

                @Override
                public void onDismissError() {
                    DeXController.logPhoneAction("AUTH", "Keyguard unlock error -> falling back to BiometricPrompt");
                    runOnUiThread(() -> showNativeBiometricPrompt());
                }
            });
            return;
        }
        showNativeBiometricPrompt();
    }

    private void showNativeBiometricPrompt() {
        try {
            int authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.BIOMETRIC_WEAK
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

            BiometricManager bm = getSystemService(BiometricManager.class);
            int canAuth = (bm != null) ? bm.canAuthenticate(authenticators) : BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED;

            if (canAuth == BiometricManager.BIOMETRIC_SUCCESS) {
                DeXController.logPhoneAction("AUTH", "Showing BiometricPrompt (fingerprint / passcode)");
                cancelSignal = new CancellationSignal();
                BiometricPrompt prompt = new BiometricPrompt.Builder(this)
                        .setTitle(DeXController.tr("Xác thực kết nối Samport", "Authenticate Samport Mirror"))
                        .setSubtitle(DeXController.tr(
                                "Dùng vân tay hoặc mật khẩu để cho phép máy tính điều khiển điện thoại",
                                "Use fingerprint or passcode to allow remote mirror from your computer"))
                        .setAllowedAuthenticators(authenticators)
                        .build();

                prompt.authenticate(cancelSignal, getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        DeXController.logPhoneAction("AUTH", "Biometric/Passcode authentication succeeded (token=" + authToken + ")");
                        reportAndFinish(true);
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        DeXController.logPhoneAction("AUTH", "Biometric/Passcode error/cancelled code=" + errorCode + " msg=" + errString);
                        reportAndFinish(false);
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        DeXController.logPhoneAction("AUTH", "Biometric attempt did not match; waiting for retry");
                    }
                });
                return;
            }
        } catch (Throwable t) {
            DeXController.logPhoneAction("AUTH", "BiometricPrompt exception: " + t.getMessage());
        }

        // Fallback if the device has NO passcode/biometric enrolled: require explicit user confirmation dialog
        DeXController.logPhoneAction("AUTH", "No device credential enrolled -> showing explicit confirmation dialog");
        new AlertDialog.Builder(this)
                .setTitle(DeXController.tr("Cho phép kết nối Mirror?", "Allow Remote Mirror?"))
                .setMessage(DeXController.tr(
                        "Máy tính đang yêu cầu chiếu và điều khiển màn hình điện thoại này.",
                        "A computer is requesting to mirror and control this phone."))
                .setCancelable(true)
                .setPositiveButton(DeXController.tr("Cho phép", "Allow"), (d, w) -> {
                    DeXController.logPhoneAction("AUTH", "User approved fallback confirmation dialog");
                    reportAndFinish(true);
                })
                .setNegativeButton(DeXController.tr("Từ chối", "Deny"), (d, w) -> {
                    DeXController.logPhoneAction("AUTH", "User denied fallback confirmation dialog");
                    reportAndFinish(false);
                })
                .setOnCancelListener(d -> reportAndFinish(false))
                .show();
    }

    private void reportAndFinish(final boolean approved) {
        if (!resultReported.compareAndSet(false, true)) {
            finish();
            return;
        }
        final String tok = authToken;
        new Thread(() -> {
            DeXController.sendLocalDaemonCommand("AUTH_RESULT:" + tok + ":" + (approved ? "OK" : "CANCEL"), 1500);
        }, "SamportAuthReport").start();
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (cancelSignal != null) {
            try { cancelSignal.cancel(); } catch (Throwable ignored) {}
        }
        if (resultReported.compareAndSet(false, true) && !authToken.isEmpty()) {
            final String tok = authToken;
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand("AUTH_RESULT:" + tok + ":CANCEL", 1000);
            }, "SamportAuthCancelOnDestroy").start();
        }
    }
}
