package com.botwrecompandroid;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Dual-screen companion controller & Sheikah Slate telemetry dashboard for AYN Thor's bottom 1240x1080 display.
 * Uses FLAG_NOT_FOCUSABLE on the Presentation window so touching the bottom screen never steals gamepad focus
 * from SDLActivity on the primary top display.
 */
final class ThorPresentation implements DisplayManager.DisplayListener {
    private static final String TAG = "ThorPresentation";

    private static final int BG_ROOT = 0xFF091018;
    private static final int BG_CARD = 0xFF101C2A;
    private static final int BG_CARD_ALT = 0xFF0D1724;
    private static final int CYAN = 0xFF43C6F7;
    private static final int CYAN_DIM = 0x4443C6F7;
    private static final int GOLD = 0xFFE7C573;
    private static final int TEXT_PRIMARY = 0xFFEBF4FA;
    private static final int TEXT_MUTED = 0xFF9AC4D9;
    private static final int GREEN = 0xFF5CE08C;
    private static final int AMBER = 0xFFF3B34C;
    private static final int RED = 0xFFF06A6A;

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

    /** Compact directional compass widget rotated by live Link heading. */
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
            ring.setStrokeWidth(3.5f);
            ring.setColor(CYAN);
            cross.setStyle(Paint.Style.STROKE);
            cross.setStrokeWidth(1.5f);
            cross.setColor(CYAN_DIM);
            arrow.setStyle(Paint.Style.FILL);
            arrow.setColor(GOLD);
            label.setColor(TEXT_MUTED);
            label.setTextSize(22f);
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
            float cx = w * 0.5f, cy = h * 0.54f;
            float r = Math.min(w, h) * 0.36f;
            c.drawCircle(cx, cy, r, ring);
            c.drawCircle(cx, cy, r * 0.58f, cross);
            c.drawLine(cx - r, cy, cx + r, cy, cross);
            c.drawLine(cx, cy - r, cx, cy + r, cross);
            c.drawText("N", cx, cy - r - 8f, label);

