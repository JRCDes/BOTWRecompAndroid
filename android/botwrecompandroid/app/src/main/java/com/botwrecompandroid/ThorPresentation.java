package com.botwrecompandroid;

import android.app.Presentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Clean hardware-accelerated Sheikah Slate companion on AYN Thor's bottom 1240x1080 display.
 * Uses zero View.LAYER_TYPE_SOFTWARE surfaces (preventing Display 1 HWUI black-square strobing)
 * and FLAG_NOT_FOCUSABLE so touch interactions never steal controller focus from Display 0.
 */
final class ThorPresentation implements DisplayManager.DisplayListener {
    private static final String TAG = "ThorPresentation";

    // Sheikah Slate palette (obsidian charcoal, luminous cyan, Champion gold, warm parchment text).
    private static final int BG_ROOT = 0xFF0A0E14;
    private static final int BG_CARD = 0xFF121822;
    private static final int BG_CARD_ALT = 0xFF192230;
    private static final int CYAN = 0xFF36CEFF;
    private static final int CYAN_DIM = 0xFF234357;
    private static final int GOLD = 0xFFE9CF84;
    private static final int TEXT_PRIMARY = 0xFFF3EFE0;
    private static final int TEXT_MUTED = 0xFF8FA2B2;
    private static final int GREEN = 0xFF6CD992;
    private static final int AMBER = 0xFFEAB354;
    private static final int RED = 0xFFE66D6D;

    private static final int QA_FPS_MODE = 1;
    private static final int QA_SHOW_FPS = 2;
    private static final int QA_SHADOWS = 3;
    private static final int QA_THERMAL_CAP = 4;
    private static final int QA_APP_MENU = 5;
    private static final int QA_CAM_SENS = 6;
    private static final int QA_CAM_CURVE = 7;
    private static final int QA_GAME_PAUSE = 8;

    private static final int USE_SELECT_RUNE = 1;
    private static final int USE_ACTIVATE_RUNE = 2;
    private static final int USE_ACTIVE_RUNE_L = 3;
    private static final int USE_EQUIP_SLOT = 4;

    private static native String nativeCompanionState();
    private static native void nativeQuickAction(int action, int value);
    private static native int[] nativeMapTile(int col, int row, int maxDim);
    private static native int[] nativeMapTowerRegions(int dim);
    private static native int[] nativeItemIcon(String actor);
    private static native String nativeInventoryState();
    private static native int nativeUseItem(int action, int param);

    private final BOTWRecompAndroidActivity activity;
    private final DisplayManager displayManager;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean resumed;
    private volatile int mode = -1; // -1 auto, 1 on, 0 off
    private SlatePresentation presentation;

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
            presentation = new SlatePresentation(activity, target, () -> setMode(0));
            presentation.show();
            ui.removeCallbacks(refreshTick);
            ui.post(refreshTick);
            Log.i(TAG, "attached Sheikah Slate companion to display " + target.getDisplayId() + " (" + target.getName() + ")");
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

    /** Hardware-accelerated directional compass indicator. */
    private static final class CompassView extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cross = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float headingDeg;
        private boolean hasHeading;

