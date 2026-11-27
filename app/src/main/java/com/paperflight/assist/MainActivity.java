package com.paperflight.assist;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final int REQUEST_NOTIFICATION = 101;
    private static final int REQUEST_CAPTURE = 102;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable update = new Runnable() {
        @Override public void run() {
            render();
            handler.postDelayed(this, CaptureService.isStopping() ? 50 : 600);
        }
    };

    private TextView badge, accessTag, shareTag, detail, leadValue;
    private View accessRow, recentReport;
    private Button action;
    private String localMessage = "";
    private boolean consentPending;
    private long startRequestedAt;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_main);
        fitSystemBars();
        if (state != null) {
            consentPending = state.getBoolean("consentPending");
            localMessage = state.getString("localMessage", "");
            startRequestedAt = state.getLong("startRequestedAt");
        }
        badge = findViewById(R.id.session_badge);
        accessRow = findViewById(R.id.access_row);
        accessTag = findViewById(R.id.access_tag);
        shareTag = findViewById(R.id.share_tag);
        detail = findViewById(R.id.session_detail);
        leadValue = findViewById(R.id.lead_value);
        action = findViewById(R.id.action);
        recentReport = findViewById(R.id.recent_report);
        recentReport.setOnClickListener(view -> showReport());
        findViewById(R.id.setup_card).setClipToOutline(true);
        accessRow.setOnClickListener(view -> openAccessibilitySettings());
        action.setOnClickListener(view -> onPrimaryAction());

        SeekBar lead = findViewById(R.id.lead);
        int savedLead = CaptureService.getLeadMs(this);
        lead.setProgress(savedLead);
        showLead(lead, savedLead);
        lead.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                showLead(bar, value);
                if (fromUser) CaptureService.setLeadMs(MainActivity.this, value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        render();
    }

    private void showLead(SeekBar bar, int value) {
        leadValue.setText(getString(R.string.lead_value, value));
        if (Build.VERSION.SDK_INT >= 30) bar.setStateDescription(getString(R.string.lead_state, value));
    }

    private void fitSystemBars() {
        Window window = getWindow();
        View root = findViewById(R.id.home_root);
        window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) window.setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            int maxWidth = Math.round(getResources().getDisplayMetrics().density * 560);
            int side = Math.max(0, (v.getWidth() - left - right - maxWidth) / 2);
            v.setPadding(left + side, top, right + side, bottom);
            return insets;
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) v.requestApplyInsets();
        });
        root.requestApplyInsets();
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(update);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(update);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("consentPending", consentPending);
        state.putString("localMessage", localMessage);
        state.putLong("startRequestedAt", startRequestedAt);
    }

    private void onPrimaryAction() {
        if (CaptureService.isStopping()) {
            render();
            return;
        }
        localMessage = "";
        if (CaptureService.isRunning()) {
            CaptureService.stop(this);
            // Refresh the start button as soon as the service finishes releasing the screen.
            handler.removeCallbacks(update);
            update.run();
            return;
        } else if (!TapAccessibilityService.isConnected()) {
            openAccessibilitySettings();
        } else if (!consentPending) {
            consentPending = true;
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    && !getPreferences(MODE_PRIVATE).getBoolean("notificationPrompted", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("notificationPrompted", true).apply();
                requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQUEST_NOTIFICATION);
            } else {
                requestCapture();
            }
        }
        render();
    }

    private void openAccessibilitySettings() {
        localMessage = "";
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (ActivityNotFoundException | SecurityException e) {
            localMessage = getString(R.string.settings_missing);
            render();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_NOTIFICATION && consentPending) requestCapture();
    }

    private void requestCapture() {
        try {
            startActivityForResult(CaptureService.createConsentIntent(this), REQUEST_CAPTURE);
        } catch (RuntimeException e) {
            consentPending = false;
            localMessage = getString(R.string.capture_missing);
            render();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CAPTURE) return;
        consentPending = false;
        if (resultCode == RESULT_OK && data != null && TapAccessibilityService.isConnected()) {
            try {
                CaptureService.start(this, resultCode, data);
                startRequestedAt = SystemClock.elapsedRealtime();
            } catch (RuntimeException e) {
                localMessage = getString(R.string.capture_missing);
            }
        } else {
            localMessage = getString(!TapAccessibilityService.isConnected() ? R.string.access_tip : R.string.consent_canceled);
        }
        render();
    }

    private void showReport() {
        String report = CaptureService.getLastReport();
        if (TextUtils.isEmpty(report)) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.report_title)
                .setMessage(report)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.copy_report, (dialog, which) ->
                        getSystemService(ClipboardManager.class).setPrimaryClip(
                                ClipData.newPlainText(getString(R.string.report_title), report)))
                .show();
    }

    private Boolean lastRunning;
    private void render() {
        boolean running = CaptureService.isRunning();
        boolean stopping = CaptureService.isStopping();
        boolean connected = TapAccessibilityService.isConnected();
        if (running) startRequestedAt = 0;
        boolean starting = startRequestedAt != 0 && SystemClock.elapsedRealtime() - startRequestedAt < 1600;
        if (lastRunning == null || lastRunning != running) {
            lastRunning = running;
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(getColor(running ? R.color.flight_green : R.color.flight_muted));
            int size = Math.round(6 * getResources().getDisplayMetrics().density);
            dot.setBounds(0, 0, size, size);
            badge.setCompoundDrawablesRelative(dot, null, null, null);
            badge.setCompoundDrawablePadding(size);
            action.setBackgroundResource(running ? R.drawable.flight_stop_action : R.drawable.flight_action);
            action.setTextColor(getColor(running ? R.color.flight_card : R.color.flight_ink));
        }
        setTextIfChanged(badge, getString(stopping ? R.string.stopping
                : running ? R.string.badge_active : R.string.badge_idle));
        setTextIfChanged(accessTag, getString(connected ? R.string.badge_access_on : R.string.badge_access_off));
        String accessDescription = getString(R.string.access_row_action, getString(R.string.access_name), accessTag.getText());
        if (!TextUtils.equals(accessDescription, accessRow.getContentDescription())) {
            accessRow.setContentDescription(accessDescription);
        }
        setTextIfChanged(shareTag, getString(stopping ? R.string.stopping
                : running ? R.string.badge_capture_on : R.string.badge_capture_off));
        int actionLabel = running ? R.string.stop : connected ? R.string.start : R.string.open_access;
        setTextIfChanged(action, getString(stopping ? R.string.stopping : actionLabel));
        action.setEnabled(!stopping && !consentPending && !starting);
        action.setAlpha(action.isEnabled() ? 1f : 0.65f);

        String status = CaptureService.getStatus(this);
        if (stopping) status = getString(R.string.capture_stopping);
        else if (starting) status = getString(R.string.capture_starting);
        else if (!running && !localMessage.isEmpty()) status = localMessage;
        else if (status == null || status.isEmpty()) status = getString(connected ? R.string.ready_tip : R.string.access_tip);
        if (running) status = getString(R.string.status_taps, status, CaptureService.getTapCount());
        setTextIfChanged(detail, status);
        recentReport.setVisibility(TextUtils.isEmpty(CaptureService.getLastReport()) ? View.GONE : View.VISIBLE);
    }

    private static void setTextIfChanged(TextView view, String next) {
        if (!next.contentEquals(view.getText())) view.setText(next);
    }

    /** A static example of a paper plane crossing the scoring arc. */
    public static final class OrbitDiagram extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF orbit = new RectF(-51, -51, 51, 51);
        private final Path plane = new Path();
        private final Path fold = new Path();

        public OrbitDiagram(Context context, AttributeSet attrs) {
            super(context, attrs);
            plane.moveTo(15, 0);
            plane.lineTo(-10, -9);
            plane.lineTo(-6, 0);
            plane.lineTo(-10, 9);
            plane.close();
            fold.moveTo(-6, 0);
            fold.lineTo(15, 0);
            fold.lineTo(-7.5f, 3.6f);
            fold.close();
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float scale = Math.min(getWidth() / 154f, getHeight() / 144f);
            c.save();
            c.translate(getWidth() / 2f, getHeight() / 2f);
            c.scale(scale, scale);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(0xff52665a);
            paint.setStrokeWidth(1f);
            for (int angle = 0; angle < 360; angle += 15) {
                c.drawLine(65, 0, angle % 90 == 0 ? 70 : 67, 0, paint);
                c.rotate(15);
            }
            paint.setStrokeWidth(11f);
            paint.setColor(0xff42574b);
            c.drawOval(orbit, paint);
            paint.setColor(0xffb8e77e);
            c.drawArc(orbit, -141, 83, false, paint);
            paint.setColor(0xff637668);
            paint.setStrokeWidth(1f);
            c.drawLine(-4, 0, 4, 0, paint);
            c.drawLine(0, -4, 0, 4, paint);
            c.rotate(-116);
            c.translate(51, 0);
            c.rotate(90);
            paint.setStrokeWidth(3f);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(0xff21382a);
            c.drawPath(plane, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            c.drawPath(plane, paint);
            paint.setColor(0xff9cafaa);
            c.drawPath(fold, paint);
            c.restore();
        }
    }
}
