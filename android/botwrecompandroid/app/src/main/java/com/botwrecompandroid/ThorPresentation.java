package com.botwrecompandroid;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Dual-screen companion controller & Sheikah Slate telemetry dashboard for AYN Thor's bottom 1240x1080 display.
 * Uses FLAG_NOT_FOCUSABLE on the Presentation window so touching the bottom screen never steals gamepad focus
 * from SDLActivity on the primary top display.
 */
final class ThorPresentation implements DisplayManager.DisplayListener {
    private static final String TAG = "ThorPresentation";

    private static native String nativeCompanionState();
    private static native void nativeQuickAction(int action, int value);

    private final BOTWRecompAndroidActivity activity;
    private final DisplayManager displayManager;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean resumed;
    private volatile int mode = -1; // -1 auto, 1 on, 0 off
    private CompanionPresentation presentation;

    private final Runnable refreshTick = new Runnable() {
        @Override
        public void run() {
            if (!resumed || presentation == null) return;
            presentation.refresh();
            ui.postDelayed(this, 250);
        }
    };

    ThorPresentation(BOTWRecompAndroidActivity activity) {
        this.activity = activity;
        this.displayManager = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
    }

    void resume() {
        resumed = true;
        if (displayManager != null) displayManager.registerDisplayListener(this, ui);
        syncDisplay();
    }

    void pause() {
        resumed = false;
        ui.removeCallbacks(refreshTick);
        if (displayManager != null) displayManager.unregisterDisplayListener(this);
        dismiss();
    }

    void setMode(int newMode) {
        mode = newMode;
        ui.post(this::syncDisplay);
    }

    @Override
    public void onDisplayAdded(int displayId) {
        syncDisplay();
    }

    @Override
    public void onDisplayRemoved(int displayId) {
        syncDisplay();
    }

    @Override
    public void onDisplayChanged(int displayId) {
        syncDisplay();
    }

