package com.fold8.dex;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity implements DeXController.StatusCallback {

    private TextView tvStatus;
    private TextView tabDeX;
    private TextView tabPhone;
    private LinearLayout foldScreenPill;
    private TextView tabCoverScreen;
    private TextView tabInnerScreen;
    private Button btnToggleDeX;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUiState();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DeXController.setRemoteWakeEnabled(this, true);
        buildUi();
        DeXBridgeService.startIfEnabled(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(DeXBridgeService.ACTION_STATE_UPDATED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, filter);
        }
        refreshUiState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(stateReceiver);
        } catch (Throwable ignored) {}
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        );
    }

    private GradientDrawable roundedBg(int fillColor, int cornerDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(cornerDp));
        return gd;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#060A2E"));
        root.setPadding(dp(32), dp(32), dp(32), dp(32));

        ImageView logoView = new ImageView(this);
        int logoResId = getResources().getIdentifier("ic_samport_logo", "drawable", getPackageName());
        if (logoResId != 0) {
            logoView.setImageResource(logoResId);
        }
        logoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(104), dp(104));
        logoLp.bottomMargin = dp(16);
        root.addView(logoView, logoLp);

        TextView title = new TextView(this);
        title.setText("Samport");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        tvStatus = new TextView(this);
        tvStatus.setText(DeXController.tr("Đang tắt", "Disconnected"));
        tvStatus.setTextColor(Color.parseColor("#8B949E"));
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setPadding(0, dp(8), 0, dp(20));
        root.addView(tvStatus);

        LinearLayout modePill = new LinearLayout(this);
        modePill.setOrientation(LinearLayout.HORIZONTAL);
        modePill.setGravity(Gravity.CENTER);
        modePill.setPadding(dp(4), dp(4), dp(4), dp(4));
        modePill.setBackground(roundedBg(Color.parseColor("#11183C"), 20));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(dp(240), dp(42));
        pillLp.bottomMargin = dp(20);

        tabDeX = new TextView(this);
        tabDeX.setText("DeX");
        tabDeX.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tabDeX.setTypeface(Typeface.DEFAULT_BOLD);
        tabDeX.setGravity(Gravity.CENTER);
        tabDeX.setOnClickListener(v -> onModeSelected(2));

        tabPhone = new TextView(this);
        tabPhone.setText(DeXController.tr("Điện thoại", "Phone"));
        tabPhone.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tabPhone.setTypeface(Typeface.DEFAULT_BOLD);
        tabPhone.setGravity(Gravity.CENTER);
        tabPhone.setOnClickListener(v -> onModeSelected(0));

        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
        modePill.addView(tabDeX, tabLp);
        modePill.addView(tabPhone, tabLp);
        root.addView(modePill, pillLp);

        foldScreenPill = new LinearLayout(this);
        foldScreenPill.setOrientation(LinearLayout.HORIZONTAL);
        foldScreenPill.setGravity(Gravity.CENTER);
        foldScreenPill.setPadding(dp(4), dp(4), dp(4), dp(4));
        foldScreenPill.setBackground(roundedBg(Color.parseColor("#11183C"), 18));
        LinearLayout.LayoutParams foldPillLp = new LinearLayout.LayoutParams(dp(240), dp(38));
        foldPillLp.bottomMargin = dp(20);

        tabCoverScreen = new TextView(this);
        tabCoverScreen.setText(DeXController.tr("Màn ngoài", "Cover Screen"));
        tabCoverScreen.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tabCoverScreen.setTypeface(Typeface.DEFAULT_BOLD);
        tabCoverScreen.setGravity(Gravity.CENTER);
        tabCoverScreen.setOnClickListener(v -> onFoldScreenSelected(false));

        tabInnerScreen = new TextView(this);
        tabInnerScreen.setText(DeXController.tr("Màn trong", "Inner Screen"));
        tabInnerScreen.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tabInnerScreen.setTypeface(Typeface.DEFAULT_BOLD);
        tabInnerScreen.setGravity(Gravity.CENTER);
        tabInnerScreen.setOnClickListener(v -> onFoldScreenSelected(true));

        foldScreenPill.addView(tabCoverScreen, tabLp);
        foldScreenPill.addView(tabInnerScreen, tabLp);
        root.addView(foldScreenPill, foldPillLp);

        btnToggleDeX = new Button(this);
        btnToggleDeX.setAllCaps(false);
        btnToggleDeX.setTextColor(Color.WHITE);
        btnToggleDeX.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btnToggleDeX.setTypeface(Typeface.DEFAULT_BOLD);
        btnToggleDeX.setPadding(dp(28), dp(18), dp(28), dp(18));
        btnToggleDeX.setOnClickListener(v -> onToggleClicked());

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                dp(240),
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        root.addView(btnToggleDeX, btnLp);

        setContentView(root);
    }

    private void onModeSelected(int mode) {
        int current = DeXController.getSelectedWfdMode(this);
        if (current == mode) return;
        DeXController.setSelectedWfdMode(this, mode);
        refreshUiState();
        if (DeXController.isDeXMarkedActive(this)) {
            tvStatus.setText(DeXController.tr("Đang chuyển chế độ...", "Switching mode..."));
            DeXController.startDeXAsync(this, this);
        }
    }

    private void onFoldScreenSelected(boolean inner) {
        boolean current = DeXController.isFoldInnerScreenSelected(this);
        if (current == inner) return;
        DeXController.setFoldInnerScreenSelected(this, inner);
        refreshUiState();
        if (DeXController.isDeXMarkedActive(this) && DeXController.getSelectedWfdMode(this) == 0) {
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand(inner ? "SET_FOLD_SCREEN:INNER" : "SET_FOLD_SCREEN:OUTER", 2000);
            }).start();
        }
    }

    private void onToggleClicked() {
        boolean active = DeXController.isDeXMarkedActive(this);
        btnToggleDeX.setEnabled(false);
        if (!active) {
            tvStatus.setText(DeXController.tr("Đang kết nối...", "Connecting..."));
            DeXController.startDeXAsync(this, this);
        } else {
            tvStatus.setText(DeXController.tr("Đang ngắt kết nối...", "Disconnecting..."));
            DeXController.stopDeXAsync(this, this);
        }
    }

    private boolean isFoldableDevice() {
        try {
            if (getPackageManager().hasSystemFeature("android.hardware.sensor.hinge_angle")) {
                return true;
            }
            String model = Build.MODEL != null ? Build.MODEL.toUpperCase() : "";
            if (model.startsWith("SM-F9")) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void refreshUiState() {
        final boolean active = DeXController.isDeXMarkedActive(this);
        final int wfdMode = DeXController.getSelectedWfdMode(this);
        final boolean foldInner = DeXController.isFoldInnerScreenSelected(this);
        final boolean foldable = isFoldableDevice();
        runOnUiThread(() -> {
            btnToggleDeX.setEnabled(true);
            if (wfdMode == 2) {
                tabDeX.setTextColor(Color.WHITE);
                tabDeX.setBackground(roundedBg(Color.parseColor("#2563EB"), 16));
                tabPhone.setTextColor(Color.parseColor("#8B949E"));
                tabPhone.setBackground(null);
                foldScreenPill.setVisibility(android.view.View.GONE);
            } else {
                tabPhone.setTextColor(Color.WHITE);
                tabPhone.setBackground(roundedBg(Color.parseColor("#2563EB"), 16));
                tabDeX.setTextColor(Color.parseColor("#8B949E"));
                tabDeX.setBackground(null);
                foldScreenPill.setVisibility(foldable ? android.view.View.VISIBLE : android.view.View.GONE);
                if (foldInner) {
                    tabInnerScreen.setTextColor(Color.WHITE);
                    tabInnerScreen.setBackground(roundedBg(Color.parseColor("#2563EB"), 14));
                    tabCoverScreen.setTextColor(Color.parseColor("#8B949E"));
                    tabCoverScreen.setBackground(null);
                } else {
                    tabCoverScreen.setTextColor(Color.WHITE);
                    tabCoverScreen.setBackground(roundedBg(Color.parseColor("#2563EB"), 14));
                    tabInnerScreen.setTextColor(Color.parseColor("#8B949E"));
                    tabInnerScreen.setBackground(null);
                }
            }
            if (active) {
                tvStatus.setText(wfdMode == 0
                        ? DeXController.tr("Đang chiếu màn hình điện thoại", "Phone Mirror Active")
                        : DeXController.tr("Đang phát Samsung DeX", "Samsung DeX Active"));
                tvStatus.setTextColor(Color.parseColor("#3FB950"));
                btnToggleDeX.setText(DeXController.tr("Tắt", "Turn Off"));
                btnToggleDeX.setBackground(roundedBg(Color.parseColor("#DA3633"), 28));
            } else {
                tvStatus.setText(DeXController.tr("Đang tắt", "Disconnected"));
                tvStatus.setTextColor(Color.parseColor("#8B949E"));
                btnToggleDeX.setText(DeXController.tr("Bật", "Turn On"));
                btnToggleDeX.setBackground(roundedBg(Color.parseColor("#2563EB"), 28));
            }
        });
    }

    @Override
    public void onLog(String message) {}

    @Override
    public void onStateChanged(boolean isActive, String statusText) {
        refreshUiState();
    }
}
