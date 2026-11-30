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
        tvStatus.setPadding(0, dp(8), 0, dp(36));
        root.addView(tvStatus);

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

    private void refreshUiState() {
        final boolean active = DeXController.isDeXMarkedActive(this);
        runOnUiThread(() -> {
            btnToggleDeX.setEnabled(true);
            if (active) {
                tvStatus.setText(DeXController.tr("Đang phát Samsung DeX", "Samsung DeX Active"));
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