    private Display findSecondaryDisplay() {
        if (displayManager == null) return null;
        Display[] pres = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        for (Display d : pres) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY && d.getState() != Display.STATE_OFF) return d;
        }
        for (Display d : displayManager.getDisplays()) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY && d.getState() != Display.STATE_OFF) return d;
        }
        return null;
    }

    private void syncDisplay() {
        if (!resumed || mode == 0) {
            dismiss();
            return;
        }
        Display target = findSecondaryDisplay();
        if (target == null) {
            dismiss();
            return;
        }
        if (presentation != null && presentation.getDisplay() != null &&
                presentation.getDisplay().getDisplayId() == target.getDisplayId() && presentation.isShowing()) {
            return;
        }
        dismiss();
        try {
            presentation = new CompanionPresentation(activity, target);
            presentation.show();
            ui.removeCallbacks(refreshTick);
            ui.post(refreshTick);
            Log.i(TAG, "attached bottom-screen companion to display " + target.getDisplayId() + " (" + target.getName() + ")");
        } catch (Throwable t) {
            Log.w(TAG, "presentation show failed: " + t);
            presentation = null;
        }
    }

    private void dismiss() {
        ui.removeCallbacks(refreshTick);
        if (presentation != null) {
            try { presentation.dismiss(); } catch (Throwable ignored) { }
            presentation = null;
        }
    }

    private static final class CompassView extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cross = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float headingDeg = 0f;
        private boolean hasHeading = false;

        CompassView(Context ctx) {
            super(ctx);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(4f);
            ring.setColor(0xFF43C6F7);
            cross.setStyle(Paint.Style.STROKE);
            cross.setStrokeWidth(2f);
            cross.setColor(0x4443C6F7);
            arrow.setStyle(Paint.Style.FILL);
            arrow.setColor(0xFFE7C573);
            label.setColor(0xFF9EDCF5);
            label.setTextSize(26f);
            label.setTextAlign(Paint.Align.CENTER);
            label.setTypeface(Typeface.DEFAULT_BOLD);
        }

        void setHeading(double deg, boolean valid) {
            float f = (float) deg;
            if (hasHeading == valid && Math.abs(headingDeg - f) < 0.5f) return;
            hasHeading = valid;
            headingDeg = f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w * 0.5f, cy = h * 0.5f;
            float r = Math.min(w, h) * 0.38f;
            c.drawCircle(cx, cy, r, ring);
            c.drawCircle(cx, cy, r * 0.6f, cross);
            c.drawLine(cx - r, cy, cx + r, cy, cross);
            c.drawLine(cx, cy - r, cx, cy + r, cross);
            c.drawText("N", cx, cy - r - 10f, label);

            c.save();
            c.translate(cx, cy);
            if (hasHeading) c.rotate(headingDeg);
            path.reset();
            path.moveTo(0f, -r * 0.72f);
            path.lineTo(r * 0.26f, r * 0.42f);
            path.lineTo(0f, r * 0.18f);
            path.lineTo(-r * 0.26f, r * 0.42f);
            path.close();
            arrow.setColor(hasHeading ? 0xFFE7C573 : 0x559EDCF5);
            c.drawPath(path, arrow);
            c.restore();
        }
    }

    private final class CompanionPresentation extends Presentation {
        private TextView headerStats, worldText, gearText, runeText, lanText;
        private Button btn30, btn40, btn60, btnOverlay, btnShadows, btnThermal, btnMenu;
        private CompassView compass;
        private boolean curShowFps = true, curShadows = true, curThermalCap = true;

        CompanionPresentation(Context ctx, Display display) {
            super(ctx, display);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window w = getWindow();
            if (w != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                           WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            LinearLayout root = new LinearLayout(getContext());
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(0xFF0A111A);
            int pad = 28;
            root.setPadding(pad, pad, pad, pad);

            TextView title = new TextView(getContext());
            title.setText("SHEIKAH SLATE  ·  AYN THOR");
            title.setTextColor(0xFF43C6F7);
            title.setTextSize(17f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            root.addView(title);

            headerStats = makeCardText(16f, 0xFFEBF4FA);
            root.addView(wrapCard(headerStats), lpMargin(0, 12, 0, 12));

            LinearLayout mid = new LinearLayout(getContext());
            mid.setOrientation(LinearLayout.HORIZONTAL);
            mid.setWeightSum(1f);

            compass = new CompassView(getContext());
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, 260, 0.36f);
            clp.setMargins(0, 0, 14, 0);
            mid.addView(wrapViewCard(compass), clp);

            LinearLayout infoCol = new LinearLayout(getContext());
            infoCol.setOrientation(LinearLayout.VERTICAL);
            worldText = makeCardText(14f, 0xFFD9EEF9);
            runeText = makeCardText(14f, 0xFFE7C573);
            gearText = makeCardText(13f, 0xFFA4C8DA);
            infoCol.addView(worldText);
            infoCol.addView(runeText, lpMargin(0, 8, 0, 8));
            infoCol.addView(gearText);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.64f);
            mid.addView(wrapViewCard(infoCol), ilp);
            root.addView(mid, lpMargin(0, 0, 0, 12));

            LinearLayout fpsRow = new LinearLayout(getContext());
            fpsRow.setOrientation(LinearLayout.HORIZONTAL);
            btn30 = makeBtn("30 FPS", () -> safeAction(1, 1));
            btn40 = makeBtn("40 FPS", () -> safeAction(1, 4));
            btn60 = makeBtn("60 FPS", () -> safeAction(1, 2));
            btnMenu = makeBtn("Menu", () -> safeAction(5, 0));
            addWeighted(fpsRow, btn30, btn40, btn60, btnMenu);
            root.addView(fpsRow, lpMargin(0, 0, 0, 10));

            LinearLayout toggleRow = new LinearLayout(getContext());
            toggleRow.setOrientation(LinearLayout.HORIZONTAL);
            btnOverlay = makeBtn("Top HUD", () -> safeAction(2, curShowFps ? 0 : 1));
            btnShadows = makeBtn("Shadows", () -> safeAction(3, curShadows ? 0 : 1));
            btnThermal = makeBtn("Thermal Cap", () -> safeAction(4, curThermalCap ? 0 : 1));
            addWeighted(toggleRow, btnOverlay, btnShadows, btnThermal);
            root.addView(toggleRow, lpMargin(0, 0, 0, 12));

            lanText = makeCardText(13f, 0xFF9EDCF5);
            root.addView(wrapCard(lanText));

            setContentView(root);
            refresh();
        }

        private void safeAction(int action, int value) {
            try { nativeQuickAction(action, value); } catch (Throwable ignored) { }
            refresh();
        }

        void refresh() {
            try {
                String raw = nativeCompanionState();
                JSONObject st = new JSONObject(raw);
                double fps = st.optDouble("fps", 0);
                double gpuMs = st.optDouble("gpuMs", 0);
                int fpsMode = st.optInt("fpsMode", 1);
                int fpsNow = st.optInt("fpsNow", 1);
                double battPct = st.optDouble("battPct", -1);
                double battTemp = st.optDouble("battTempC", -1);
                double watts = st.optDouble("watts", 0);
                int thermal = st.optInt("thermal", -1);
                curShowFps = st.optBoolean("showFps", true);
                curShadows = st.optBoolean("shadows", true);
                curThermalCap = st.optBoolean("thermalCap", true);

                if (st.optInt("dualScreen", -1) != mode) {
                    int next = st.optInt("dualScreen", -1);
                    if (next == 0) {
                        setMode(0);
                        return;
                    }
                }

                String targetLabel = fpsNow == 4 ? "40" : fpsNow == 2 ? "60" : fpsNow == 3 ? "20" : fpsNow == 1 ? "30" : "Auto";
                headerStats.setText(String.format(Locale.ROOT,
                        "%.1f FPS (Target %s)   ·   GPU %.1f ms\nBattery %.0f%%   ·   %.1f°C   ·   %.2f W   ·   Thermal %s\n%s",
                        fps, targetLabel, gpuMs, battPct, battTemp, watts,
                        thermal >= 3 ? "HOT" : thermal >= 0 ? "OK" : "--",
                        st.optString("gpu", "")));

                boolean inGame = st.optBoolean("inGame", false);
                boolean worldReady = st.optBoolean("worldReady", false);
                if (!inGame) {
                    worldText.setText("Prelaunch / Launcher active");
                    runeText.setText("Rune: --");
                    gearText.setText("Launch game to see live Hyrule telemetry");
                    compass.setHeading(0, false);
                } else if (!worldReady) {
                    worldText.setText("Loading / Title Screen (v" + st.optInt("gameVersion", 0) + ")");
                    runeText.setText("Rune: --");
                    gearText.setText("");
                    compass.setHeading(0, false);
                } else {
                    String map = st.optString("map", "MainField");
                    double x = st.optDouble("x", 0), y = st.optDouble("y", 0), z = st.optDouble("z", 0);
                    boolean hasH = !st.isNull("heading");
                    double h = st.optDouble("heading", 0);
                    worldText.setText(String.format(Locale.ROOT, "Area: %s\nPos: %.0f, %.0f, %.0f   Hdg: %s",
                            map, x, y, z, hasH ? String.format(Locale.ROOT, "%.0f°", h) : "--"));
                    compass.setHeading(h, hasH);
                    runeText.setText("Rune: " + runeName(st.optInt("rune", -1)));
                    gearText.setText(String.format(Locale.ROOT, "Sword: %s\nBow: %s   ·   Shield: %s",
                            shortItem(st.optString("sword", "")),
                            shortItem(st.optString("bow", "")),
                            shortItem(st.optString("shield", ""))));
                }

                styleBtn(btn30, fpsMode == 1);
                styleBtn(btn40, fpsMode == 4);
                styleBtn(btn60, fpsMode == 2);
                styleBtn(btnOverlay, curShowFps);
                styleBtn(btnShadows, curShadows);
                styleBtn(btnThermal, curThermalCap);
                styleBtn(btnMenu, false);

                JSONObject lan = new JSONObject(BOTWRecompAndroidActivity.lanSyncStateJson());
                boolean lanOn = lan.optBoolean("enabled", false);
                int peerCount = lan.has("peers") ? lan.getJSONArray("peers").length() : 0;
                String stMsg = lan.optString("status", "");
                lanText.setText(lanOn
                        ? String.format(Locale.ROOT, "Wi-Fi Cross-Save: %s:%d  ·  PIN %s  ·  %d peer(s)%s",
                                lan.optString("localIp", ""), lan.optInt("port", 18883), lan.optString("pin", "----"),
                                peerCount, stMsg.isEmpty() ? "" : ("\n" + stMsg))
                        : "Wi-Fi Cross-Save: Off (enable in Saves tab to sync with Galaxy S23 Ultra)");
            } catch (Throwable ignored) { }
        }

        private String runeName(int r) {
            switch (r) {
                case 0: return "Remote Bomb (Round)";
                case 1: return "Remote Bomb (Square)";
                case 2: return "Magnesis";
                case 3: return "Stasis";
                case 4: return "Cryonis";
                case 5: return "Camera";
                case 6: return "Master Cycle Zero";
                case 7: return "amiibo";
                default: return "--";
            }
        }

        private String shortItem(String s) {
            if (s == null || s.isEmpty()) return "--";
            return s.replace("Weapon_", "").replace("Armor_", "");
        }

        private TextView makeCardText(float sp, int color) {
            TextView tv = new TextView(getContext());
            tv.setTextColor(color);
            tv.setTextSize(sp);
            return tv;
        }

        private LinearLayout wrapCard(View child) {
            return wrapViewCard(child);
        }

        private LinearLayout wrapViewCard(View child) {
            LinearLayout box = new LinearLayout(getContext());
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(22, 18, 22, 18);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF101D2C);
            bg.setCornerRadius(18f);
            bg.setStroke(2, 0x5543C6F7);
            box.setBackground(bg);
            box.addView(child);
            return box;
        }

        private Button makeBtn(String label, Runnable onClick) {
            Button b = new Button(getContext());
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(13f);
            b.setGravity(Gravity.CENTER);
            b.setOnClickListener(v -> onClick.run());
            styleBtn(b, false);
            return b;
        }

        private void styleBtn(Button b, boolean active) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF1E5F7E : 0xFF142436);
            bg.setCornerRadius(14f);
            bg.setStroke(2, active ? 0xFF43C6F7 : 0x4443C6F7);
            b.setBackground(bg);
            b.setTextColor(active ? 0xFFFFFFFF : 0xFFB8DCF0);
        }

        private void addWeighted(LinearLayout row, Button... btns) {
            row.setWeightSum(btns.length);
            for (int i = 0; i < btns.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) lp.setMarginStart(10);
                row.addView(btns[i], lp);
            }
        }

        private LinearLayout.LayoutParams lpMargin(int l, int t, int r, int b) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(l, t, r, b);
            return lp;
        }
    }
}