            c.save();
            c.translate(cx, cy);
            if (hasHeading) c.rotate(headingDeg);
            path.reset();
            path.moveTo(0f, -r * 0.72f);
            path.lineTo(r * 0.27f, r * 0.42f);
            path.lineTo(0f, r * 0.18f);
            path.lineTo(-r * 0.27f, r * 0.42f);
            path.close();
            arrow.setColor(hasHeading ? GOLD : 0x559AC4D9);
            c.drawPath(path, arrow);
            c.restore();
        }
    }

    /**
     * Interactive 2D Sheikah Slate radar map for Hyrule MainField coordinates (x, z in roughly [-5000, 5000]).
     * Supports 1-finger pan, pinch zoom, breadcrumb trail, and auto-follow mode without taking focus.
     */
    private static final class HyruleMapView extends View {
        private static final float WORLD_HALF_W = 5200f;
        private static final float WORLD_HALF_H = 4400f;
        private static final int TRAIL_CAP = 180;

        private static final class Landmark {
            final String name;
            final float x, z;
            final boolean isTower;

            Landmark(String name, float x, float z, boolean isTower) {
                this.name = name;
                this.x = x;
                this.z = z;
                this.isTower = isTower;
            }
        }

        private static final Landmark[] LANDMARKS = {
                new Landmark("Hyrule Castle", -254f, -1060f, false),
                new Landmark("Central Tower", -770f, 320f, true),
                new Landmark("Great Plateau", -950f, 1950f, true),
                new Landmark("Dueling Peaks", 1180f, 1960f, true),
                new Landmark("Kakariko", 1830f, 990f, false),
                new Landmark("Hateno", 3450f, 2120f, true),
                new Landmark("Lanayru", 2520f, -350f, true),
                new Landmark("Zora's Domain", 3320f, -490f, false),
                new Landmark("Akkala", 3740f, -2060f, true),
                new Landmark("Death Mountain", 2500f, -2540f, false),
                new Landmark("Eldin", 1590f, -1980f, true),
                new Landmark("Woodland", 630f, -1440f, true),
                new Landmark("Korok Forest", 430f, -2140f, false),
                new Landmark("Hebra", -2860f, -2380f, true),
                new Landmark("Rito Village", -3620f, -1820f, false),
                new Landmark("Tabantha", -3490f, -290f, true),
                new Landmark("Ridgeland", -1990f, -440f, true),
                new Landmark("Gerudo Town", -3860f, 2890f, false),
                new Landmark("Wasteland", -2430f, 2410f, true),
                new Landmark("Lake", -220f, 3030f, true),
                new Landmark("Faron", 1480f, 3240f, true),
                new Landmark("Eventide", 4700f, 3620f, false)
        };

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint majorGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint towerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint townPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint playerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint playerGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path playerPath = new Path();
        private final Path towerPath = new Path();
        private final Path trailPath = new Path();

        private final float[] trailX = new float[TRAIL_CAP];
        private final float[] trailZ = new float[TRAIL_CAP];
        private int trailHead = 0;
        private int trailCount = 0;

        private float camX = -950f;
        private float camZ = 1950f;
        private float zoom = 1.6f; // 1.0 = whole Hyrule, up to 8.0
        private boolean followPlayer = true;

        private boolean inGame;
        private boolean worldReady;
        private String mapName = "";
        private float playerX, playerY, playerZ;
        private float headingDeg;
        private boolean hasHeading;

        private final ScaleGestureDetector scaleDetector;
        private float lastTouchX, lastTouchY;
        private boolean dragging;
        private Runnable onModeChanged;

        HyruleMapView(Context ctx) {
            super(ctx);
            bgPaint.setColor(0xFF07111B);
            gridPaint.setColor(0x2243C6F7);
            gridPaint.setStrokeWidth(1f);
            majorGridPaint.setColor(0x4443C6F7);
            majorGridPaint.setStrokeWidth(1.5f);
            majorGridPaint.setPathEffect(new DashPathEffect(new float[]{6f, 6f}, 0f));

            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0x6643C6F7);

            towerPaint.setStyle(Paint.Style.FILL_AND_STROKE);
            towerPaint.setStrokeWidth(2f);
            towerPaint.setColor(0xFF33B8EA);

            townPaint.setStyle(Paint.Style.FILL);
            townPaint.setColor(0xAA9EDCF5);

            labelPaint.setColor(0xCC9EDCF5);
            labelPaint.setTextSize(19f);
            labelPaint.setTextAlign(Paint.Align.CENTER);

            trailPaint.setStyle(Paint.Style.STROKE);
            trailPaint.setStrokeWidth(3f);
            trailPaint.setColor(0xAA43C6F7);
            trailPaint.setStrokeCap(Paint.Cap.ROUND);
            trailPaint.setStrokeJoin(Paint.Join.ROUND);

            playerGlow.setStyle(Paint.Style.FILL);
            playerGlow.setColor(0x38E7C573);

            playerPaint.setStyle(Paint.Style.FILL);
            playerPaint.setColor(GOLD);

            statusPaint.setColor(TEXT_MUTED);
            statusPaint.setTextSize(22f);
            statusPaint.setTextAlign(Paint.Align.CENTER);
            statusPaint.setTypeface(Typeface.DEFAULT_BOLD);

            scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    setZoom(zoom * detector.getScaleFactor());
                    return true;
                }
            });
        }

        void setOnModeChanged(Runnable r) {
            onModeChanged = r;
        }

        boolean isFollowPlayer() {
            return followPlayer;
        }

        void recenter() {
            followPlayer = true;
            if (worldReady) {
                camX = playerX;
                camZ = playerZ;
            }
            if (onModeChanged != null) onModeChanged.run();
            invalidate();
        }

        void adjustZoom(float factor) {
            setZoom(zoom * factor);
        }

        private void setZoom(float next) {
            zoom = Math.max(0.85f, Math.min(8.5f, next));
            invalidate();
        }

        void updateTelemetry(boolean inGame, boolean worldReady, String map,
                             double x, double y, double z, double hdg, boolean hasH) {
            boolean dirty = this.inGame != inGame || this.worldReady != worldReady
                    || !TextUtils.equals(this.mapName, map);
            this.inGame = inGame;
            this.worldReady = worldReady;
            this.mapName = map != null ? map : "";
            this.playerX = (float) x;
            this.playerY = (float) y;
            this.playerZ = (float) z;
            this.headingDeg = (float) hdg;
            this.hasHeading = hasH;

            boolean mainField = worldReady && ("MainField".equals(this.mapName) || this.mapName.isEmpty());
            if (mainField) {
                if (trailCount > 0) {
                    int prevIdx = (trailHead - 1 + TRAIL_CAP) % TRAIL_CAP;
                    float dx = this.playerX - trailX[prevIdx];
                    float dz = this.playerZ - trailZ[prevIdx];
                    float d2 = dx * dx + dz * dz;
                    if (d2 > 450f * 450f) {
                        // Teleport / shrine warp resets breadcrumb line
                        trailCount = 0;
                        trailHead = 0;
                    }
                    if (trailCount == 0 || d2 >= 25f * 25f) {
                        pushTrail(this.playerX, this.playerZ);
                        dirty = true;
                    }
                } else {
                    pushTrail(this.playerX, this.playerZ);
                    dirty = true;
                }
                if (followPlayer) {
                    if (Math.abs(camX - this.playerX) > 1f || Math.abs(camZ - this.playerZ) > 1f) {
                        camX = this.playerX;
                        camZ = this.playerZ;
                        dirty = true;
                    }
                }
            }
            if (dirty || worldReady) invalidate();
        }

        private void pushTrail(float x, float z) {
            trailX[trailHead] = x;
            trailZ[trailHead] = z;
            trailHead = (trailHead + 1) % TRAIL_CAP;
            if (trailCount < TRAIL_CAP) trailCount++;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            scaleDetector.onTouchEvent(ev);
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchX = ev.getX();
                lastTouchY = ev.getY();
                dragging = true;
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && dragging && !scaleDetector.isInProgress() && ev.getPointerCount() == 1) {
                float dx = ev.getX() - lastTouchX;
                float dy = ev.getY() - lastTouchY;
                if (Math.abs(dx) > 2f || Math.abs(dy) > 2f) {
                    float scale = pixelsPerMeter();
                    if (scale > 0f) {
                        camX = clamp(camX - dx / scale, -WORLD_HALF_W, WORLD_HALF_W);
                        camZ = clamp(camZ - dy / scale, -WORLD_HALF_H, WORLD_HALF_H);
                        if (followPlayer) {
                            followPlayer = false;
                            if (onModeChanged != null) onModeChanged.run();
                        }
                        invalidate();
                    }
                    lastTouchX = ev.getX();
                    lastTouchY = ev.getY();
                }
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dragging = false;
            }
            return super.onTouchEvent(ev);
        }

        private static float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        private float pixelsPerMeter() {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return 0f;
            float base = Math.min(w / (WORLD_HALF_W * 2f), h / (WORLD_HALF_H * 2f));
            return base * zoom;
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            c.drawRect(0, 0, w, h, bgPaint);

            float scale = pixelsPerMeter();
            float cx = w * 0.5f;
            float cy = h * 0.5f;

            // Grid every 1000 meters across [-5000, 5000]
            for (int m = -5000; m <= 5000; m += 1000) {
                float sx = cx + (m - camX) * scale;
                if (sx >= 0 && sx <= w) c.drawLine(sx, 0, sx, h, m == 0 ? majorGridPaint : gridPaint);
                float sz = cy + (m - camZ) * scale;
                if (sz >= 0 && sz <= h) c.drawLine(0, sz, w, sz, m == 0 ? majorGridPaint : gridPaint);
            }

            // Hyrule world bounds box
            float bx0 = cx + (-WORLD_HALF_W - camX) * scale;
            float bx1 = cx + (WORLD_HALF_W - camX) * scale;
            float bz0 = cy + (-WORLD_HALF_H - camZ) * scale;
            float bz1 = cy + (WORLD_HALF_H - camZ) * scale;
            c.drawRect(bx0, bz0, bx1, bz1, borderPaint);

            // Landmarks & Towers
            boolean showLabels = zoom >= 1.15f;
            for (Landmark lm : LANDMARKS) {
                float sx = cx + (lm.x - camX) * scale;
                float sy = cy + (lm.z - camZ) * scale;
                if (sx < -60 || sx > w + 60 || sy < -40 || sy > h + 40) continue;
                if (lm.isTower) {
                    float d = 7f;
                    towerPath.reset();
                    towerPath.moveTo(sx, sy - d);
                    towerPath.lineTo(sx + d, sy);
                    towerPath.lineTo(sx, sy + d);
                    towerPath.lineTo(sx - d, sy);
                    towerPath.close();
                    c.drawPath(towerPath, towerPaint);
                } else {
                    c.drawCircle(sx, sy, 4.5f, townPaint);
                }
                if (showLabels || !lm.isTower) {
                    c.drawText(lm.name, sx, sy + 24f, labelPaint);
                }
            }

            // Player trail on MainField
            if (trailCount >= 2) {
                trailPath.reset();
                int start = (trailHead - trailCount + TRAIL_CAP) % TRAIL_CAP;
                for (int i = 0; i < trailCount; i++) {
                    int idx = (start + i) % TRAIL_CAP;
                    float sx = cx + (trailX[idx] - camX) * scale;
                    float sy = cy + (trailZ[idx] - camZ) * scale;
                    if (i == 0) trailPath.moveTo(sx, sy);
                    else trailPath.lineTo(sx, sy);
                }
                c.drawPath(trailPath, trailPaint);
            }

            boolean onMainField = worldReady && ("MainField".equals(mapName) || mapName.isEmpty());
            if (onMainField) {
                float px = cx + (playerX - camX) * scale;
                float py = cy + (playerZ - camZ) * scale;
                c.drawCircle(px, py, 20f, playerGlow);

                c.save();
                c.translate(px, py);
                if (hasHeading) c.rotate(headingDeg);
                playerPath.reset();
                playerPath.moveTo(0f, -14f);
                playerPath.lineTo(10f, 11f);
                playerPath.lineTo(0f, 5f);
                playerPath.lineTo(-10f, 11f);
                playerPath.close();
                c.drawPath(playerPath, playerPaint);
                c.restore();
            } else {
                String msg = !inGame ? "Launch BOTW to stream live Hyrule position"
                        : !worldReady ? "Loading world telemetry..."
                        : ("Interior / Dungeon: " + mapName);
                c.drawText(msg, cx, cy, statusPaint);
            }
        }
    }

    /** Rolling sparkline history of FPS and GPU frame time (250 ms sample buckets). */
    private static final class FrameHistoryView extends View {
        private static final int CAP = 64;
        private final float[] fpsHist = new float[CAP];
        private final float[] gpuHist = new float[CAP];
        private int head = 0;
        private int count = 0;
        private float targetFps = 30f;

        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint targetLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fpsLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gpuLine = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path fpsPath = new Path();
        private final Path gpuPath = new Path();

        FrameHistoryView(Context ctx) {
            super(ctx);
            bg.setColor(0xFF07111B);
            grid.setColor(0x2243C6F7);
            grid.setStrokeWidth(1f);

            targetLine.setColor(0x665CE08C);
            targetLine.setStrokeWidth(2f);
            targetLine.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));

            fpsLine.setStyle(Paint.Style.STROKE);
            fpsLine.setStrokeWidth(3.2f);
            fpsLine.setColor(CYAN);
            fpsLine.setStrokeCap(Paint.Cap.ROUND);
            fpsLine.setStrokeJoin(Paint.Join.ROUND);

            gpuLine.setStyle(Paint.Style.STROKE);
            gpuLine.setStrokeWidth(2.4f);
            gpuLine.setColor(GOLD);
            gpuLine.setStrokeCap(Paint.Cap.ROUND);
            gpuLine.setStrokeJoin(Paint.Join.ROUND);

            textPaint.setColor(TEXT_MUTED);
            textPaint.setTextSize(20f);
        }

        void pushSample(float fps, float gpuMs, float targetFps) {
            fpsHist[head] = Math.max(0f, Math.min(70f, fps));
            gpuHist[head] = Math.max(0f, Math.min(50f, gpuMs));
            head = (head + 1) % CAP;
            if (count < CAP) count++;
            this.targetFps = targetFps > 0f ? targetFps : 30f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            c.drawRect(0, 0, w, h, bg);

            float topPad = 30f, botPad = 14f, plotH = Math.max(20f, h - topPad - botPad);
            float maxFps = 65f;
            float maxMs = 45f;

            for (int f = 15; f <= 60; f += 15) {
                float y = topPad + plotH * (1f - f / maxFps);
                c.drawLine(0, y, w, y, grid);
            }

            float ty = topPad + plotH * (1f - Math.min(maxFps, targetFps) / maxFps);
            c.drawLine(0, ty, w, ty, targetLine);

            if (count >= 2) {
                fpsPath.reset();
                gpuPath.reset();
                int start = (head - count + CAP) % CAP;
                float dx = w / (float) (CAP - 1);
                int offset = CAP - count;
                for (int i = 0; i < count; i++) {
                    int idx = (start + i) % CAP;
                    float x = (offset + i) * dx;
                    float yFps = topPad + plotH * (1f - fpsHist[idx] / maxFps);
                    float yGpu = topPad + plotH * (1f - gpuHist[idx] / maxMs);
                    if (i == 0) {
                        fpsPath.moveTo(x, yFps);
                        gpuPath.moveTo(x, yGpu);
                    } else {
                        fpsPath.lineTo(x, yFps);
                        gpuPath.lineTo(x, yGpu);
                    }
                }
                c.drawPath(gpuPath, gpuLine);
                c.drawPath(fpsPath, fpsLine);
            }

            int lastIdx = (head - 1 + CAP) % CAP;
            float curFps = count > 0 ? fpsHist[lastIdx] : 0f;
            float curGpu = count > 0 ? gpuHist[lastIdx] : 0f;
            c.drawText(String.format(Locale.ROOT, "FPS %.1f (cyan)  ·  Target %.0f  ·  GPU %.1f ms (gold)",
                    curFps, targetFps, curGpu), 14f, 22f, textPaint);
        }
    }

    private final class CompanionPresentation extends Presentation {
        private TextView topStatsBadge, topBatteryBadge;
        private Button tabSlateBtn, tabPerfBtn, tabSyncBtn, headerMenuBtn;
        private LinearLayout pageSlate, pagePerf, pageSync;

        // Tab 0: Slate & Map
        private HyruleMapView mapView;
        private Button btnFollow, btnZoomIn, btnZoomOut;
        private CompassView compass;
        private TextView worldText, runeText, gearText, quickStatusText;
        private Button qBtn30, qBtn40, qBtn60, qBtnHud;

        // Tab 1: Perf & Controls
        private FrameHistoryView frameHist;
        private TextView perfDetailText, driverText;
        private Button pBtnAuto, pBtn20, pBtn30, pBtn40, pBtn60;
        private Button pBtnHud, pBtnShadows, pBtnThermal, pBtnMenu;

        // Tab 2: Wi-Fi Sync (pure touch UI so FLAG_NOT_FOCUSABLE never loses focus)
        private TextView lanSummaryText, pinEntryText, peersHeaderText;
        private Button btnToggleSync, btnMatchPin, btnClearPin;
        private LinearLayout peersContainer;
        private String enteredPin = "";
        private String lastLanPeersSig = "";
        private boolean localLanEnabled = false;
        private String localLanPin = "";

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
            root.setBackgroundColor(BG_ROOT);
            root.setPadding(20, 16, 20, 16);

            // Top persistent Sheikah header bar
            LinearLayout topBar = new LinearLayout(getContext());
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(getContext());
            title.setText("SHEIKAH SLATE");
            title.setTextColor(CYAN);
            title.setTextSize(15f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            topBar.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            topStatsBadge = makeCardText(14f, TEXT_PRIMARY);
            topStatsBadge.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            slp.setMarginStart(16);
            topBar.addView(topStatsBadge, slp);

            topBatteryBadge = makeCardText(13f, TEXT_MUTED);
            topBatteryBadge.setGravity(Gravity.END);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginEnd(12);
            topBar.addView(topBatteryBadge, blp);

            headerMenuBtn = makeBtn("Menu", () -> safeAction(5, 0));
            headerMenuBtn.setPadding(20, 8, 20, 8);
            topBar.addView(headerMenuBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(topBar, lpMargin(0, 0, 0, 10));

            // Tab switcher row
            LinearLayout tabRow = new LinearLayout(getContext());
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabSlateBtn = makeBtn("Slate & Map", () -> switchTab(0));
            tabPerfBtn = makeBtn("Perf & Controls", () -> switchTab(1));
            tabSyncBtn = makeBtn("Wi-Fi Sync", () -> switchTab(2));
            addWeighted(tabRow, tabSlateBtn, tabPerfBtn, tabSyncBtn);
            root.addView(tabRow, lpMargin(0, 0, 0, 12));

            // Content host
            FrameLayout pages = new FrameLayout(getContext());
            pageSlate = buildSlatePage();
            pagePerf = buildPerfPage();
            pageSync = buildSyncPage();
            pages.addView(pageSlate, matchParent());
            pages.addView(pagePerf, matchParent());
            pages.addView(pageSync, matchParent());
            root.addView(pages, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            setContentView(root);
            switchTab(0);
            refresh();
        }

        private LinearLayout buildSlatePage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.HORIZONTAL);
            page.setWeightSum(1f);

            // Left: Interactive Hyrule Radar Map with overlay controls
            FrameLayout mapCard = new FrameLayout(getContext());
            styleBox(mapCard, BG_CARD, CYAN_DIM, 18f);
            mapCard.setPadding(10, 10, 10, 10);

            mapView = new HyruleMapView(getContext());
            mapView.setOnModeChanged(() -> ui.post(this::updateMapFollowButton));
            mapCard.addView(mapView, matchParent());

            LinearLayout mapBtns = new LinearLayout(getContext());
            mapBtns.setOrientation(LinearLayout.HORIZONTAL);
            mapBtns.setGravity(Gravity.END);
            btnFollow = makeBtn("Follow", () -> {
                mapView.recenter();
                updateMapFollowButton();
            });
            btnZoomOut = makeBtn("−", () -> mapView.adjustZoom(0.75f));
            btnZoomIn = makeBtn("+", () -> mapView.adjustZoom(1.33f));
            mapBtns.addView(btnZoomOut, compactBtnLp(0));
            mapBtns.addView(btnZoomIn, compactBtnLp(8));
            mapBtns.addView(btnFollow, compactBtnLp(8));

            FrameLayout.LayoutParams mblp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.END);
            mblp.setMargins(10, 10, 10, 10);
            mapCard.addView(mapBtns, mblp);

            LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.56f);
            leftLp.setMarginEnd(12);
            page.addView(mapCard, leftLp);

            // Right: Compass + Position + Gear + Quick Controls
            LinearLayout right = new LinearLayout(getContext());
            right.setOrientation(LinearLayout.VERTICAL);

            LinearLayout compassRow = new LinearLayout(getContext());
            compassRow.setOrientation(LinearLayout.HORIZONTAL);
            compassRow.setGravity(Gravity.CENTER_VERTICAL);
            compass = new CompassView(getContext());
            compassRow.addView(compass, new LinearLayout.LayoutParams(132, 132));
            worldText = makeCardText(13f, TEXT_PRIMARY);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            wlp.setMarginStart(12);
            compassRow.addView(worldText, wlp);
            right.addView(wrapViewCard(compassRow), lpMargin(0, 0, 0, 10));

            LinearLayout gearCol = new LinearLayout(getContext());
            gearCol.setOrientation(LinearLayout.VERTICAL);
            runeText = makeCardText(14f, GOLD);
            runeText.setTypeface(Typeface.DEFAULT_BOLD);
            gearText = makeCardText(13f, TEXT_MUTED);
            gearCol.addView(runeText);
            gearCol.addView(gearText, lpMargin(0, 6, 0, 0));
            right.addView(wrapViewCard(gearCol), lpMargin(0, 0, 0, 10));

            LinearLayout quickCard = new LinearLayout(getContext());
            quickCard.setOrientation(LinearLayout.VERTICAL);
            quickStatusText = makeCardText(12f, TEXT_MUTED);
            quickCard.addView(quickStatusText, lpMargin(0, 0, 0, 8));
            LinearLayout qRow = new LinearLayout(getContext());
            qRow.setOrientation(LinearLayout.HORIZONTAL);
            qBtn30 = makeBtn("30", () -> safeAction(1, 1));
            qBtn40 = makeBtn("40", () -> safeAction(1, 4));
            qBtn60 = makeBtn("60", () -> safeAction(1, 2));
            qBtnHud = makeBtn("HUD", () -> safeAction(2, curShowFps ? 0 : 1));
            addWeighted(qRow, qBtn30, qBtn40, qBtn60, qBtnHud);
            quickCard.addView(qRow);
            right.addView(wrapViewCard(quickCard));

            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.44f);
            page.addView(right, rightLp);
            return page;
        }

        private LinearLayout buildPerfPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            FrameLayout chartBox = new FrameLayout(getContext());
            styleBox(chartBox, BG_CARD, CYAN_DIM, 18f);
            chartBox.setPadding(14, 14, 14, 14);
            frameHist = new FrameHistoryView(getContext());
            chartBox.addView(frameHist, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 220));
            page.addView(chartBox, lpMargin(0, 0, 0, 12));

            perfDetailText = makeCardText(14f, TEXT_PRIMARY);
            driverText = makeCardText(12f, TEXT_MUTED);
            LinearLayout detailCol = new LinearLayout(getContext());
            detailCol.setOrientation(LinearLayout.VERTICAL);
            detailCol.addView(perfDetailText);
            detailCol.addView(driverText, lpMargin(0, 6, 0, 0));
            page.addView(wrapViewCard(detailCol), lpMargin(0, 0, 0, 12));

            TextView fpsHdr = makeCardText(12f, CYAN);
            fpsHdr.setText("FRAME PACING TARGET");
            fpsHdr.setTypeface(Typeface.DEFAULT_BOLD);
            page.addView(fpsHdr, lpMargin(4, 0, 0, 6));

            LinearLayout fpsRow = new LinearLayout(getContext());
            fpsRow.setOrientation(LinearLayout.HORIZONTAL);
            pBtnAuto = makeBtn("Auto", () -> safeAction(1, 0));
            pBtn20 = makeBtn("20 FPS", () -> safeAction(1, 3));
            pBtn30 = makeBtn("30 FPS", () -> safeAction(1, 1));
            pBtn40 = makeBtn("40 FPS (120Hz)", () -> safeAction(1, 4));
            pBtn60 = makeBtn("60 FPS", () -> safeAction(1, 2));
            addWeighted(fpsRow, pBtnAuto, pBtn20, pBtn30, pBtn40, pBtn60);
            page.addView(fpsRow, lpMargin(0, 0, 0, 12));

            TextView togHdr = makeCardText(12f, CYAN);
            togHdr.setText("RENDERING & THERMAL CONTROLS");
            togHdr.setTypeface(Typeface.DEFAULT_BOLD);
            page.addView(togHdr, lpMargin(4, 0, 0, 6));

            LinearLayout togRow = new LinearLayout(getContext());
            togRow.setOrientation(LinearLayout.HORIZONTAL);
            pBtnHud = makeBtn("Top Perf HUD", () -> safeAction(2, curShowFps ? 0 : 1));
            pBtnShadows = makeBtn("Shadows", () -> safeAction(3, curShadows ? 0 : 1));
            pBtnThermal = makeBtn("Thermal Cap", () -> safeAction(4, curThermalCap ? 0 : 1));
            pBtnMenu = makeBtn("Toggle In-Game Menu", () -> safeAction(5, 0));
            addWeighted(togRow, pBtnHud, pBtnShadows, pBtnThermal, pBtnMenu);
            page.addView(togRow);

            return page;
        }

        private LinearLayout buildSyncPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            // Top summary + Enable toggle
            LinearLayout hdrRow = new LinearLayout(getContext());
            hdrRow.setOrientation(LinearLayout.HORIZONTAL);
            hdrRow.setGravity(Gravity.CENTER_VERTICAL);
            lanSummaryText = makeCardText(13f, TEXT_PRIMARY);
            LinearLayout.LayoutParams lslp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lslp.setMarginEnd(12);
            hdrRow.addView(lanSummaryText, lslp);

            btnToggleSync = makeBtn("Turn On Sync", () -> {
                BOTWRecompAndroidActivity.lanSyncSetEnabled(!localLanEnabled);
                lastLanPeersSig = "";
                refresh();
            });
            btnToggleSync.setPadding(22, 12, 22, 12);
            hdrRow.addView(btnToggleSync, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            page.addView(wrapViewCard(hdrRow), lpMargin(0, 0, 0, 10));

            // Touch PIN pad (no soft keyboard / focus needed)
            LinearLayout pinCard = new LinearLayout(getContext());
            pinCard.setOrientation(LinearLayout.VERTICAL);
            LinearLayout pinTop = new LinearLayout(getContext());
            pinTop.setOrientation(LinearLayout.HORIZONTAL);
            pinTop.setGravity(Gravity.CENTER_VERTICAL);
            pinEntryText = makeCardText(14f, GOLD);
            pinEntryText.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams pelp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            pinTop.addView(pinEntryText, pelp);

            btnMatchPin = makeBtn("Use Own PIN", () -> {
                if (localLanPin != null && !localLanPin.isEmpty()) {
                    enteredPin = localLanPin;
                    updatePinDisplay();
                }
            });
            btnClearPin = makeBtn("Clear", () -> {
                enteredPin = "";
                updatePinDisplay();
            });
            pinTop.addView(btnMatchPin, compactBtnLp(8));
            pinTop.addView(btnClearPin, compactBtnLp(8));
            pinCard.addView(pinTop, lpMargin(0, 0, 0, 8));

            LinearLayout numRow = new LinearLayout(getContext());
            numRow.setOrientation(LinearLayout.HORIZONTAL);
            Button[] digits = new Button[10];
            for (int d = 0; d < 10; d++) {
                final String digit = String.valueOf((d + 1) % 10);
                digits[d] = makeBtn(digit, () -> {
                    if (enteredPin.length() >= 4) enteredPin = "";
                    enteredPin += digit;
                    updatePinDisplay();
                });
                digits[d].setPadding(4, 8, 4, 8);
            }
            addWeighted(numRow, digits);
            pinCard.addView(numRow);
            page.addView(wrapViewCard(pinCard), lpMargin(0, 0, 0, 10));

            peersHeaderText = makeCardText(12f, CYAN);
            peersHeaderText.setTypeface(Typeface.DEFAULT_BOLD);
            peersHeaderText.setText("NEARBY DEVICES (AYN THOR ↔ GALAXY S23 ULTRA)");
            page.addView(peersHeaderText, lpMargin(4, 0, 0, 6));

            ScrollView scroll = new ScrollView(getContext());
            peersContainer = new LinearLayout(getContext());
            peersContainer.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(peersContainer, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            page.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            updatePinDisplay();
            return page;
        }

        private void switchTab(int idx) {
            pageSlate.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
            pagePerf.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
            pageSync.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
            styleBtn(tabSlateBtn, idx == 0);
            styleBtn(tabPerfBtn, idx == 1);
            styleBtn(tabSyncBtn, idx == 2);
        }

        private void updateMapFollowButton() {
            if (btnFollow != null && mapView != null) {
                styleBtn(btnFollow, mapView.isFollowPlayer());
                btnFollow.setText(mapView.isFollowPlayer() ? "Following" : "Recenter");
            }
        }

        private void updatePinDisplay() {
            if (pinEntryText == null) return;
            String shown = enteredPin.isEmpty() ? "____" : (enteredPin + "____").substring(0, 4);
            pinEntryText.setText("Remote Peer PIN:  " + shown);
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
                double headroom = st.optDouble("headroom", -1);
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
                float targetNum = fpsNow == 4 ? 40f : fpsNow == 2 ? 60f : fpsNow == 3 ? 20f : 30f;

                topStatsBadge.setText(String.format(Locale.ROOT,
                        "%.1f / %s FPS  ·  GPU %.1f ms  ·  v%d",
                        fps, targetLabel, gpuMs, st.optInt("gameVersion", 0)));
                topStatsBadge.setTextColor(fps >= targetNum * 0.9f ? GREEN : fps >= targetNum * 0.65f ? AMBER : TEXT_PRIMARY);

                String thText = thermal >= 3 ? "HOT" : thermal >= 0 ? "OK" : "--";
                topBatteryBadge.setText(String.format(Locale.ROOT,
                        "%.0f%%  ·  %.1f°C  ·  %.2f W  ·  %s",
                        battPct, battTemp, watts, thText));
                topBatteryBadge.setTextColor(thermal >= 3 ? RED : thermal == 2 ? AMBER : TEXT_MUTED);

                boolean inGame = st.optBoolean("inGame", false);
                boolean worldReady = st.optBoolean("worldReady", false);
                String map = st.optString("map", "MainField");
                double x = st.optDouble("x", 0), y = st.optDouble("y", 0), z = st.optDouble("z", 0);
                boolean hasH = !st.isNull("heading");
                double h = st.optDouble("heading", 0);

                mapView.updateTelemetry(inGame, worldReady, map, x, y, z, h, hasH);
                updateMapFollowButton();

                if (!inGame) {
                    worldText.setText("Prelaunch / Launcher active\n\nStart BOTW to view live Hyrule map");
                    runeText.setText("Rune: --");
                    gearText.setText("Sword: --\nBow: --\nShield: --\nArrows: --");
                    compass.setHeading(0, false);
                } else if (!worldReady) {
                    worldText.setText("Loading / Title Screen\nGame v" + st.optInt("gameVersion", 0));
                    runeText.setText("Rune: --");
                    gearText.setText("Waiting for Hyrule world pointer...");
                    compass.setHeading(0, false);
                } else {
                    String hdgStr = hasH ? String.format(Locale.ROOT, "%.0f° (%s)", h, cardinal(h)) : "--";
                    worldText.setText(String.format(Locale.ROOT,
                            "Area: %s\nPos: %.0f, %.0f, %.0f\nAlt: %.0f m\nHdg: %s",
                            map, x, y, z, y, hdgStr));
                    compass.setHeading(h, hasH);
                    runeText.setText("Rune: " + runeName(st.optInt("rune", -1)));
                    gearText.setText(String.format(Locale.ROOT,
                            "Sword: %s\nBow: %s\nShield: %s\nArrows: %s",
                            shortItem(st.optString("sword", "")),
                            shortItem(st.optString("bow", "")),
                            shortItem(st.optString("shield", "")),
                            shortItem(st.optString("arrows", ""))));
                }

                quickStatusText.setText(String.format(Locale.ROOT,
                        "Quick Target (%s) · Shadows %s · Thermal %s",
                        targetLabel, curShadows ? "On" : "Off", curThermalCap ? "On" : "Off"));
                styleBtn(qBtn30, fpsMode == 1);
                styleBtn(qBtn40, fpsMode == 4);
                styleBtn(qBtn60, fpsMode == 2);
                styleBtn(qBtnHud, curShowFps);

                // Tab 1 updates
                frameHist.pushSample((float) fps, (float) gpuMs, targetNum);
                String hrStr = headroom >= 0 ? String.format(Locale.ROOT, "%.0f%%", headroom * 100.0) : "--";
                perfDetailText.setText(String.format(Locale.ROOT,
                        "Framerate: %.1f FPS (Configured: %s · Active: %s)   ·   GPU Frame: %.2f ms\n"
                                + "Battery: %.0f%%   ·   Temp: %.1f°C   ·   Power: %.2f W   ·   Thermal Status: %d   ·   Headroom: %s",
                        fps, modeName(fpsMode), targetLabel, gpuMs,
                        battPct, battTemp, watts, thermal, hrStr));
                driverText.setText("Vulkan Device / Driver: " + st.optString("gpu", "--"));

                styleBtn(pBtnAuto, fpsMode == 0);
                styleBtn(pBtn20, fpsMode == 3);
                styleBtn(pBtn30, fpsMode == 1);
                styleBtn(pBtn40, fpsMode == 4);
                styleBtn(pBtn60, fpsMode == 2);
                styleBtn(pBtnHud, curShowFps);
                styleBtn(pBtnShadows, curShadows);
                styleBtn(pBtnThermal, curThermalCap);
                styleBtn(pBtnMenu, false);
                styleBtn(headerMenuBtn, false);

                // Tab 2 updates
                refreshLanSync();
            } catch (Throwable ignored) { }
        }

        private void refreshLanSync() {
            try {
                String lanRaw = BOTWRecompAndroidActivity.lanSyncStateJson();
                JSONObject lan = new JSONObject(lanRaw);
                localLanEnabled = lan.optBoolean("enabled", false);
                localLanPin = lan.optString("pin", "");
                boolean busy = lan.optBoolean("busy", false);
                String status = lan.optString("status", "");
                String lastPeer = lan.optString("lastPeer", "");
                String localIp = lan.optString("localIp", "127.0.0.1");
                int port = lan.optInt("port", 18883);
                int localSlots = lan.optInt("localSlots", 0);
                String localHash = lan.optString("localHash", "");

                styleBtn(btnToggleSync, localLanEnabled);
                btnToggleSync.setText(localLanEnabled ? "Sync On (Tap to Stop)" : "Sync Off (Tap to Start)");

                StringBuilder sb = new StringBuilder();
                if (localLanEnabled) {
                    sb.append(String.format(Locale.ROOT,
                            "Listening at %s:%d  ·  Own PIN %s  ·  Local Saves: %d slot(s)",
                            localIp, port, localLanPin.isEmpty() ? "----" : localLanPin, localSlots));
                    if (!localHash.isEmpty()) sb.append(" (").append(localHash).append(")");
                } else {
                    sb.append("Wi-Fi Cross-Save is Off  ·  Local Saves: ").append(localSlots).append(" slot(s)");
                }
                if (busy) sb.append("\nTransfer in progress...");
                else if (!status.isEmpty()) sb.append("\n").append(status);
                lanSummaryText.setText(sb.toString());

                JSONArray peers = lan.optJSONArray("peers");
                int peerCount = peers != null ? peers.length() : 0;
                String peersSig = busy + "|" + localLanEnabled + "|" + lastPeer + "|" + (peers != null ? peers.toString() : "");
                if (!peersSig.equals(lastLanPeersSig)) {
                    lastLanPeersSig = peersSig;
                    rebuildPeerRows(peers, busy, lastPeer);
                }
                peersHeaderText.setText("NEARBY DEVICES (" + peerCount + " FOUND)");
            } catch (Throwable ignored) { }
        }

        private void rebuildPeerRows(JSONArray peers, boolean busy, String lastPeer) {
            peersContainer.removeAllViews();
            int n = peers != null ? peers.length() : 0;
            if (n == 0) {
                if (lastPeer != null && !lastPeer.isEmpty()) {
                    peersContainer.addView(makePeerCard("Last Connected Peer", lastPeer, 0, 0,
                            false, true, busy), lpMargin(0, 0, 0, 8));
                } else {
                    TextView empty = makeCardText(13f, TEXT_MUTED);
                    empty.setText(localLanEnabled
                            ? "Searching for Galaxy S23 Ultra or other BOTWRecompAndroid devices on the same Wi-Fi network..."
                            : "Turn Wi-Fi Sync On here and on your Galaxy S23 Ultra (Saves tab) to discover and transfer saves directly.");
                    peersContainer.addView(wrapViewCard(empty));
                }
                return;
            }
            for (int i = 0; i < n; i++) {
                JSONObject p = peers.optJSONObject(i);
                if (p == null) continue;
                String name = p.optString("name", "Android Device");
                String hostPort = p.optString("ip", "") + ":" + p.optInt("port", 18883);
                int ver = p.optInt("ver", 190);
                int slots = p.optInt("slots", 0);
                boolean sameHash = p.optBoolean("sameHash", false);
                boolean pinReq = p.optBoolean("pinRequired", true);
                peersContainer.addView(makePeerCard(name, hostPort, ver, slots, sameHash, pinReq, busy),
                        lpMargin(0, 0, 0, 8));
            }
        }

        private LinearLayout makePeerCard(String name, String hostPort, int ver, int slots,
                                          boolean sameHash, boolean pinReq, boolean busy) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView info = makeCardText(13f, TEXT_PRIMARY);
            if (ver > 0) {
                info.setText(String.format(Locale.ROOT,
                        "%s  (%s)\nv%d  ·  %d slot(s)  ·  %s  ·  %s",
                        name, hostPort, ver, slots,
                        sameHash ? "Saves Match" : "Differs",
                        pinReq ? "PIN Required" : "No PIN"));
            } else {
                info.setText(name + "  (" + hostPort + ")\nSaved host · Tap Pull or Push to reconnect");
            }
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.setMarginEnd(10);
            row.addView(info, ilp);

            Button pullBtn = makeBtn("Pull ↓", () -> {
                String p = !enteredPin.isEmpty() ? enteredPin : localLanPin;
                BOTWRecompAndroidActivity.lanSyncPull(hostPort, p);
                refresh();
            });
            Button pushBtn = makeBtn("Push ↑", () -> {
                String p = !enteredPin.isEmpty() ? enteredPin : localLanPin;
                BOTWRecompAndroidActivity.lanSyncPush(hostPort, p);
                refresh();
            });
            pullBtn.setEnabled(!busy);
            pushBtn.setEnabled(!busy);
            row.addView(pullBtn, compactBtnLp(0));
            row.addView(pushBtn, compactBtnLp(8));

            return wrapViewCard(row);
        }

        private String modeName(int m) {
            switch (m) {
                case 0: return "Auto";
                case 1: return "30";
                case 2: return "60";
                case 3: return "20";
                case 4: return "40";
                default: return String.valueOf(m);
            }
        }

        private String cardinal(double deg) {
            double d = ((deg % 360.0) + 360.0) % 360.0;
            String[] dirs = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
            return dirs[(int) Math.round(d / 45.0) % 8];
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

        private void styleBox(View v, int fill, int stroke, float radius) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(fill);
            bg.setCornerRadius(radius);
            bg.setStroke(2, stroke);
            v.setBackground(bg);
        }

        private LinearLayout wrapViewCard(View child) {
            LinearLayout box = new LinearLayout(getContext());
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(16, 12, 16, 12);
            styleBox(box, BG_CARD, CYAN_DIM, 16f);
            box.addView(child);
            return box;
        }

        private Button makeBtn(String label, Runnable onClick) {
            Button b = new Button(getContext());
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(13f);
            b.setGravity(Gravity.CENTER);
            b.setMinimumHeight(0);
            b.setMinHeight(0);
            b.setPadding(12, 10, 12, 10);
            b.setOnClickListener(v -> onClick.run());
            styleBtn(b, false);
            return b;
        }

        private void styleBtn(Button b, boolean active) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF1E5F7E : BG_CARD_ALT);
            bg.setCornerRadius(12f);
            bg.setStroke(2, active ? CYAN : CYAN_DIM);
            b.setBackground(bg);
            b.setTextColor(active ? 0xFFFFFFFF : 0xFFB8DCF0);
        }

        private void addWeighted(LinearLayout row, Button... btns) {
            row.setWeightSum(btns.length);
            for (int i = 0; i < btns.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) lp.setMarginStart(8);
                row.addView(btns[i], lp);
            }
        }

        private LinearLayout.LayoutParams compactBtnLp(int marginStart) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(marginStart);
            return lp;
        }

        private FrameLayout.LayoutParams matchParent() {
            return new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        private LinearLayout.LayoutParams lpMargin(int l, int t, int r, int b) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(l, t, r, b);
            return lp;
        }
    }
}