        CompassView(Context ctx) {
            super(ctx);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3f);
            ring.setColor(CYAN);
            cross.setStyle(Paint.Style.STROKE);
            cross.setStrokeWidth(1.5f);
            cross.setColor(CYAN_DIM);
            arrow.setStyle(Paint.Style.FILL);
            arrow.setColor(GOLD);
            label.setColor(TEXT_MUTED);
            label.setTextSize(20f);
            label.setTextAlign(Paint.Align.CENTER);
            label.setTypeface(Typeface.DEFAULT_BOLD);
        }

        void setHeading(double deg, boolean valid) {
            float f = (float) deg;
            if (hasHeading == valid && Math.abs(headingDeg - f) < 1.0f) return;
            hasHeading = valid;
            headingDeg = f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w * 0.5f, cy = h * 0.54f;
            float r = Math.min(w, h) * 0.35f;
            c.drawCircle(cx, cy, r, ring);
            c.drawCircle(cx, cy, r * 0.55f, cross);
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
     * Hardware-accelerated interactive Sheikah Slate map over MainField [-5000, 5000].
     * Unactivated tower regions remain veiled until each MapTower_01..15 flag activates.
     */
    private static final class SheikahMapView extends View {
        private static final float WORLD_HALF = 5000f;
        private static final int GRID_N = 10;
        private static final int REGION_DIM = 128;
        private static final int OVERVIEW_PX = 128;
        private static final int TRAIL_CAP = 180;

        private static final class Landmark {
            final String name;
            final float x, z;
            final int kind; // 0 town/area, 1 tower, 2 castle
            final int towerBit; // 0..14 when MapTower_XX known, -1 otherwise

            Landmark(String name, float x, float z, int kind) {
                this(name, x, z, kind, -1);
            }

            Landmark(String name, float x, float z, int kind, int towerBit) {
                this.name = name;
                this.x = x;
                this.z = z;
                this.kind = kind;
                this.towerBit = towerBit;
            }
        }

        private static final Landmark[] LANDMARKS = {
                new Landmark("Hyrule Castle", -254f, -1060f, 2),
                new Landmark("Central Tower", -770f, 320f, 1),
                new Landmark("Great Plateau", -950f, 1950f, 1),
                new Landmark("Dueling Peaks", 1180f, 1960f, 1),
                new Landmark("Kakariko", 1830f, 990f, 0),
                new Landmark("Hateno", 3450f, 2120f, 1),
                new Landmark("Lanayru", 2520f, -350f, 1),
                new Landmark("Zora's Domain", 3320f, -490f, 0),
                new Landmark("Akkala", 3740f, -2060f, 1),
                new Landmark("Death Mountain", 2500f, -2540f, 0),
                new Landmark("Eldin", 1590f, -1980f, 1),
                new Landmark("Woodland", 630f, -1440f, 1),
                new Landmark("Korok Forest", 430f, -2140f, 0),
                new Landmark("Hebra", -2860f, -2380f, 1),
                new Landmark("Rito Village", -3620f, -1820f, 0),
                new Landmark("Tabantha", -3490f, -290f, 1),
                new Landmark("Ridgeland", -1990f, -440f, 1),
                new Landmark("Gerudo Town", -3860f, 2890f, 0),
                new Landmark("Wasteland", -2430f, 2410f, 1),
                new Landmark("Lake", -220f, 3030f, 1),
                new Landmark("Faron", 1480f, 3240f, 1),
                new Landmark("Eventide", 4700f, 3620f, 0)
        };

        private final Paint bgPaint = new Paint();
        private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint fogPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint veilPaint = new Paint();
        private final Paint gridPaint = new Paint();
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint towerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint towerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint towerLockedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint townPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint castlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint conePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint playerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint playerOutlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint playerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final Path playerPath = new Path();
        private final Path towerPath = new Path();
        private final Path trailPath = new Path();
        private final Rect srcRect = new Rect();
        private final RectF dstRect = new RectF();
        private final RectF coneRect = new RectF();

        private final float[] trailX = new float[TRAIL_CAP];
        private final float[] trailZ = new float[TRAIL_CAP];
        private int trailHead, trailCount;

        private float camX = -950f, camZ = 1950f, zoom = 1.6f;
        private boolean followPlayer = true;
        private boolean inGame, worldReady;
        private String mapName = "";
        private float playerX, playerZ, headingDeg;
        private boolean hasHeading;
        private int towersMask = -1;
        private int fogBuiltForMask = -2;
        private volatile int[] regionGrid;
        private Bitmap fogBitmap;

        private final ExecutorService tileExec = Executors.newSingleThreadExecutor();
        private final Handler mainUi = new Handler(Looper.getMainLooper());
        private final Bitmap[][] overviewTiles = new Bitmap[GRID_N][GRID_N];
        private final LruCache<Integer, Bitmap> hiTiles = new LruCache<>(24);
        private final Set<Integer> pendingTiles = Collections.synchronizedSet(new HashSet<>());
        private volatile boolean destroyed;

        private final ScaleGestureDetector scaleDetector;
        private float lastTouchX, lastTouchY;
        private boolean dragging;
        private Runnable onModeChanged;

        SheikahMapView(Context ctx) {
            super(ctx);
            bgPaint.setColor(0xFF071019);
            veilPaint.setColor(0xDC060D15);
            gridPaint.setColor(0x1E36CEFF);
            gridPaint.setStrokeWidth(1f);

            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0x6636CEFF);

            towerGlowPaint.setStyle(Paint.Style.STROKE);
            towerGlowPaint.setStrokeWidth(2f);
            towerGlowPaint.setColor(0x8836CEFF);

            towerPaint.setStyle(Paint.Style.FILL);
            towerPaint.setColor(CYAN);

            towerLockedPaint.setStyle(Paint.Style.STROKE);
            towerLockedPaint.setStrokeWidth(2f);
            towerLockedPaint.setColor(0xBBE9B957);

            townPaint.setStyle(Paint.Style.STROKE);
            townPaint.setStrokeWidth(2f);
            townPaint.setColor(GOLD);

            castlePaint.setStyle(Paint.Style.STROKE);
            castlePaint.setStrokeWidth(2.5f);
            castlePaint.setColor(RED);

            labelShadowPaint.setColor(0xDD040A10);
            labelShadowPaint.setTextSize(18f);
            labelShadowPaint.setTextAlign(Paint.Align.CENTER);
            labelShadowPaint.setTypeface(Typeface.DEFAULT_BOLD);

            labelPaint.setColor(0xFFE8F7FE);
            labelPaint.setTextSize(18f);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setTypeface(Typeface.DEFAULT_BOLD);

            trailPaint.setStyle(Paint.Style.STROKE);
            trailPaint.setStrokeWidth(3f);
            trailPaint.setColor(0x9936CEFF);
            trailPaint.setStrokeCap(Paint.Cap.ROUND);
            trailPaint.setStrokeJoin(Paint.Join.ROUND);

            conePaint.setStyle(Paint.Style.FILL);
            conePaint.setColor(0x3436CEFF);

            playerGlowPaint.setStyle(Paint.Style.FILL);
            playerGlowPaint.setColor(0x3436CEFF);

            playerOutlinePaint.setStyle(Paint.Style.STROKE);
            playerOutlinePaint.setStrokeWidth(3.5f);
            playerOutlinePaint.setStrokeJoin(Paint.Join.ROUND);
            playerOutlinePaint.setColor(0xFF071019);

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
            startAssetDecode();
        }

        void destroy() {
            destroyed = true;
            tileExec.shutdownNow();
            hiTiles.evictAll();
            if (fogBitmap != null) {
                fogBitmap.recycle();
                fogBitmap = null;
            }
            for (int r = 0; r < GRID_N; r++) {
                for (int c = 0; c < GRID_N; c++) {
                    if (overviewTiles[c][r] != null) {
                        overviewTiles[c][r].recycle();
                        overviewTiles[c][r] = null;
                    }
                }
            }
        }

        private void startAssetDecode() {
            tileExec.execute(() -> {
                if (!destroyed) {
                    try {
                        int[] reg = nativeMapTowerRegions(REGION_DIM);
                        if (reg != null && reg.length == REGION_DIM * REGION_DIM) {
                            mainUi.post(() -> {
                                if (destroyed) return;
                                regionGrid = reg;
                                fogBuiltForMask = -2;
                                rebuildFogBitmap();
                                invalidate();
                            });
                        }
                    } catch (Throwable ignored) { }
                }
                for (int r = 0; r < GRID_N && !destroyed; r++) {
                    for (int c = 0; c < GRID_N && !destroyed; c++) {
                        int[] raw;
                        try {
                            raw = nativeMapTile(c, r, OVERVIEW_PX);
                        } catch (Throwable t) {
                            raw = null;
                        }
                        if (raw == null || raw.length < 3) continue;
                        int tw = raw[0], th = raw[1];
                        if (tw <= 0 || th <= 0 || raw.length < 2 + tw * th) continue;
                        final Bitmap tile = Bitmap.createBitmap(raw, 2, tw, tw, th, Bitmap.Config.ARGB_8888);
                        final int fc = c, fr = r;
                        mainUi.post(() -> {
                            if (destroyed) {
                                tile.recycle();
                                return;
                            }
                            if (overviewTiles[fc][fr] != null) overviewTiles[fc][fr].recycle();
                            overviewTiles[fc][fr] = tile;
                            invalidate();
                        });
                    }
                }
            });
        }

        private void requestHiTile(int col, int row) {
            if (destroyed) return;
            final int key = (col << 8) | row;
            if (hiTiles.get(key) != null || !pendingTiles.add(key)) return;
            tileExec.execute(() -> {
                try {
                    if (destroyed) return;
                    int[] raw = nativeMapTile(col, row, 512);
                    if (raw == null || raw.length < 3) return;
                    int tw = raw[0], th = raw[1];
                    if (tw <= 0 || th <= 0 || raw.length < 2 + tw * th) return;
                    final Bitmap bmp = Bitmap.createBitmap(raw, 2, tw, tw, th, Bitmap.Config.ARGB_8888);
                    mainUi.post(() -> {
                        if (destroyed) {
                            bmp.recycle();
                            return;
                        }
                        hiTiles.put(key, bmp);
                        invalidate();
                    });
                } catch (Throwable ignored) {
                } finally {
                    pendingTiles.remove(key);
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
                             double x, double z, double hdg, boolean hasH, int towers) {
            float fx = (float) x, fz = (float) z;
            float fh = hasH ? (float) hdg : this.headingDeg;
            boolean effHasH = this.hasHeading || hasH;
            int nextTowers = (inGame && worldReady && towers >= 0) ? (towers & 0x7FFF) : -1;
            boolean towersChanged = this.towersMask != nextTowers;
            boolean dirty = this.inGame != inGame || this.worldReady != worldReady || towersChanged
                    || !TextUtils.equals(this.mapName, map)
                    || Math.abs(this.playerX - fx) > 2.0f || Math.abs(this.playerZ - fz) > 2.0f
                    || (effHasH && Math.abs(this.headingDeg - fh) > 2.5f);

            this.inGame = inGame;
            this.worldReady = worldReady;
            this.towersMask = nextTowers;
            if (towersChanged) rebuildFogBitmap();
            this.mapName = map != null ? map : "";
            this.playerX = fx;
            this.playerZ = fz;
            if (hasH) {
                this.headingDeg = fh;
                this.hasHeading = true;
            } else if (!worldReady) {
                this.hasHeading = false;
            }

            boolean mainField = worldReady && ("MainField".equals(this.mapName) || this.mapName.isEmpty());
            if (mainField) {
                if (trailCount > 0) {
                    int prevIdx = (trailHead - 1 + TRAIL_CAP) % TRAIL_CAP;
                    float dx = this.playerX - trailX[prevIdx];
                    float dz = this.playerZ - trailZ[prevIdx];
                    float d2 = dx * dx + dz * dz;
                    if (d2 > 450f * 450f) {
                        trailCount = 0;
                        trailHead = 0;
                        dirty = true;
                    }
                    if (trailCount == 0 || d2 >= 30f * 30f) {
                        pushTrail(this.playerX, this.playerZ);
                        dirty = true;
                    }
                } else {
                    pushTrail(this.playerX, this.playerZ);
                    dirty = true;
                }
                if (followPlayer && (Math.abs(camX - this.playerX) > 2.0f || Math.abs(camZ - this.playerZ) > 2.0f)) {
                    camX = this.playerX;
                    camZ = this.playerZ;
                    dirty = true;
                }
            }
            if (dirty && getVisibility() == View.VISIBLE) invalidate();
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
                        camX = clamp(camX - dx / scale, -WORLD_HALF, WORLD_HALF);
                        camZ = clamp(camZ - dy / scale, -WORLD_HALF, WORLD_HALF);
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

        private int regionAtWorld(float wx, float wz) {
            int[] grid = regionGrid;
            if (grid == null) return -1;
            int ix = Math.max(0, Math.min(REGION_DIM - 1, (int) ((wx + WORLD_HALF) / (WORLD_HALF * 2f) * REGION_DIM)));
            int iz = Math.max(0, Math.min(REGION_DIM - 1, (int) ((wz + WORLD_HALF) / (WORLD_HALF * 2f) * REGION_DIM)));
            return grid[iz * REGION_DIM + ix];
        }

        private boolean isRegionLit(float wx, float wz) {
            int mask = towersMask;
            if (mask < 0) return false;
            if (mask == 0x7FFF) return true;
            int rid = regionAtWorld(wx, wz);
            return rid >= 0 && rid < 15 && ((mask & (1 << rid)) != 0);
        }

        private void rebuildFogBitmap() {
            int[] grid = regionGrid;
            int mask = towersMask;
            if (grid == null || mask < 0 || mask == 0x7FFF) {
                fogBuiltForMask = mask;
                return;
            }
            if (fogBuiltForMask == mask && fogBitmap != null && !fogBitmap.isRecycled()) return;
            fogBuiltForMask = mask;
            if (fogBitmap == null || fogBitmap.isRecycled()) {
                fogBitmap = Bitmap.createBitmap(REGION_DIM, REGION_DIM, Bitmap.Config.ARGB_8888);
            }
            int[] px = new int[REGION_DIM * REGION_DIM];
            for (int z = 0; z < REGION_DIM; z++) {
                int row = z * REGION_DIM;
                for (int x = 0; x < REGION_DIM; x++) {
                    int rid = grid[row + x];
                    boolean lit = rid >= 0 && rid < 15 && ((mask & (1 << rid)) != 0);
                    if (lit) {
                        px[row + x] = 0x00000000;
                        continue;
                    }
                    boolean edge = false;
                    if (x > 0) {
                        int n = grid[row + x - 1];
                        if (n >= 0 && n < 15 && ((mask & (1 << n)) != 0)) edge = true;
                    }
                    if (!edge && x + 1 < REGION_DIM) {
                        int n = grid[row + x + 1];
                        if (n >= 0 && n < 15 && ((mask & (1 << n)) != 0)) edge = true;
                    }
                    if (!edge && z > 0) {
                        int n = grid[(z - 1) * REGION_DIM + x];
                        if (n >= 0 && n < 15 && ((mask & (1 << n)) != 0)) edge = true;
                    }
                    if (!edge && z + 1 < REGION_DIM) {
                        int n = grid[(z + 1) * REGION_DIM + x];
                        if (n >= 0 && n < 15 && ((mask & (1 << n)) != 0)) edge = true;
                    }
                    px[row + x] = edge ? 0xDD146482 : 0xEA060D15;
                }
            }
            fogBitmap.setPixels(px, 0, REGION_DIM, 0, 0, REGION_DIM, REGION_DIM);
        }

        private static float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        private float pixelsPerMeter() {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return 0f;
            return Math.min(w / (WORLD_HALF * 2f), h / (WORLD_HALF * 2f)) * zoom;
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            c.drawRect(0, 0, w, h, bgPaint);

            float scale = pixelsPerMeter();
            float cx = w * 0.5f;
            float cy = h * 0.5f;

            float bx0 = cx + (-WORLD_HALF - camX) * scale;
            float bx1 = cx + (WORLD_HALF - camX) * scale;
            float bz0 = cy + (-WORLD_HALF - camZ) * scale;
            float bz1 = cy + (WORLD_HALF - camZ) * scale;

            // 1) Sheikah topographic terrain tiles (visible where region is lit; fail-closed veil otherwise)
            float tileWorld = 1000f;
            int c0 = Math.max(0, (int) Math.floor((-cx / scale + camX + WORLD_HALF) / tileWorld));
            int c1 = Math.min(GRID_N - 1, (int) Math.floor((cx / scale + camX + WORLD_HALF) / tileWorld));
            int r0 = Math.max(0, (int) Math.floor((-cy / scale + camZ + WORLD_HALF) / tileWorld));
            int r1 = Math.min(GRID_N - 1, (int) Math.floor((cy / scale + camZ + WORLD_HALF) / tileWorld));
            boolean wantHi = zoom >= 1.65f;
            for (int r = r0; r <= r1; r++) {
                for (int col = c0; col <= c1; col++) {
                    Bitmap tile = wantHi ? hiTiles.get((col << 8) | r) : null;
                    if (tile == null || tile.isRecycled()) {
                        tile = overviewTiles[col][r];
                        if (wantHi) requestHiTile(col, r);
                    }
                    if (tile != null && !tile.isRecycled()) {
                        float tx0 = cx + (-WORLD_HALF + col * tileWorld - camX) * scale;
                        float tz0 = cy + (-WORLD_HALF + r * tileWorld - camZ) * scale;
                        float tx1 = cx + (-WORLD_HALF + (col + 1) * tileWorld - camX) * scale;
                        float tz1 = cy + (-WORLD_HALF + (r + 1) * tileWorld - camZ) * scale;
                        srcRect.set(0, 0, tile.getWidth(), tile.getHeight());
                        dstRect.set(tx0, tz0, tx1, tz1);
                        c.drawBitmap(tile, srcRect, dstRect, tilePaint);
                    }
                }
            }

            if (towersMask != 0x7FFF) {
                if (regionGrid != null && towersMask >= 0 && fogBitmap != null && !fogBitmap.isRecycled()) {
                    srcRect.set(0, 0, REGION_DIM, REGION_DIM);
                    dstRect.set(bx0, bz0, bx1, bz1);
                    c.drawBitmap(fogBitmap, srcRect, dstRect, fogPaint);
                } else {
                    // Fail closed if towersMask or MapTower.beco is unavailable yet so unmapped areas never flash bright
                    c.drawRect(bx0, bz0, bx1, bz1, veilPaint);
                }
            }

            // 2) Sheikah grid & map boundary
            for (int m = -5000; m <= 5000; m += 1000) {
                float sx = cx + (m - camX) * scale;
                if (sx >= 0 && sx <= w) c.drawLine(sx, Math.max(0f, bz0), sx, Math.min(h, bz1), gridPaint);
                float sz = cy + (m - camZ) * scale;
                if (sz >= 0 && sz <= h) c.drawLine(Math.max(0f, bx0), sz, Math.min(w, bx1), sz, gridPaint);
            }
            c.drawRect(bx0, bz0, bx1, bz1, borderPaint);

            // 3) Landmarks & Towers
            for (Landmark lm : LANDMARKS) {
                float lx = cx + (lm.x - camX) * scale;
                float lz = cy + (lm.z - camZ) * scale;
                if (lx < -80 || lx > w + 80 || lz < -80 || lz > h + 80) continue;
                boolean lit = isRegionLit(lm.x, lm.z);
                if (lm.kind == 1) {
                    if (lit) {
                        c.drawCircle(lx, lz, 9.5f, towerGlowPaint);
                        drawDiamond(c, lx, lz, 5.5f, towerPaint);
                    } else {
                        drawDiamond(c, lx, lz, 5.5f, towerLockedPaint);
                    }
                } else if (lm.kind == 2) {
                    c.drawCircle(lx, lz, 8f, castlePaint);
                    c.drawCircle(lx, lz, 3f, castlePaint);
                } else if (lit && zoom >= 1.15f) {
                    c.drawCircle(lx, lz, 4.5f, townPaint);
                }
                if ((zoom >= 1.45f && lit) || lm.kind == 1 || lm.kind == 2) {
                    c.drawText(lm.name, lx + 1f, lz - 13f, labelShadowPaint);
                    c.drawText(lm.name, lx, lz - 14f, labelPaint);
                }
            }

            if (!inGame || !worldReady) {
                c.drawText(inGame ? "Syncing Sheikah Slate telemetry..." : "Launch BOTW to activate Sheikah Map",
                        cx, h * 0.5f, statusPaint);
                return;
            }

            if (!"MainField".equals(mapName) && !mapName.isEmpty()) {
                c.drawText("Interior / Dungeon: " + mapName, cx, h - 22f, statusPaint);
                return;
            }

            // 4) Breadcrumb trail
            if (trailCount >= 2) {
                trailPath.reset();
                int start = (trailHead - trailCount + TRAIL_CAP) % TRAIL_CAP;
                for (int i = 0; i < trailCount; i++) {
                    int idx = (start + i) % TRAIL_CAP;
                    float sx = cx + (trailX[idx] - camX) * scale;
                    float sz = cy + (trailZ[idx] - camZ) * scale;
                    if (i == 0) trailPath.moveTo(sx, sz);
                    else trailPath.lineTo(sx, sz);
                }
                c.drawPath(trailPath, trailPaint);
            }

            // 5) Player arrow + heading cone
            float px = cx + (playerX - camX) * scale;
            float pz = cy + (playerZ - camZ) * scale;
            c.drawCircle(px, pz, 20f, playerGlowPaint);
            if (hasHeading) {
                float rCone = 52f;
                coneRect.set(px - rCone, pz - rCone, px + rCone, pz + rCone);
                c.drawArc(coneRect, headingDeg - 90f - 28f, 56f, true, conePaint);
            }
            c.save();
            c.translate(px, pz);
            if (hasHeading) c.rotate(headingDeg);
            playerPath.reset();
            playerPath.moveTo(0f, -15f);
            playerPath.lineTo(10.5f, 11f);
            playerPath.lineTo(0f, 5f);
            playerPath.lineTo(-10.5f, 11f);
            playerPath.close();
            c.drawPath(playerPath, playerOutlinePaint);
            c.drawPath(playerPath, playerPaint);
            c.restore();
        }

        private void drawDiamond(Canvas c, float cx, float cy, float r, Paint p) {
            towerPath.reset();
            towerPath.moveTo(cx, cy - r);
            towerPath.lineTo(cx + r, cy);
            towerPath.lineTo(cx, cy + r);
            towerPath.lineTo(cx - r, cy);
            towerPath.close();
            c.drawPath(towerPath, p);
        }
    }

    private static final class InvItem {
        final int slot, type, use, value;
        final boolean equipped;
        final String actor, name;

        InvItem(int slot, int type, int use, int value, boolean equipped, String actor, String name) {
            this.slot = slot;
            this.type = type;
            this.use = use;
            this.value = value;
            this.equipped = equipped;
            this.actor = actor;
            this.name = (name != null && !name.isEmpty()) ? name : actor;
        }
    }

    /** Secondary-display Sheikah Slate dashboard cleanly structured around Map / Inventory / Status. */
    private static final class SlatePresentation extends Presentation {
        private static final String PREFS = "botwrecomp_thor_slate_v2";
        private static final String KEY_TAB = "active_tab";
        private static final String KEY_FULLSCREEN = "map_fullscreen";
        private static final String[] INV_CATS = {"Weapons", "Bows", "Shields", "Armor", "Materials", "Food", "Key / Runes"};

        private final Handler ui = new Handler(Looper.getMainLooper());
        private final ExecutorService invStateExec = Executors.newSingleThreadExecutor();
        private final ExecutorService invIconExec = Executors.newFixedThreadPool(2);
        private final LruCache<String, Bitmap> invIconCache = new LruCache<>(128);
        private final Set<String> invIconPending = Collections.synchronizedSet(new HashSet<>());
        private final Set<String> invIconFailed = Collections.synchronizedSet(new HashSet<>());
        private final SharedPreferences prefs;
        private final Runnable onDisableDual;

        private int activeTab;
        private boolean mapFullscreen;
        private boolean presStopped;

        private LinearLayout rootLayout, topBar;
        private TextView headerStats, tabMapBtn, tabInvBtn, tabStatusBtn, headerMenuBtn;
        private FrameLayout pageHost;

        // Page 0: Sheikah Map
        private FrameLayout pageMap;
        private SheikahMapView mapView;
        private TextView mapOverlayHud, mapBtnFollow, mapBtnFull;

        // Page 1: Inventory
        private LinearLayout pageInv, invRuneStrip, invGridHost;
        private ScrollView invScroll;
        private final TextView[] invCatBtns = new TextView[INV_CATS.length];
        private TextView invStatusText, invDetailName, invDetailMeta;
        private Button invActionBtn;
        private int activeInvCat = 0;
        private int invActiveRune = -1;
        private int invRunesOwned = 0xFF;
        private final List<InvItem> invItems = new ArrayList<>();
        private String lastInvJson = "";
        private volatile boolean invInFlight;
        private int selectedInvSlot = -1;
        private String selectedInvActor = "";
        private InvItem currentDetailItem;
        private String invActionNote = "";
        private long invActionNoteUntilMs;
        private int invPollTick;

        // Page 2: Status & Quick Controls
        private ScrollView pageStatus;
        private CompassView compass;
        private TextView statusWorldText, statusGearText, statusRuneText, statusPerfText, statusDriverText;
        private Button sBtnUseRune, sBtnSavePause, sBtn30, sBtn40, sBtn60, sBtnHud, sBtnShadows, sBtnThermal, sBtnMenu;
        private Button cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve;
        private boolean curShowFps = true, curShadows = true, curThermalCap = true;
        private int curCamCurve;

        SlatePresentation(Context outerContext, Display display, Runnable onDisableDual) {
            super(outerContext, display);
            this.onDisableDual = onDisableDual;
            this.prefs = outerContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            this.activeTab = Math.max(0, Math.min(2, prefs.getInt(KEY_TAB, 0)));
            this.mapFullscreen = prefs.getBoolean(KEY_FULLSCREEN, false);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window w = getWindow();
            if (w != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }

            rootLayout = new LinearLayout(getContext());
            rootLayout.setOrientation(LinearLayout.VERTICAL);
            rootLayout.setBackgroundColor(BG_ROOT);
            rootLayout.setPadding(18, 12, 18, 12);

            topBar = buildTopBar();
            rootLayout.addView(topBar, lpMargin(0, 0, 0, 10));

            pageHost = new FrameLayout(getContext());
            pageMap = buildMapPage();
            pageInv = buildInventoryPage();
            pageStatus = buildStatusPage();
            pageHost.addView(pageMap, matchParent());
            pageHost.addView(pageInv, matchParent());
            pageHost.addView(pageStatus, matchParent());
            rootLayout.addView(pageHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            setContentView(rootLayout);
            switchTab(activeTab);
            refresh();
        }

        @Override
        protected void onStop() {
            presStopped = true;
            ui.removeCallbacksAndMessages(null);
            if (mapView != null) mapView.destroy();
            invStateExec.shutdownNow();
            invIconExec.shutdownNow();
            invIconCache.evictAll();
            super.onStop();
        }

        private LinearLayout buildTopBar() {
            LinearLayout bar = new LinearLayout(getContext());
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(12, 8, 12, 8);
            styleBox(bar, BG_CARD, CYAN_DIM, 8f);

            TextView title = makeText(14f, GOLD);
            title.setText("SHEIKAH SLATE");
            title.setTypeface(Typeface.DEFAULT_BOLD);
            bar.addView(title, lpMargin(0, 0, 14, 0));

            tabMapBtn = makeTabPill("Map", () -> switchTab(0));
            tabInvBtn = makeTabPill("Inventory", () -> switchTab(1));
            tabStatusBtn = makeTabPill("Status", () -> switchTab(2));
            bar.addView(tabMapBtn, lpMargin(0, 0, 6, 0));
            bar.addView(tabInvBtn, lpMargin(0, 0, 6, 0));
            bar.addView(tabStatusBtn, lpMargin(0, 0, 12, 0));

            headerStats = makeText(12f, TEXT_MUTED);
            headerStats.setSingleLine(true);
            headerStats.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            bar.addView(headerStats, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            headerMenuBtn = makeBtn("App Menu", () -> safeAction(QA_APP_MENU, 1));
            headerMenuBtn.setPadding(14, 6, 14, 6);
            bar.addView(headerMenuBtn, lpMargin(10, 0, 0, 0));
            return bar;
        }

        private FrameLayout buildMapPage() {
            FrameLayout wrap = new FrameLayout(getContext());
            styleBox(wrap, 0xFF071019, CYAN_DIM, 8f);
            wrap.setPadding(4, 4, 4, 4);

            mapView = new SheikahMapView(getContext());
            mapView.setOnModeChanged(this::updateMapFollowButton);
            wrap.addView(mapView, matchParent());

            mapOverlayHud = makeText(12f, TEXT_PRIMARY);
            mapOverlayHud.setPadding(12, 7, 12, 7);
            styleBox(mapOverlayHud, 0xCC0A111A, CYAN_DIM, 6f);
            FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            hudLp.setMargins(12, 12, 12, 12);
            wrap.addView(mapOverlayHud, hudLp);

            LinearLayout ctrl = new LinearLayout(getContext());
            ctrl.setOrientation(LinearLayout.HORIZONTAL);
            ctrl.setGravity(Gravity.CENTER_VERTICAL);
            Button zoomOut = makeBtn("−", () -> mapView.adjustZoom(0.75f));
            Button zoomIn = makeBtn("+", () -> mapView.adjustZoom(1.33f));
            TextView follow = makeMapActionPill("Follow", () -> mapView.recenter());
            TextView full = makeMapActionPill("Full", this::toggleMapFullscreen);
            mapBtnFollow = follow;
            mapBtnFull = full;
            zoomOut.setPadding(16, 7, 16, 7);
            zoomIn.setPadding(16, 7, 16, 7);
            ctrl.addView(zoomOut, lpMargin(0, 0, 6, 0));
            ctrl.addView(zoomIn, lpMargin(0, 0, 6, 0));
            ctrl.addView(follow, lpMargin(0, 0, 6, 0));
            ctrl.addView(full);
            FrameLayout.LayoutParams ctrlLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.END);
            ctrlLp.setMargins(12, 12, 12, 12);
            wrap.addView(ctrl, ctrlLp);
            updateMapFollowButton();
            return wrap;
        }

        private LinearLayout buildInventoryPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            LinearLayout catRow = new LinearLayout(getContext());
            catRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < INV_CATS.length; i++) {
                final int idx = i;
                invCatBtns[i] = makeTabPill(INV_CATS[i], () -> selectInvCategory(idx));
                invCatBtns[i].setTextSize(12f);
                invCatBtns[i].setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) clp.setMarginStart(5);
                catRow.addView(invCatBtns[i], clp);
            }
            page.addView(catRow, lpMargin(0, 0, 0, 8));

            invRuneStrip = new LinearLayout(getContext());
            invRuneStrip.setOrientation(LinearLayout.HORIZONTAL);
            invRuneStrip.setGravity(Gravity.CENTER_VERTICAL);
            invRuneStrip.setPadding(8, 6, 8, 6);
            styleBox(invRuneStrip, BG_CARD, CYAN_DIM, 6f);
            invRuneStrip.setVisibility(View.GONE);
            page.addView(invRuneStrip, lpMargin(0, 0, 0, 8));

            FrameLayout gridCard = new FrameLayout(getContext());
            styleBox(gridCard, BG_CARD, CYAN_DIM, 6f);
            gridCard.setPadding(10, 10, 10, 10);

            invScroll = new ScrollView(getContext());
            invScroll.setVerticalScrollBarEnabled(true);
            invScroll.setFocusable(false);
            invScroll.setFocusableInTouchMode(false);
            invGridHost = new LinearLayout(getContext());
            invGridHost.setOrientation(LinearLayout.VERTICAL);
            invScroll.addView(invGridHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            gridCard.addView(invScroll, matchParent());

            invStatusText = makeText(14f, TEXT_MUTED);
            invStatusText.setGravity(Gravity.CENTER);
            gridCard.addView(invStatusText, matchParent());
            page.addView(gridCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout detail = new LinearLayout(getContext());
            detail.setOrientation(LinearLayout.HORIZONTAL);
            detail.setGravity(Gravity.CENTER_VERTICAL);
            detail.setPadding(14, 10, 14, 10);
            styleBox(detail, BG_CARD, CYAN_DIM, 6f);

            LinearLayout col = new LinearLayout(getContext());
            col.setOrientation(LinearLayout.VERTICAL);
            invDetailName = makeText(16f, GOLD);
            invDetailName.setTypeface(Typeface.DEFAULT_BOLD);
            invDetailName.setSingleLine(true);
            invDetailName.setEllipsize(TextUtils.TruncateAt.END);
            invDetailMeta = makeText(12f, TEXT_MUTED);
            invDetailMeta.setSingleLine(true);
            invDetailMeta.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(invDetailName);
            col.addView(invDetailMeta, lpMargin(0, 2, 0, 0));
            detail.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            invActionBtn = makeBtn("Equip", () -> {});
            invActionBtn.setPadding(20, 9, 20, 9);
            invActionBtn.setVisibility(View.GONE);
            detail.addView(invActionBtn, lpMargin(12, 0, 0, 0));
            page.addView(detail, lpMargin(0, 8, 0, 0));

            selectInvCategory(0);
            return page;
        }

        private ScrollView buildStatusPage() {
            ScrollView sv = new ScrollView(getContext());
            sv.setVerticalScrollBarEnabled(true);
            sv.setFocusable(false);
            sv.setFocusableInTouchMode(false);

            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);
            sv.addView(page, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(getContext());
            topRow.setOrientation(LinearLayout.HORIZONTAL);

            // Left: Equipped Loadout & Actions
            LinearLayout gearCard = makeCardBox();
            TextView gearHdr = makeText(12f, CYAN);
            gearHdr.setText("EQUIPPED LOADOUT");
            gearHdr.setTypeface(Typeface.DEFAULT_BOLD);
            gearCard.addView(gearHdr, lpMargin(0, 0, 0, 6));

            statusGearText = makeText(14f, TEXT_PRIMARY);
            statusGearText.setLineSpacing(4f, 1f);
            gearCard.addView(statusGearText, lpMargin(0, 0, 0, 8));

            statusRuneText = makeText(13f, GOLD);
            statusRuneText.setTypeface(Typeface.DEFAULT_BOLD);
            gearCard.addView(statusRuneText, lpMargin(0, 0, 0, 8));

            LinearLayout actionRow = new LinearLayout(getContext());
            actionRow.setOrientation(LinearLayout.HORIZONTAL);
            sBtnUseRune = makeBtn("Use Rune (L)", () -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
            sBtnSavePause = makeBtn("Pause / Save (+)", () -> safeAction(QA_GAME_PAUSE, 1));
            addWeighted(actionRow, sBtnUseRune, sBtnSavePause);
            gearCard.addView(actionRow);

            // Right: Link Telemetry & Compass
            LinearLayout locCard = makeCardBox();
            TextView locHdr = makeText(12f, CYAN);
            locHdr.setText("LINK & HYRULE TELEMETRY");
            locHdr.setTypeface(Typeface.DEFAULT_BOLD);
            locCard.addView(locHdr, lpMargin(0, 0, 0, 6));

            LinearLayout locBody = new LinearLayout(getContext());
            locBody.setOrientation(LinearLayout.HORIZONTAL);
            locBody.setGravity(Gravity.CENTER_VERTICAL);
            statusWorldText = makeText(13f, TEXT_PRIMARY);
            statusWorldText.setLineSpacing(4f, 1f);
            compass = new CompassView(getContext());
            locBody.addView(statusWorldText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            locBody.addView(compass, new LinearLayout.LayoutParams(120, 120));
            locCard.addView(locBody);

            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            glp.setMarginEnd(10);
            topRow.addView(gearCard, glp);
            topRow.addView(locCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            page.addView(topRow, lpMargin(0, 0, 0, 10));

            // Performance & Visual Quick Controls
            LinearLayout ctrlCard = makeCardBox();
            TextView ctrlHdr = makeText(12f, CYAN);
            ctrlHdr.setText("PERFORMANCE & CAMERA TUNING");
            ctrlHdr.setTypeface(Typeface.DEFAULT_BOLD);
            ctrlCard.addView(ctrlHdr, lpMargin(0, 0, 0, 8));

            LinearLayout fpsRow = new LinearLayout(getContext());
            fpsRow.setOrientation(LinearLayout.HORIZONTAL);
            sBtn30 = makeBtn("30 FPS", () -> safeAction(QA_FPS_MODE, 1));
            sBtn40 = makeBtn("40 FPS", () -> safeAction(QA_FPS_MODE, 4));
            sBtn60 = makeBtn("60 FPS", () -> safeAction(QA_FPS_MODE, 2));
            sBtnHud = makeBtn("FPS HUD", () -> safeAction(QA_SHOW_FPS, curShowFps ? 0 : 1));
            sBtnShadows = makeBtn("Shadows", () -> safeAction(QA_SHADOWS, curShadows ? 0 : 1));
            sBtnThermal = makeBtn("Thermal", () -> safeAction(QA_THERMAL_CAP, curThermalCap ? 0 : 1));
            sBtnMenu = makeBtn("App Menu", () -> safeAction(QA_APP_MENU, 1));
            addWeighted(fpsRow, sBtn30, sBtn40, sBtn60, sBtnHud, sBtnShadows, sBtnThermal, sBtnMenu);
            ctrlCard.addView(fpsRow, lpMargin(0, 0, 0, 8));

            LinearLayout camRow = new LinearLayout(getContext());
            camRow.setOrientation(LinearLayout.HORIZONTAL);
            cBtn100 = makeBtn("Cam 100%", () -> safeAction(QA_CAM_SENS, 100));
            cBtn150 = makeBtn("150%", () -> safeAction(QA_CAM_SENS, 150));
            cBtn200 = makeBtn("200%", () -> safeAction(QA_CAM_SENS, 200));
            cBtn300 = makeBtn("300%", () -> safeAction(QA_CAM_SENS, 300));
            cBtnCurve = makeBtn("Curve: Stock", () -> safeAction(QA_CAM_CURVE, (curCamCurve + 1) % 3));
            addWeighted(camRow, cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve);
            ctrlCard.addView(camRow, lpMargin(0, 0, 0, 10));

            statusPerfText = makeText(13f, TEXT_PRIMARY);
            statusDriverText = makeText(12f, TEXT_MUTED);
            ctrlCard.addView(statusPerfText);
            ctrlCard.addView(statusDriverText, lpMargin(0, 4, 0, 0));
            page.addView(ctrlCard);
            return sv;
        }

        private void switchTab(int idx) {
            activeTab = idx;
            if (prefs != null) prefs.edit().putInt(KEY_TAB, idx).apply();
            pageMap.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
            pageInv.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
            pageStatus.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
            styleTabPill(tabMapBtn, idx == 0);
            styleTabPill(tabInvBtn, idx == 1);
            styleTabPill(tabStatusBtn, idx == 2);
            applyMapLayout();
            if (idx == 0 && mapView != null) mapView.invalidate();
            if (idx == 1) refreshInventory(true);
        }

        private void toggleMapFullscreen() {
            mapFullscreen = !mapFullscreen;
            if (prefs != null) prefs.edit().putBoolean(KEY_FULLSCREEN, mapFullscreen).apply();
            applyMapLayout();
        }

        private void applyMapLayout() {
            boolean edgeToEdge = (activeTab == 0) && mapFullscreen;
            topBar.setVisibility(edgeToEdge ? View.GONE : View.VISIBLE);
            if (edgeToEdge) {
                rootLayout.setPadding(0, 0, 0, 0);
                pageMap.setPadding(0, 0, 0, 0);
                styleBox(pageMap, 0xFF071019, 0x00000000, 0f);
                setTextIfChanged(mapBtnFull, "Exit Full");
            } else {
                rootLayout.setPadding(18, 12, 18, 12);
                pageMap.setPadding(4, 4, 4, 4);
                styleBox(pageMap, 0xFF071019, CYAN_DIM, 8f);
                setTextIfChanged(mapBtnFull, "Full");
            }
            styleTabPill(mapBtnFull, edgeToEdge);
        }

        private void updateMapFollowButton() {
            if (mapBtnFollow != null && mapView != null) {
                boolean f = mapView.isFollowPlayer();
                styleTabPill(mapBtnFollow, f);
                setTextIfChanged(mapBtnFollow, f ? "Following" : "Recenter");
            }
        }

        private void selectInvCategory(int catIdx) {
            activeInvCat = catIdx;
            for (int i = 0; i < invCatBtns.length; i++) {
                styleTabPill(invCatBtns[i], i == activeInvCat);
            }
            if (invScroll != null) invScroll.scrollTo(0, 0);
            renderInventoryGrid();
        }

        private boolean itemMatchesCategory(InvItem it, int cat) {
            switch (cat) {
                case 0: return it.type == 0;
                case 1: return it.type == 1 || it.type == 2;
                case 2: return it.type == 3;
                case 3: return it.type >= 4 && it.type <= 6;
                case 4: return it.type == 7;
                case 5: return it.type == 8;
                case 6: return it.type == 9;
                default: return false;
            }
        }

        private String invBadgeText(InvItem it) {
            if (it.type == 0 || it.type == 1 || it.type == 3) {
                if (it.value <= 0) return "";
                return String.valueOf(Math.max(1, (it.value + 50) / 100));
            }
            if (it.type == 2 || it.type == 7 || it.type == 8 || it.type == 9) {
                if (it.value <= 1 && it.type != 2) return "";
                return "x" + it.value;
            }
            return "";
        }

        private String invTypeLabel(int t) {
            switch (t) {
                case 0: return "Weapon";
                case 1: return "Bow";
                case 2: return "Arrow";
                case 3: return "Shield";
                case 4: return "Head Armor";
                case 5: return "Body Armor";
                case 6: return "Leg Armor";
                case 7: return "Material";
                case 8: return "Food / Elixir";
                case 9: return "Key Item";
                default: return "Item";
            }
        }

        private void refreshInventory(boolean force) {
            if ((!force && activeTab != 1) || presStopped || invInFlight) return;
            if (lastInvJson.isEmpty() && invItems.isEmpty() && invStatusText != null) {
                setTextIfChanged(invStatusText, "Loading Sheikah Pouch...");
                invStatusText.setVisibility(View.VISIBLE);
            }
            invInFlight = true;
            invStateExec.execute(() -> {
                String raw = null;
                try {
                    if (!presStopped) raw = nativeInventoryState();
                } catch (Throwable ignored) { }
                final String result = raw;
                ui.post(() -> {
                    invInFlight = false;
                    if (presStopped || result == null || result.equals(lastInvJson)) return;
                    applyInventoryJson(result);
                });
            });
        }

        private void applyInventoryJson(String raw) {
            try {
                lastInvJson = raw;
                JSONObject obj = new JSONObject(raw);
                boolean inGame = obj.optBoolean("inGame", false);
                boolean ready = obj.optBoolean("ready", false);
                invActiveRune = obj.optInt("rune", -1);
                invRunesOwned = obj.optInt("runesOwned", 0xFF);
                invItems.clear();
                JSONArray arr = obj.optJSONArray("items");
                if (ready && arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        invItems.add(new InvItem(
                                o.optInt("s", -1),
                                o.optInt("t", -1),
                                o.optInt("u", -1),
                                o.optInt("v", 0),
                                o.optBoolean("eq", false),
                                o.optString("a", ""),
                                o.optString("n", "")));
                    }
                }
                if (!inGame) {
                    invStatusText.setText("Launch BOTW to browse inventory");
                } else if (!ready) {
                    invStatusText.setText("Load a save file to inspect inventory");
                } else {
                    invStatusText.setText("");
                }
                for (int c = 0; c < INV_CATS.length; c++) {
                    int cnt = 0;
                    for (InvItem it : invItems) if (itemMatchesCategory(it, c)) cnt++;
                    invCatBtns[c].setText(cnt > 0 ? (INV_CATS[c] + " (" + cnt + ")") : INV_CATS[c]);
                }
                renderInventoryGrid();
            } catch (Throwable ignored) { }
        }

        private void renderInventoryGrid() {
            if (invGridHost == null) return;
            invGridHost.removeAllViews();

            if (activeInvCat == 6 && invRuneStrip != null) {
                invRuneStrip.removeAllViews();
                invRuneStrip.setVisibility(View.VISIBLE);
                String[] shortRunes = {"Bomb O", "Bomb []", "Magnesis", "Stasis", "Cryonis", "Camera", "Cycle", "amiibo"};
                for (int r = 0; r < shortRunes.length; r++) {
                    final int runeIdx = r;
                    final String runeLabel = shortRunes[r];
                    final boolean owned = (invRunesOwned & (1 << r)) != 0;
                    final boolean sel = (invActiveRune == r);
                    TextView pill = makeText(11f, sel ? 0xFFFFFFFF : owned ? TEXT_PRIMARY : 0x558FA2B2);
                    pill.setText(runeLabel);
                    pill.setGravity(Gravity.CENTER);
                    pill.setPadding(6, 7, 6, 7);
                    if (sel || owned) pill.setTypeface(Typeface.DEFAULT_BOLD);
                    styleBox(pill, sel ? 0xFF1A3A4F : owned ? BG_CARD_ALT : 0x55121822,
                            sel ? CYAN : owned ? CYAN_DIM : 0x33234357, 4f);
                    if (owned) {
                        pill.setOnClickListener(v -> triggerUseItem(
                                sel ? USE_ACTIVATE_RUNE : USE_SELECT_RUNE, runeIdx, runeLabel));
                    }
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    if (r > 0) lp.setMarginStart(5);
                    invRuneStrip.addView(pill, lp);
                }
                TextView useRuneBtn = makeText(11f, GOLD);
                useRuneBtn.setText("Use (L)");
                useRuneBtn.setGravity(Gravity.CENTER);
                useRuneBtn.setTypeface(Typeface.DEFAULT_BOLD);
                useRuneBtn.setPadding(12, 7, 12, 7);
                styleBox(useRuneBtn, 0xFF1F2A38, GOLD, 4f);
                useRuneBtn.setOnClickListener(v -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
                invRuneStrip.addView(useRuneBtn, lpMargin(8, 0, 0, 0));
            } else if (invRuneStrip != null) {
                invRuneStrip.setVisibility(View.GONE);
            }

            List<InvItem> shown = new ArrayList<>();
            for (InvItem it : invItems) {
                if (itemMatchesCategory(it, activeInvCat)) shown.add(it);
            }
            if (shown.isEmpty()) {
                invStatusText.setVisibility(View.VISIBLE);
                if (invItems.isEmpty() && invStatusText.getText().length() == 0) {
                    invStatusText.setText("No items found in this save yet");
                } else if (!invItems.isEmpty()) {
                    invStatusText.setText("No " + INV_CATS[activeInvCat] + " in pouch");
                }
                currentDetailItem = null;
                invDetailName.setText(INV_CATS[activeInvCat]);
                invDetailMeta.setText(activeActionNote(activeInvCat == 6 ? "Tap a rune above to switch or activate" : "Empty category"));
                if (activeInvCat == 6 && invActiveRune >= 0) {
                    invActionBtn.setVisibility(View.VISIBLE);
                    invActionBtn.setText("Use Rune (L)");
                    invActionBtn.setEnabled(true);
                    styleBtn(invActionBtn, true);
                    invActionBtn.setOnClickListener(v -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
                } else {
                    invActionBtn.setVisibility(View.GONE);
                }
                return;
            }
            invStatusText.setVisibility(View.GONE);

            InvItem inspected = shown.get(0);
            if (selectedInvSlot >= 0) {
                for (InvItem it : shown) {
                    if (it.slot == selectedInvSlot) { inspected = it; break; }
                }
            } else if (!selectedInvActor.isEmpty()) {
                for (InvItem it : shown) {
                    if (it.actor.equals(selectedInvActor)) { inspected = it; break; }
                }
            }
            updateInvDetail(inspected);

            final int cols = 5;
            LinearLayout row = null;
            for (int i = 0; i < shown.size(); i++) {
                if (i % cols == 0) {
                    row = new LinearLayout(getContext());
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setWeightSum(cols);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (i > 0) rlp.topMargin = 10;
                    invGridHost.addView(row, rlp);
                }
                final InvItem it = shown.get(i);
                FrameLayout cell = makeInvCell(it, it == inspected);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, 148, 1f);
                if (i % cols != 0) clp.setMarginStart(10);
                row.addView(cell, clp);
            }
            int rem = shown.size() % cols;
            if (rem != 0 && row != null) {
                for (int k = rem; k < cols; k++) {
                    View spacer = new View(getContext());
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 148, 1f);
                    slp.setMarginStart(10);
                    row.addView(spacer, slp);
                }
            }
        }

        private FrameLayout makeInvCell(InvItem it, boolean selected) {
            FrameLayout cell = new FrameLayout(getContext());
            int fill = it.equipped ? 0xFF142A3A : BG_CARD_ALT;
            int stroke = selected ? GOLD : it.equipped ? CYAN : CYAN_DIM;
            styleBox(cell, fill, stroke, 6f);
            cell.setPadding(8, 8, 8, 8);
            cell.setOnClickListener(v -> {
                boolean quickEquippable = (it.type == 0 || it.type == 1 || it.type == 2 || it.type == 3);
                if (selected && quickEquippable && !it.equipped) {
                    triggerUseItem(USE_EQUIP_SLOT, it.slot, it.name);
                    return;
                }
                selectedInvSlot = it.slot;
                selectedInvActor = it.actor;
                updateInvDetail(it);
                renderInventoryGrid();
            });

            TextView fallback = makeText(11f, TEXT_MUTED);
            fallback.setText(it.name);
            fallback.setGravity(Gravity.CENTER);
            cell.addView(fallback, matchParent());

            ImageView icon = new ImageView(getContext());
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            ilp.setMargins(6, 4, 6, 20);
            cell.addView(icon, ilp);
            bindItemIcon(it.actor, icon, fallback);

            if (it.equipped) {
                TextView eqTag = makeText(10f, 0xFF071019);
                eqTag.setText("E");
                eqTag.setTypeface(Typeface.DEFAULT_BOLD);
                eqTag.setPadding(6, 1, 6, 1);
                GradientDrawable eb = new GradientDrawable();
                eb.setColor(CYAN);
                eb.setCornerRadius(3f);
                eqTag.setBackground(eb);
                cell.addView(eqTag, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START));
            }

            String badge = invBadgeText(it);
            if (!badge.isEmpty()) {
                TextView cnt = makeText(11f, 0xFFFFFFFF);
                cnt.setText(badge);
                cnt.setTypeface(Typeface.DEFAULT_BOLD);
                cnt.setPadding(6, 1, 6, 1);
                GradientDrawable cb = new GradientDrawable();
                cb.setColor(0xCC071019);
                cb.setStroke(1, CYAN_DIM);
                cb.setCornerRadius(3f);
                cnt.setBackground(cb);
                cell.addView(cnt, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.END));
            }

            TextView nameLbl = makeText(10f, TEXT_PRIMARY);
            nameLbl.setText(it.name);
            nameLbl.setSingleLine(true);
            nameLbl.setEllipsize(TextUtils.TruncateAt.END);
            FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            nlp.setMarginEnd(badge.isEmpty() ? 0 : 38);
            cell.addView(nameLbl, nlp);
            return cell;
        }

        private void bindItemIcon(String actor, ImageView iv, TextView fallback) {
            iv.setTag(actor);
            if (actor == null || actor.isEmpty() || invIconFailed.contains(actor)) return;
            Bitmap cached = invIconCache.get(actor);
            if (cached != null && !cached.isRecycled()) {
                iv.setImageBitmap(cached);
                fallback.setVisibility(View.GONE);
                return;
            }
            if (presStopped || !invIconPending.add(actor)) return;
            invIconExec.execute(() -> {
                try {
                    if (presStopped) return;
                    int[] raw = nativeItemIcon(actor);
                    if (raw == null || raw.length < 3) { invIconFailed.add(actor); return; }
                    int w = raw[0], h = raw[1];
                    if (w <= 0 || h <= 0 || raw.length < 2 + w * h) { invIconFailed.add(actor); return; }
                    final Bitmap bmp = Bitmap.createBitmap(raw, 2, w, w, h, Bitmap.Config.ARGB_8888);
                    invIconCache.put(actor, bmp);
                    ui.post(() -> {
                        if (presStopped) return;
                        refreshIconsForActor(actor, bmp);
                    });
                } catch (Throwable ignored) {
                } finally {
                    invIconPending.remove(actor);
                }
            });
        }

        private void refreshIconsForActor(String actor, Bitmap bmp) {
            if (invGridHost == null || bmp.isRecycled()) return;
            for (int r = 0; r < invGridHost.getChildCount(); r++) {
                View rowV = invGridHost.getChildAt(r);
                if (!(rowV instanceof LinearLayout)) continue;
                LinearLayout row = (LinearLayout) rowV;
                for (int c = 0; c < row.getChildCount(); c++) {
                    View cellV = row.getChildAt(c);
                    if (!(cellV instanceof FrameLayout)) continue;
                    FrameLayout cell = (FrameLayout) cellV;
                    if (cell.getChildCount() >= 2 &&
                            cell.getChildAt(0) instanceof TextView &&
                            cell.getChildAt(1) instanceof ImageView) {
                        ImageView iv = (ImageView) cell.getChildAt(1);
                        if (actor.equals(iv.getTag())) {
                            iv.setImageBitmap(bmp);
                            cell.getChildAt(0).setVisibility(View.GONE);
                        }
                    }
                }
            }
        }

        private void updateInvDetail(InvItem it) {
            if (it == null) return;
            currentDetailItem = it;
            invDetailName.setText(it.name + (it.equipped ? "  [Equipped]" : ""));
            String badge = invBadgeText(it);
            String stat = "";
            if (it.type == 0 || it.type == 1 || it.type == 3) {
                stat = !badge.isEmpty() ? (" · Durability " + badge) : "";
            } else if (!badge.isEmpty()) {
                stat = " · Qty " + badge;
            }
            String meta = invTypeLabel(it.type) + stat;
            if ((it.type == 0 || it.type == 3) && !it.equipped) meta += " · Tap again or Equip";
            else if ((it.type == 1 || it.type == 2) && !it.equipped) meta += " · Hold ZR + Tap Swap";
            invDetailMeta.setText(activeActionNote(meta));

            invActionBtn.setVisibility(View.VISIBLE);
            if (it.type == 0 || it.type == 1 || it.type == 2 || it.type == 3) {
                if (it.equipped) {
                    invActionBtn.setText("Equipped");
                    invActionBtn.setEnabled(false);
                    styleBox(invActionBtn, 0xFF142A3A, CYAN, 4f);
                    invActionBtn.setTextColor(CYAN);
                    invActionBtn.setOnClickListener(null);
                } else {
                    invActionBtn.setText((it.type == 1 || it.type == 2) ? "Swap (ZR)" : "Equip");
                    invActionBtn.setEnabled(true);
                    styleBtn(invActionBtn, true);
                    invActionBtn.setOnClickListener(v -> triggerUseItem(USE_EQUIP_SLOT, it.slot, it.name));
                }
            } else {
                invActionBtn.setText("Pause (+)");
                invActionBtn.setEnabled(true);
                styleBtn(invActionBtn, false);
                invActionBtn.setOnClickListener(v -> safeAction(QA_GAME_PAUSE, 1));
            }
        }

        private String activeActionNote(String fallback) {
            if (!invActionNote.isEmpty() && android.os.SystemClock.uptimeMillis() < invActionNoteUntilMs) {
                return invActionNote;
            }
            return fallback;
        }

        private void showUseFeedback(int code, String label) {
            String msg;
            switch (code) {
                case 0: msg = label + ": already active / equipped"; break;
                case 1: msg = "Swapping to " + label + "..."; break;
                case 2: msg = "Close game pause menu (+) before quick-swapping"; break;
                case 3: msg = "Release ZR before quick-swapping weapon/shield"; break;
                case 5: msg = "Hold ZR to quick-swap bows/arrows, or use Pause (+)"; break;
                default: msg = "Enter gameplay to use " + label; break;
            }
            invActionNote = msg;
            invActionNoteUntilMs = android.os.SystemClock.uptimeMillis() + 2600L;
            if (currentDetailItem != null) updateInvDetail(currentDetailItem);
            else if (invDetailMeta != null) invDetailMeta.setText(msg);
            if (code == 1) {
                ui.postDelayed(() -> refreshInventory(true), 600);
                ui.postDelayed(() -> refreshInventory(true), 1200);
            }
        }

        private void triggerUseItem(int action, int param, String label) {
            if (presStopped) return;
            invStateExec.execute(() -> {
                int code = 4;
                try {
                    if (!presStopped) code = nativeUseItem(action, param);
                } catch (Throwable ignored) { }
                final int res = code;
                ui.post(() -> {
                    if (!presStopped) showUseFeedback(res, label);
                });
            });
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
                String gpu = st.optString("gpu", "--");
                double battPct = st.optDouble("battPct", -1);
                double battTemp = st.optDouble("battTempC", -1);
                double watts = st.optDouble("watts", 0);
                int thermal = st.optInt("thermal", -1);
                double headroom = st.optDouble("headroom", -1);
                curShowFps = st.optBoolean("showFps", true);
                curShadows = st.optBoolean("shadows", true);
                curThermalCap = st.optBoolean("thermalCap", true);
                if (st.optInt("dualScreen", -1) == 0 && onDisableDual != null) {
                    onDisableDual.run();
                    return;
                }

                String targetLbl = fpsNow == 4 ? "40" : fpsNow == 2 ? "60" : fpsNow == 3 ? "20" : fpsNow == 1 ? "30" : "Auto";
                float targetNum = fpsNow == 4 ? 40f : fpsNow == 2 ? 60f : fpsNow == 3 ? 20f : 30f;

                String thStr = thermal >= 3 ? "HOT" : thermal >= 0 ? "OK" : "--";
                setTextIfChanged(headerStats, String.format(Locale.ROOT,
                        "%.1f/%s FPS · %.1f ms · %.0f%% · %.1f°C",
                        fps, targetLbl, gpuMs, battPct, battTemp));
                headerStats.setTextColor(fps >= targetNum * 0.9f ? GREEN : fps >= targetNum * 0.65f ? AMBER : TEXT_MUTED);

                boolean inGame = st.optBoolean("inGame", false);
                boolean worldReady = st.optBoolean("worldReady", false);
                String map = st.optString("map", "MainField");
                double x = st.optDouble("x", 0), y = st.optDouble("y", 0), z = st.optDouble("z", 0);
                boolean hasH = !st.isNull("heading");
                double h = st.optDouble("heading", 0);
                int towers = st.optInt("towers", -1);

                mapView.updateTelemetry(inGame, worldReady, map, x, z, h, hasH, towers);
                updateMapFollowButton();

                String hdgCompact = hasH ? String.format(Locale.ROOT, "%s %.0f°", cardinal(h), h) : "--";
                if (!inGame) {
                    setTextIfChanged(mapOverlayHud, String.format(Locale.ROOT, "Prelaunch · %.1f FPS", fps));
                    setTextIfChanged(statusWorldText, "Launcher active\nStart BOTW to view live location");
                    setTextIfChanged(statusGearText, "Weapon: --\nBow: --\nShield: --\nArrows: --");
                    setTextIfChanged(statusRuneText, "Rune: --");
                    compass.setHeading(0, false);
                } else if (!worldReady) {
                    setTextIfChanged(mapOverlayHud, String.format(Locale.ROOT, "Loading (v%d) · %.1f FPS",
                            st.optInt("gameVersion", 0), fps));
                    setTextIfChanged(statusWorldText, "Title / Loading screen\nv" + st.optInt("gameVersion", 0));
                    setTextIfChanged(statusGearText, "Waiting for Hyrule world...");
                    setTextIfChanged(statusRuneText, "Rune: --");
                    compass.setHeading(0, false);
                } else {
                    String towerStr = towers >= 0
                            ? String.format(Locale.ROOT, "Towers %d/15", Integer.bitCount(towers & 0x7FFF))
                            : "Towers --";
                    setTextIfChanged(mapOverlayHud, String.format(Locale.ROOT,
                            "%s · %s · %.0f, %.0f · %s",
                            map, towerStr, x, z, hdgCompact));
                    setTextIfChanged(statusWorldText, String.format(Locale.ROOT,
                            "Area: %s\nPos: %.0f, %.0f, %.0f\nHeading: %s\n%s",
                            map, x, y, z, hdgCompact, towerStr));
                    compass.setHeading(h, hasH);
                    setTextIfChanged(statusGearText, String.format(Locale.ROOT,
                            "Weapon: %s\nBow: %s\nShield: %s\nArrows: %s",
                            displayGear(st.optString("sword", "")),
                            displayGear(st.optString("bow", "")),
                            displayGear(st.optString("shield", "")),
                            displayGear(st.optString("arrows", ""))));
                    setTextIfChanged(statusRuneText, "Rune: " + runeName(st.optInt("rune", -1)));
                }

                setTextIfChanged(statusPerfText, String.format(Locale.ROOT,
                        "%.1f / %s FPS · GPU %.2f ms · %.1f°C · %.2f W · Headroom %.2f · %s",
                        fps, targetLbl, gpuMs, battTemp, watts, headroom, thStr));
                setTextIfChanged(statusDriverText, "Driver: " + gpu);

                styleBtn(sBtn30, fpsMode == 1);
                styleBtn(sBtn40, fpsMode == 4);
                styleBtn(sBtn60, fpsMode == 2);
                styleBtn(sBtnHud, curShowFps);
                styleBtn(sBtnShadows, curShadows);
                styleBtn(sBtnThermal, curThermalCap);
                styleBtn(sBtnMenu, false);
                styleBtn(headerMenuBtn, false);

                int camPct = (int) Math.round(st.optDouble("camSens", 1.0) * 100.0);
                curCamCurve = st.optInt("camCurve", 0);
                styleBtn(cBtn100, camPct == 100);
                styleBtn(cBtn150, camPct == 150);
                styleBtn(cBtn200, camPct == 200);
                styleBtn(cBtn300, camPct == 300);
                setTextIfChanged(cBtnCurve, curCamCurve == 2 ? "Curve: Linear" : curCamCurve == 1 ? "Curve: Fast" : "Curve: Stock");
                styleBtn(cBtnCurve, curCamCurve != 0);

                if (activeTab == 1 && (invPollTick++ % 4 == 0)) {
                    refreshInventory(false);
                }
            } catch (Throwable ignored) { }
        }

        private static String displayGear(String s) {
            return (s == null || s.isEmpty()) ? "--" : s;
        }

        private static String cardinal(double deg) {
            double d = ((deg % 360.0) + 360.0) % 360.0;
            String[] dirs = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
            return dirs[(int) Math.round(d / 45.0) % 8];
        }

        private static String runeName(int r) {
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

        private LinearLayout makeCardBox() {
            LinearLayout box = new LinearLayout(getContext());
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(14, 12, 14, 12);
            styleBox(box, BG_CARD, CYAN_DIM, 8f);
            return box;
        }

        private TextView makeText(float sp, int color) {
            TextView tv = new TextView(getContext());
            tv.setTextColor(color);
            tv.setTextSize(sp);
            return tv;
        }

        private TextView makeTabPill(String label, Runnable onClick) {
            TextView tv = makeText(13f, TEXT_PRIMARY);
            tv.setText(label);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setPadding(16, 8, 16, 8);
            tv.setSingleLine(true);
            tv.setOnClickListener(v -> onClick.run());
            styleTabPill(tv, false);
            return tv;
        }

        private TextView makeMapActionPill(String label, Runnable onClick) {
            TextView tv = makeText(12f, TEXT_PRIMARY);
            tv.setText(label);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setPadding(14, 8, 14, 8);
            tv.setOnClickListener(v -> onClick.run());
            styleTabPill(tv, false);
            return tv;
        }

        private void styleTabPill(TextView tv, boolean active) {
            styleBox(tv, active ? 0xFF163547 : BG_CARD_ALT, active ? CYAN : CYAN_DIM, 6f);
            tv.setTextColor(active ? CYAN : TEXT_PRIMARY);
        }

        private Button makeBtn(String label, Runnable onClick) {
            Button b = new Button(getContext());
            b.setText(label);
            b.setAllCaps(false);
            b.setTextSize(12f);
            b.setGravity(Gravity.CENTER);
            b.setMinimumHeight(0);
            b.setMinHeight(0);
            b.setPadding(12, 8, 12, 8);
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setOnClickListener(v -> onClick.run());
            styleBtn(b, false);
            return b;
        }

        private void styleBtn(TextView b, boolean active) {
            styleBox(b, active ? 0xFF163547 : BG_CARD_ALT, active ? GOLD : CYAN_DIM, 5f);
            b.setTextColor(active ? GOLD : TEXT_PRIMARY);
        }

        private static void styleBox(View v, int fill, int stroke, float radius) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(fill);
            bg.setCornerRadius(radius);
            bg.setStroke(2, stroke);
            v.setBackground(bg);
        }

        private static void setTextIfChanged(TextView tv, String text) {
            if (tv != null && !TextUtils.equals(tv.getText(), text)) tv.setText(text);
        }

        private static FrameLayout.LayoutParams matchParent() {
            return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        private static LinearLayout.LayoutParams lpMargin(int l, int t, int r, int b) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(l, t, r, b);
            return lp;
        }

        private static void addWeighted(LinearLayout row, View... children) {
            for (int i = 0; i < children.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) lp.setMarginStart(6);
                row.addView(children[i], lp);
            }
        }
    }
}
