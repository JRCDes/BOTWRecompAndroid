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
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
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
 * Sheikah Slate companion on a second screen (AYN Thor bottom 1240x1080 display), laid out like a console companion:
 * Home (round minimap + equipped gear), Map, Inventory and Status pages with a command bar along the bottom.
 * Drawn in software (the app is not hardware-accelerated): the hardware renderer corrupted this screen's images
 * (a grid of white dashes over icons and the map). Bitmaps a frame may still draw are never recycled.
 * FLAG_NOT_FOCUSABLE keeps controller focus on the game's display.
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
    private static final int QA_NO_DURABILITY = 9;
    private static final int QA_GYRO_FINE = 10;

    private static final int USE_SELECT_RUNE = 1;
    private static final int USE_ACTIVATE_RUNE = 2;
    private static final int USE_ACTIVE_RUNE_L = 3;
    private static final int USE_EQUIP_SLOT = 4;
    private static final int USE_EQUIP_DIRECT = 5;  // the game's own equip, no wheel (experimental)

    private static native String nativeCompanionState();
    private static native void nativeQuickAction(int action, int value);
    private static native int[] nativeMapTile(int col, int row, int maxDim);
    private static native int[] nativeMapTileReveal(int col, int row, int maxDim, int reveal);
    private static native boolean nativeMapHasRevealArt();
    private static native int[] nativeMapTowerRegions(int dim);
    private static native int[] nativeItemIcon(String actor);
    private static native String nativeInventoryState();
    private static native int nativeUseItem(int action, int param);
    private static native String[] nativeAmiiboNames();
    private static native int nativeAmiiboState();
    private static native void nativeAmiiboTouch(int index);  // -1 lifts the figure
    private static native float[] nativeMapMarkers();       // [x, z, kind, state] per place marker
    private static native String[] nativeMapMarkerNames();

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
    /**
     * Sheikah map over MainField [-5000, 5000]. Prefers the game's own fog art (MapTex1_*_<bits> variants picked
     * from the revealed-tower mask); without those variants it veils unrevealed tower regions itself.
     * In circular mode it is the Home page's round minimap: fixed zoom, always following Link, tap to open.
     */
    private static final class SheikahMapView extends View {
        private static final float WORLD_HALF = 5000f;
        private static final int GRID_N = 10;
        private static final int REGION_DIM = 128;
        private static final int OVERVIEW_PX = 128;
        private static final int TRAIL_CAP = 180;

        static final class Landmark {
            final String name;
            final float x, z;
            final int kind; // 0 town/area, 1 tower, 2 castle

            Landmark(String name, float x, float z, int kind) {
                this.name = name;
                this.x = x;
                this.z = z;
                this.kind = kind;
            }
        }

        static final Landmark[] LANDMARKS = {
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

        static String nearestLandmark(float x, float z) {
            Landmark best = null;
            float bestD = Float.MAX_VALUE;
            for (Landmark lm : LANDMARKS) {
                float dx = lm.x - x, dz = lm.z - z;
                float d = dx * dx + dz * dz;
                if (d < bestD) {
                    bestD = d;
                    best = lm;
                }
            }
            return best != null ? best.name : "";
        }

        private final boolean circular;
        private final float density;
        private final Paint bgPaint = new Paint();
        private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint fogPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint gridPaint = new Paint();
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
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
        private final Path clipPath = new Path();
        private final Rect srcRect = new Rect();
        private final RectF dstRect = new RectF();
        private final RectF coneRect = new RectF();

        private final float[] trailX = new float[TRAIL_CAP];
        private final float[] trailZ = new float[TRAIL_CAP];
        private int trailHead, trailCount;

        private float camX = -950f, camZ = 1950f, zoom;
        private boolean followPlayer = true;
        private boolean inGame, worldReady;
        private String mapName = "";
        private float playerX, playerZ, headingDeg;
        private boolean hasHeading;
        // What is drawn: eases toward the latest sample every frame, so the map glides instead of stepping 4x a second.
        private float dispX, dispZ, dispH;
        private boolean dispInit;
        private long lastFrameNs;
        private int litMask = -1;
        private int fogBuiltForMask = -2;
        private volatile int[] regionGrid;
        private Bitmap fogBitmap;

        // Tiles: one generation per reveal mask. Old bitmaps are dropped, never recycled, so a frame that is still
        // drawing one never sees a freed bitmap (that showed up as flashing white squares).
        private final ExecutorService tileExec = Executors.newSingleThreadExecutor();
        private final Handler mainUi = new Handler(Looper.getMainLooper());
        private volatile Bitmap[][] overviewTiles = new Bitmap[GRID_N][GRID_N];
        private final LruCache<Integer, Bitmap> hiTiles = new LruCache<>(24);
        private final Set<Integer> freshHi = Collections.synchronizedSet(new HashSet<>());
        private boolean staleHi;
        private final Set<Integer> pendingTiles = Collections.synchronizedSet(new HashSet<>());
        private volatile boolean revealArt;
        private volatile boolean assetsProbed;
        private volatile boolean variantMiss;   // a fog variant the romfs lacked: that tile fell back to plain art
        private volatile boolean probing;
        private long lastProbeMs;
        private int[][] marks = new int[0][];   // {kind, x, z}: pins 37-41, stamps 27-35
        private volatile int tileMask = -1;  // reveal mask the current tiles were decoded for
        private volatile int tileGen;
        private volatile boolean destroyed;

        private final ScaleGestureDetector scaleDetector;
        private float lastTouchX, lastTouchY, downX, downY;
        private boolean dragging, moved;
        private Runnable onModeChanged, onTap;

        SheikahMapView(Context ctx, boolean circular) {
            super(ctx);
            this.circular = circular;
            this.density = ctx.getResources().getDisplayMetrics().density;
            this.zoom = circular ? 7.0f : 1.6f;
            bgPaint.setColor(0xFF0B1016);
            gridPaint.setColor(0x14E9D9A6);
            gridPaint.setStrokeWidth(1f);

            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0x55E9D9A6);

            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(3f * density);
            ringPaint.setColor(0xFF8C8670);

            towerGlowPaint.setStyle(Paint.Style.STROKE);
            towerGlowPaint.setStrokeWidth(2.5f);
            towerGlowPaint.setColor(0xCC36CEFF);

            towerPaint.setStyle(Paint.Style.FILL);
            towerPaint.setColor(CYAN);

            towerLockedPaint.setStyle(Paint.Style.STROKE);
            towerLockedPaint.setStrokeWidth(2.5f);
            towerLockedPaint.setColor(0xCCE07A3C);

            townPaint.setStyle(Paint.Style.STROKE);
            townPaint.setStrokeWidth(2f);
            townPaint.setColor(GOLD);

            castlePaint.setStyle(Paint.Style.STROKE);
            castlePaint.setStrokeWidth(2.5f);
            castlePaint.setColor(RED);

            float labelPx = 15f * density;
            labelShadowPaint.setColor(0xE6000000);
            labelShadowPaint.setTextSize(labelPx);
            labelShadowPaint.setTextAlign(Paint.Align.CENTER);
            labelShadowPaint.setTypeface(Typeface.DEFAULT_BOLD);
            labelShadowPaint.setStyle(Paint.Style.STROKE);
            labelShadowPaint.setStrokeWidth(3f);

            labelPaint.setColor(0xFFF6F1DE);
            labelPaint.setTextSize(labelPx);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setTypeface(Typeface.DEFAULT_BOLD);

            trailPaint.setStyle(Paint.Style.STROKE);
            trailPaint.setStrokeWidth(3f);
            trailPaint.setColor(0x9936CEFF);
            trailPaint.setStrokeCap(Paint.Cap.ROUND);
            trailPaint.setStrokeJoin(Paint.Join.ROUND);

            conePaint.setStyle(Paint.Style.FILL);
            conePaint.setColor(circular ? 0x55FFF6D5 : 0x3436CEFF);

            playerGlowPaint.setStyle(Paint.Style.FILL);
            playerGlowPaint.setColor(0x3436CEFF);

            playerOutlinePaint.setStyle(Paint.Style.STROKE);
            playerOutlinePaint.setStrokeWidth(3.5f);
            playerOutlinePaint.setStrokeJoin(Paint.Join.ROUND);
            playerOutlinePaint.setColor(0xFF071019);

            playerPaint.setStyle(Paint.Style.FILL);
            playerPaint.setColor(0xFFFFE14D);

            statusPaint.setColor(TEXT_MUTED);
            statusPaint.setTextSize(16f * density);
            statusPaint.setTextAlign(Paint.Align.CENTER);
            statusPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC));

            scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    if (!SheikahMapView.this.circular) setZoom(zoom * detector.getScaleFactor());
                    return true;
                }
            });
            startAssetDecode();
        }

        void destroy() {
            destroyed = true;
            tileExec.shutdownNow();
            hiTiles.evictAll();
        }

        /** Game files that weren't readable when this view was made (before boot): try the fog art again. */
        void reprobeIfNeeded() {
            long now = android.os.SystemClock.uptimeMillis();
            if (destroyed || probing || now - lastProbeMs < 10000) return;
            if (revealArt && regionGrid != null) return;
            lastProbeMs = now;
            boolean hadArt = revealArt;
            try {
                tileExec.execute(() -> {
                    probing = true;
                    try {
                        boolean art = nativeMapHasRevealArt();
                        if (art && !hadArt) {
                            revealArt = true;
                            mainUi.post(() -> {
                                tileMask = -2;  // force a new generation for the current mask
                                onRevealMaskChanged(litMask);
                            });
                        }
                        if (regionGrid == null) {
                            int[] reg = nativeMapTowerRegions(REGION_DIM);
                            if (reg != null && reg.length == REGION_DIM * REGION_DIM) {
                                mainUi.post(() -> {
                                    regionGrid = reg;
                                    fogBuiltForMask = -2;
                                    rebuildFogBitmap();
                                    invalidate();
                                });
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        probing = false;
                    }
                });
            } catch (Throwable ignored) { }
        }

        void setMarks(JSONArray arr) {
            int n = arr != null ? arr.length() : 0;
            int[][] next = new int[n][];
            int k = 0;
            for (int i = 0; i < n; i++) {
                JSONArray m = arr.optJSONArray(i);
                if (m == null || m.length() < 3) continue;
                next[k++] = new int[]{m.optInt(0), m.optInt(1), m.optInt(2)};
            }
            if (k != n) next = java.util.Arrays.copyOf(next, k);
            if (!java.util.Arrays.deepEquals(next, marks)) {
                marks = next;
                invalidate();
            }
        }

        private void startAssetDecode() {
            tileExec.execute(() -> {
                if (destroyed) return;
                try {
                    revealArt = nativeMapHasRevealArt();
                } catch (Throwable t) {
                    revealArt = false;
                }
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
                assetsProbed = true;
                decodeOverview(tileGen, tileMask);
            });
        }

        private int[] decodeTile(int col, int row, int px, int mask) {
            int[] raw = null;
            try {
                if (revealArt && mask >= 0) {
                    raw = nativeMapTileReveal(col, row, px, mask);
                    if (raw == null) variantMiss = true;
                }
                if (raw == null) raw = nativeMapTile(col, row, px);
            } catch (Throwable t) {
                raw = null;
            }
            if (raw == null || raw.length < 3) return null;
            int tw = raw[0], th = raw[1];
            if (tw <= 0 || th <= 0 || raw.length < 2 + tw * th) return null;
            return raw;
        }

        /** Runs on tileExec. Decodes every overview tile for one reveal mask into a fresh array. */
        private void decodeOverview(int gen, int mask) {
            final Bitmap[][] fresh = new Bitmap[GRID_N][GRID_N];
            for (int r = 0; r < GRID_N && !destroyed; r++) {
                for (int c = 0; c < GRID_N && !destroyed; c++) {
                    if (gen != tileGen) return;
                    int[] raw = decodeTile(c, r, OVERVIEW_PX, mask);
                    if (raw == null) continue;
                    fresh[c][r] = Bitmap.createBitmap(raw, 2, raw[0], raw[0], raw[1], Bitmap.Config.ARGB_8888);
                    if ((c + r * GRID_N) % 10 == 9) publishOverview(gen, fresh);
                }
            }
            publishOverview(gen, fresh);
        }

        private void publishOverview(int gen, Bitmap[][] fresh) {
            final Bitmap[][] copy = new Bitmap[GRID_N][];
            for (int c = 0; c < GRID_N; c++) copy[c] = fresh[c].clone();
            mainUi.post(() -> {
                if (destroyed || gen != tileGen) return;
                // While a new generation decodes, keep showing the old tile instead of a blank square.
                Bitmap[][] old = overviewTiles;
                for (int c = 0; c < GRID_N; c++)
                    for (int r = 0; r < GRID_N; r++)
                        if (copy[c][r] == null && old != null) copy[c][r] = old[c][r];
                overviewTiles = copy;
                invalidate();
            });
        }

        /** Main thread: the revealed-tower mask changed, so decode a new tile generation in the background. */
        private void onRevealMaskChanged(int mask) {
            if (!revealArt && assetsProbed) return;  // plain tiles + overlay: nothing to re-decode
            if (mask == tileMask) return;
            tileMask = mask;
            final int gen = ++tileGen;
            staleHi = true;
            pendingTiles.clear();
            if (destroyed) return;
            try {
                tileExec.execute(() -> decodeOverview(gen, mask));
            } catch (Throwable ignored) { }
        }

        private void requestHiTile(int col, int row) {
            if (destroyed) return;
            final int gen = tileGen, mask = tileMask;
            final int key = (col << 8) | row;
            final int pendKey = (gen << 16) | key;
            if (staleHi) {
                freshHi.clear();
                staleHi = false;
            }
            if ((hiTiles.get(key) != null && freshHi.contains(key)) || !pendingTiles.add(pendKey)) return;
            try {
                tileExec.execute(() -> {
                    try {
                        if (destroyed || gen != tileGen) return;
                        int[] raw = decodeTile(col, row, 512, mask);
                        if (raw == null) return;
                        final Bitmap bmp = Bitmap.createBitmap(raw, 2, raw[0], raw[0], raw[1], Bitmap.Config.ARGB_8888);
                        mainUi.post(() -> {
                            if (destroyed || gen != tileGen) return;
                            hiTiles.put(key, bmp);
                            freshHi.add(key);
                            invalidate();
                        });
                    } catch (Throwable ignored) {
                    } finally {
                        pendingTiles.remove(pendKey);
                    }
                });
            } catch (Throwable ignored) {
                pendingTiles.remove(pendKey);
            }
        }

        void setOnModeChanged(Runnable r) {
            onModeChanged = r;
        }

        void setOnTap(Runnable r) {
            onTap = r;
        }

        boolean isFollowPlayer() {
            return followPlayer;
        }

        void recenter() {
            followPlayer = true;
            if (worldReady) {
                camX = dispInit ? dispX : playerX;
                camZ = dispInit ? dispZ : playerZ;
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

        int litTowerCount() {
            return litMask >= 0 ? Integer.bitCount(litMask & 0x7FFF) : -1;
        }

        void updateTelemetry(boolean inGame, boolean worldReady, String map,
                             double x, double z, double hdg, boolean hasH, int lit) {
            float fx = (float) x, fz = (float) z;
            float fh = hasH ? (float) hdg : this.headingDeg;
            boolean effHasH = this.hasHeading || hasH;
            int nextLit = (inGame && worldReady && lit >= 0) ? (lit & 0x7FFF) : this.litMask;  // keep the last known mask through loads
            boolean litChanged = this.litMask != nextLit;
            boolean dirty = this.inGame != inGame || this.worldReady != worldReady || litChanged
                    || !TextUtils.equals(this.mapName, map)
                    || Math.abs(this.playerX - fx) > 2.0f || Math.abs(this.playerZ - fz) > 2.0f
                    || (effHasH && Math.abs(this.headingDeg - fh) > 2.5f);

            this.inGame = inGame;
            this.worldReady = worldReady;
            this.litMask = nextLit;
            if (litChanged) {
                rebuildFogBitmap();
                onRevealMaskChanged(nextLit);
            }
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
                if (!dispInit) {
                    dispX = this.playerX;
                    dispZ = this.playerZ;
                    dispH = this.headingDeg;
                    dispInit = true;
                }
                if (followPlayer || circular) dirty = true;
            }
            if (dirty && isShown()) invalidate();
        }

        private void pushTrail(float x, float z) {
            trailX[trailHead] = x;
            trailZ[trailHead] = z;
            trailHead = (trailHead + 1) % TRAIL_CAP;
            if (trailCount < TRAIL_CAP) trailCount++;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (circular) {
                int a = ev.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    downX = ev.getX();
                    downY = ev.getY();
                    return true;
                }
                if (a == MotionEvent.ACTION_UP && Math.hypot(ev.getX() - downX, ev.getY() - downY) < 24 * density) {
                    if (onTap != null) onTap.run();
                    return true;
                }
                return true;
            }
            scaleDetector.onTouchEvent(ev);
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchX = ev.getX();
                lastTouchY = ev.getY();
                dragging = true;
                moved = false;
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && dragging && !scaleDetector.isInProgress() && ev.getPointerCount() == 1) {
                float dx = ev.getX() - lastTouchX;
                float dy = ev.getY() - lastTouchY;
                if (Math.abs(dx) > 2f || Math.abs(dy) > 2f) {
                    float scale = pixelsPerMeter();
                    if (scale > 0f) {
                        camX = clamp(camX - dx / scale, -WORLD_HALF, WORLD_HALF);
                        camZ = clamp(camZ - dy / scale, -WORLD_HALF, WORLD_HALF);
                        moved = true;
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
            int mask = litMask;
            if (mask < 0) return true;  // unknown: show everything rather than a dark map
            if (mask == 0x7FFF) return true;
            int rid = regionAtWorld(wx, wz);
            return rid < 0 || (rid < 15 && ((mask & (1 << rid)) != 0));
        }

        private void rebuildFogBitmap() {
            int[] grid = regionGrid;
            int mask = litMask;
            if (grid == null || mask < 0 || mask == 0x7FFF) {
                fogBuiltForMask = mask;
                return;
            }
            if (fogBuiltForMask == mask && fogBitmap != null) return;
            fogBuiltForMask = mask;
            int[] px = new int[REGION_DIM * REGION_DIM];
            for (int z = 0; z < REGION_DIM; z++) {
                int row = z * REGION_DIM;
                for (int x = 0; x < REGION_DIM; x++) {
                    int rid = grid[row + x];
                    boolean lit = rid < 0 || (rid < 15 && ((mask & (1 << rid)) != 0));
                    if (lit) {
                        px[row + x] = 0x00000000;
                        continue;
                    }
                    boolean edge = false;
                    if (x > 0) edge = litAt(grid[row + x - 1], mask);
                    if (!edge && x + 1 < REGION_DIM) edge = litAt(grid[row + x + 1], mask);
                    if (!edge && z > 0) edge = litAt(grid[(z - 1) * REGION_DIM + x], mask);
                    if (!edge && z + 1 < REGION_DIM) edge = litAt(grid[(z + 1) * REGION_DIM + x], mask);
                    px[row + x] = edge ? 0xCC2A4E66 : 0xE0101820;
                }
            }
            // A new bitmap each time (never mutate or recycle one a frame may still be drawing).
            fogBitmap = Bitmap.createBitmap(px, REGION_DIM, REGION_DIM, Bitmap.Config.ARGB_8888);
        }

        private static boolean litAt(int rid, int mask) {
            return rid >= 0 && rid < 15 && ((mask & (1 << rid)) != 0);
        }

        private static float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        private float pixelsPerMeter() {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return 0f;
            return Math.min(w / (WORLD_HALF * 2f), h / (WORLD_HALF * 2f)) * zoom;
        }

        /** Eases the drawn position/heading toward the latest sample; true while still moving. */
        private boolean stepEasing() {
            long now = System.nanoTime();
            float dt = lastFrameNs == 0 ? 0.016f : Math.min(0.1f, (now - lastFrameNs) / 1e9f);
            lastFrameNs = now;
            if (!dispInit) {
                dispX = playerX;
                dispZ = playerZ;
                dispH = headingDeg;
                dispInit = true;
            }
            float dx = playerX - dispX, dz = playerZ - dispZ;
            float dh = ((headingDeg - dispH) % 360f + 540f) % 360f - 180f;
            if (dx * dx + dz * dz > 300f * 300f) {  // warp, fast travel: jump
                dispX = playerX;
                dispZ = playerZ;
                dispH = headingDeg;
                return false;
            }
            float k = 1f - (float) Math.exp(-dt / 0.11f);
            dispX += dx * k;
            dispZ += dz * k;
            dispH += dh * k;
            boolean moving = Math.abs(dx) > 0.05f || Math.abs(dz) > 0.05f || Math.abs(dh) > 0.2f;
            if (!moving) {
                dispX = playerX;
                dispZ = playerZ;
                dispH = headingDeg;
            }
            return moving;
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            boolean easing = worldReady && stepEasing();
            if (worldReady && (followPlayer || circular)) {
                camX = dispX;
                camZ = dispZ;
            }
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float radius = Math.min(w, h) * 0.5f - ringPaint.getStrokeWidth();

            if (circular) {
                clipPath.reset();
                clipPath.addCircle(cx, cy, radius, Path.Direction.CW);
                c.save();
                c.clipPath(clipPath);
                c.drawCircle(cx, cy, radius, bgPaint);
            } else {
                c.drawRect(0, 0, w, h, bgPaint);
            }

            drawWorld(c, w, h, cx, cy);

            if (circular) {
                c.restore();
                c.drawCircle(cx, cy, radius, ringPaint);
            }
            if (easing && isShown()) {
                if (c.isHardwareAccelerated()) postInvalidateOnAnimation();
                else postInvalidateDelayed(33);  // (software drawing: ~30 fps is smooth and cheap)
            } else {
                lastFrameNs = 0;
            }
        }

        private void drawWorld(Canvas c, float w, float h, float cx, float cy) {
            float scale = pixelsPerMeter();
            float bx0 = cx + (-WORLD_HALF - camX) * scale;
            float bx1 = cx + (WORLD_HALF - camX) * scale;
            float bz0 = cy + (-WORLD_HALF - camZ) * scale;
            float bz1 = cy + (WORLD_HALF - camZ) * scale;

            // 1) Map tiles (the game's fogged / revealed art when available)
            Bitmap[][] tiles = overviewTiles;
            float tileWorld = 1000f;
            int c0 = Math.max(0, (int) Math.floor((-cx / scale + camX + WORLD_HALF) / tileWorld));
            int c1 = Math.min(GRID_N - 1, (int) Math.floor((cx / scale + camX + WORLD_HALF) / tileWorld));
            int r0 = Math.max(0, (int) Math.floor((-cy / scale + camZ + WORLD_HALF) / tileWorld));
            int r1 = Math.min(GRID_N - 1, (int) Math.floor((cy / scale + camZ + WORLD_HALF) / tileWorld));
            boolean wantHi = zoom >= 1.65f;
            for (int r = r0; r <= r1; r++) {
                for (int col = c0; col <= c1; col++) {
                    Bitmap tile = wantHi ? hiTiles.get((col << 8) | r) : null;
                    if (tile == null) {
                        tile = tiles[col][r];
                        if (wantHi) requestHiTile(col, r);
                    }
                    if (tile != null) {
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

            // Our own veil only when the romfs has no fog variants of the map art.
            Bitmap fog = fogBitmap;
            if ((!revealArt || variantMiss) && litMask >= 0 && litMask != 0x7FFF && regionGrid != null && fog != null) {
                srcRect.set(0, 0, REGION_DIM, REGION_DIM);
                dstRect.set(bx0, bz0, bx1, bz1);
                c.drawBitmap(fog, srcRect, dstRect, fogPaint);
            }

            // 2) Grid & map boundary (full map only)
            if (!circular) {
                for (int m = -5000; m <= 5000; m += 1000) {
                    float sx = cx + (m - camX) * scale;
                    if (sx >= 0 && sx <= w) c.drawLine(sx, Math.max(0f, bz0), sx, Math.min(h, bz1), gridPaint);
                    float sz = cy + (m - camZ) * scale;
                    if (sz >= 0 && sz <= h) c.drawLine(Math.max(0f, bx0), sz, Math.min(w, bx1), sz, gridPaint);
                }
                c.drawRect(bx0, bz0, bx1, bz1, borderPaint);
            }

            // 3) Towers and places (labels: towers and the castle claim space first, then towns; a label that
            // would overlap one already placed, or the title band at the top, is moved below its icon or skipped)
            float tr = (circular ? 7f : 6.5f) * density;
            labelBoxes.clear();
            for (int pass = 0; pass < 2; pass++)
            for (Landmark lm : LANDMARKS) {
                if ((pass == 0) != (lm.kind == 1 || lm.kind == 2)) continue;
                float lx = cx + (lm.x - camX) * scale;
                float lz = cy + (lm.z - camZ) * scale;
                if (lx < -120 || lx > w + 120 || lz < -80 || lz > h + 80) continue;
                boolean lit = isRegionLit(lm.x, lm.z);
                if (lm.kind == 1) {
                    if (lit && litMask >= 0) {
                        c.drawCircle(lx, lz, tr * 1.7f, towerGlowPaint);
                        drawDiamond(c, lx, lz, tr, towerPaint);
                    } else {
                        drawDiamond(c, lx, lz, tr, towerLockedPaint);
                    }
                } else if (lm.kind == 2) {
                    c.drawCircle(lx, lz, 8f * density, castlePaint);
                    c.drawCircle(lx, lz, 3f * density, castlePaint);
                } else if (lit && zoom >= 1.15f) {
                    c.drawCircle(lx, lz, 4.5f * density, townPaint);
                }
                if (!circular && ((zoom >= 1.45f && lit) || lm.kind == 1 || lm.kind == 2)) {
                    float tw = labelPaint.measureText(lm.name) * 0.5f + 3f * density;
                    float th = labelPaint.getTextSize();
                    float above = lz - tr - 6f * density, below = lz + tr + th + 4f * density;
                    float top = 40f * density;  // the title pill
                    float ly = Float.NaN;
                    for (float cand : new float[] {above, below}) {
                        tmpBox.set(lx - tw, cand - th, lx + tw, cand + 3f * density);
                        if (tmpBox.top < top && Math.abs(lx - cx) < w * 0.3f) continue;
                        boolean hit = false;
                        for (RectF b : labelBoxes) if (RectF.intersects(b, tmpBox)) { hit = true; break; }
                        if (!hit) { ly = cand; break; }
                    }
                    if (!Float.isNaN(ly)) {
                        labelBoxes.add(new RectF(lx - tw, ly - th, lx + tw, ly + 3f * density));
                        c.drawText(lm.name, lx, ly, labelShadowPaint);
                        c.drawText(lm.name, lx, ly, labelPaint);
                    }
                }
            }

            if (inGame && worldReady) drawPlaces(c, w, h, cx, cy, scale);
            if (inGame && worldReady) drawMarks(c, w, h, cx, cy, scale);

            if (!inGame || !worldReady) {
                c.drawText(inGame ? "Waiting for Hyrule..." : "Start the game to see the map", cx, cy, statusPaint);
                return;
            }

            if (!"MainField".equals(mapName) && !mapName.isEmpty()) {
                c.drawText("Inside — map resumes outdoors", cx, circular ? cy : h - 22f * density, statusPaint);
                return;
            }

            // 4) Trail (full map only)
            if (!circular && trailCount >= 2) {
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

            // 5) Link: arrow + view cone
            float px = cx + (dispX - camX) * scale;
            float pz = cy + (dispZ - camZ) * scale;
            float drawH = dispH;
            float s = density;
            if (!circular) c.drawCircle(px, pz, 16f * s, playerGlowPaint);
            if (hasHeading) {
                float rCone = (circular ? 150f : 44f) * s;
                coneRect.set(px - rCone, pz - rCone, px + rCone, pz + rCone);
                c.drawArc(coneRect, drawH - 90f - 30f, 60f, true, conePaint);
            }
            c.save();
            c.translate(px, pz);
            if (hasHeading) c.rotate(drawH);
            float a = circular ? 1.25f : 1f;
            playerPath.reset();
            playerPath.moveTo(0f, -13f * s * a);
            playerPath.lineTo(9f * s * a, 10f * s * a);
            playerPath.lineTo(0f, 4.5f * s * a);
            playerPath.lineTo(-9f * s * a, 10f * s * a);
            playerPath.close();
            c.drawPath(playerPath, playerOutlinePaint);
            c.drawPath(playerPath, playerPaint);
            c.restore();
        }

        // The game's place markers: [x, z, kind, state] (kind 1 shrine, 2 stable, 3 shop, 4 town, 5 other; state -1
        // unknown, 0 not found yet, 1 found, 2 shrine completed)
        private float[] places;
        private String[] placeNames;
        private boolean showAllPlaces;
        private final Paint placeFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint placeEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path placePath = new Path();

        void setPlaces(float[] data, String[] names) {
            if (java.util.Arrays.equals(data, places) && names == placeNames) return;
            places = data;
            placeNames = names;
            invalidate();
        }

        void setShowAllPlaces(boolean all) {
            if (showAllPlaces == all) return;
            showAllPlaces = all;
            invalidate();
        }

        private void drawPlaces(Canvas c, float w, float h, float cx, float cy, float scale) {
            float[] p = places;
            if (p == null) return;
            boolean field = "MainField".equals(mapName) || mapName.isEmpty();
            if (!field) return;
            float s = density * (circular ? 1.1f : 1f);
            placeEdge.setStyle(Paint.Style.STROKE);
            placeEdge.setStrokeWidth(1.5f * density);
            placeEdge.setColor(0xE6071019);
            placeFill.setStyle(Paint.Style.FILL);
            String[] names = placeNames;
            for (int i = 0; i + 3 < p.length; i += 4) {
                int kind = (int) p[i + 2], st = (int) p[i + 3];
                if (kind == 4) continue;  // towns: the landmark labels already show them
                if (kind == 5 && (circular || zoom < 2.2f)) continue;
                if (st == 0 && !showAllPlaces) continue;
                float px = cx + (p[i] - camX) * scale, pz = cy + (p[i + 1] - camZ) * scale;
                if (px < -20 || px > w + 20 || pz < -20 || pz > h + 20) continue;
                int alpha = st == 0 ? 0x80000000 : 0xFF000000;
                float r;
                switch (kind) {
                    case 1: {  // shrine: orange, blue once completed
                        r = 5f * s;
                        placeFill.setColor(alpha | (st == 2 ? 0x39C6FF : 0xFF8A3D));
                        c.drawRoundRect(px - r, pz - r, px + r, pz + r, r * 0.35f, r * 0.35f, placeFill);
                        c.drawRoundRect(px - r, pz - r, px + r, pz + r, r * 0.35f, r * 0.35f, placeEdge);
                        placeFill.setColor(0xFF101820);
                        c.drawCircle(px, pz, r * 0.38f, placeFill);
                        break;
                    }
                    case 2: {  // stable: a little roofed house
                        r = 5.5f * s;
                        placeFill.setColor(alpha | 0xD9A45B);
                        placePath.reset();
                        placePath.moveTo(px, pz - r);
                        placePath.lineTo(px + r, pz - r * 0.1f);
                        placePath.lineTo(px + r * 0.7f, pz - r * 0.1f);
                        placePath.lineTo(px + r * 0.7f, pz + r * 0.8f);
                        placePath.lineTo(px - r * 0.7f, pz + r * 0.8f);
                        placePath.lineTo(px - r * 0.7f, pz - r * 0.1f);
                        placePath.lineTo(px - r, pz - r * 0.1f);
                        placePath.close();
                        c.drawPath(placePath, placeFill);
                        c.drawPath(placePath, placeEdge);
                        break;
                    }
                    case 3:  // shop / inn: a gold coin
                        r = 4.2f * s;
                        placeFill.setColor(alpha | 0xF5C542);
                        c.drawCircle(px, pz, r, placeFill);
                        c.drawCircle(px, pz, r, placeEdge);
                        break;
                    default:
                        r = 2.5f * s;
                        placeFill.setColor(alpha | 0xB8C8D8);
                        c.drawCircle(px, pz, r, placeFill);
                        break;
                }
                // Names on the full map only, once zoomed in, and only where they don't collide
                if (!circular && names != null && i / 4 < names.length && st != 0
                        && ((kind == 1 && zoom >= 3.0f) || ((kind == 2 || kind == 3) && zoom >= 2.0f))) {
                    String nm = names[i / 4];
                    if (nm != null && !nm.isEmpty()) {
                        float tw = labelPaint.measureText(nm) * 0.5f + 3f * density, th = labelPaint.getTextSize();
                        float ly = pz - r - 4f * density;
                        tmpBox.set(px - tw, ly - th, px + tw, ly + 3f * density);
                        boolean hit = false;
                        for (RectF b : labelBoxes) if (RectF.intersects(b, tmpBox)) { hit = true; break; }
                        if (!hit) {
                            labelBoxes.add(new RectF(tmpBox));
                            c.drawText(nm, px, ly, labelShadowPaint);
                            c.drawText(nm, px, ly, labelPaint);
                        }
                    }
                }
            }
        }

        private final java.util.ArrayList<RectF> labelBoxes = new java.util.ArrayList<>();
        private final RectF tmpBox = new RectF();
        private final Paint markFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint markEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path markPath = new Path();
        private static final int[] PIN_COLORS = {0xFFE5484D, 0xFFF5C542, 0xFF3E8BFF, 0xFF46C46A, 0xFFB36BFF};
        private static final int[] STAMP_COLORS = {0xFFFFD24A, 0xFFFF6B8A, 0xFFE8E8E8, 0xFFD9A45B, 0xFF5FD7FF,
                0xFF7BD66B, 0xFFB79CFF, 0xFFFF9A4A, 0xFF9FB4C8};

        /** The player's pins (teardrops) and stamps (round badges with a simple mark of our own per kind). */
        private void drawMarks(Canvas c, float w, float h, float cx, float cy, float scale) {
            int[][] ms = marks;
            if (ms.length == 0) return;
            boolean field = "MainField".equals(mapName) || mapName.isEmpty();
            if (!field) return;
            float s = density * (circular ? 1.1f : 1f);
            markEdge.setStyle(Paint.Style.STROKE);
            markEdge.setStrokeWidth(2f * density);
            markEdge.setColor(0xE6071019);
            markFill.setStyle(Paint.Style.FILL);
            float rim = Math.min(w, h) * 0.5f - 26f * density;  // room for the pin head inside the circle
            for (int[] m : ms) {
                float mx = cx + (m[1] - camX) * scale;
                float mz = cy + (m[2] - camZ) * scale;
                int kind = m[0];
                if (circular) {
                    float dx = mx - cx, dz = mz - cy, d = (float) Math.hypot(dx, dz);
                    if (d > rim) {
                        if (kind < 37 || kind > 41) continue;  // stamps only when in view; pins clamp to the rim
                        mx = cx + dx / d * rim;
                        mz = cy + dz / d * rim;
                    }
                } else if (mx < -30 || mx > w + 30 || mz < -40 || mz > h + 30) continue;
                if (kind >= 37 && kind <= 41) {
                    markFill.setColor(PIN_COLORS[kind - 37]);
                    markPath.reset();
                    float r = 7f * s;
                    markPath.addCircle(mx, mz - 2.2f * r, r, Path.Direction.CW);
                    markPath.moveTo(mx - r * 0.75f, mz - 1.7f * r);
                    markPath.lineTo(mx, mz);
                    markPath.lineTo(mx + r * 0.75f, mz - 1.7f * r);
                    markPath.close();
                    c.drawPath(markPath, markEdge);
                    c.drawPath(markPath, markFill);
                    markFill.setColor(0xFF071019);
                    c.drawCircle(mx, mz - 2.2f * r, r * 0.35f, markFill);
                } else if (kind >= 27 && kind <= 35) {
                    int k = kind - 27;
                    float r = 8f * s;
                    markFill.setColor(0xE6101820);
                    c.drawCircle(mx, mz, r, markFill);
                    markEdge.setColor(STAMP_COLORS[k]);
                    c.drawCircle(mx, mz, r, markEdge);
                    markFill.setColor(STAMP_COLORS[k]);
                    drawStampMark(c, k, mx, mz, r * 0.55f);
                    markEdge.setColor(0xE6071019);
                }
            }
        }

        private void drawStampMark(Canvas c, int k, float x, float y, float r) {
            markPath.reset();
            switch (k % 5) {
                case 0: {  // five-point star
                    for (int i = 0; i < 10; i++) {
                        double a = -Math.PI / 2 + i * Math.PI / 5;
                        float rr = (i % 2 == 0) ? r : r * 0.45f;
                        float px = x + (float) Math.cos(a) * rr, py = y + (float) Math.sin(a) * rr;
                        if (i == 0) markPath.moveTo(px, py); else markPath.lineTo(px, py);
                    }
                    markPath.close();
                    break;
                }
                case 1:  // diamond
                    markPath.moveTo(x, y - r);
                    markPath.lineTo(x + r, y);
                    markPath.lineTo(x, y + r);
                    markPath.lineTo(x - r, y);
                    markPath.close();
                    break;
                case 2:  // triangle
                    markPath.moveTo(x, y - r);
                    markPath.lineTo(x + r, y + r * 0.8f);
                    markPath.lineTo(x - r, y + r * 0.8f);
                    markPath.close();
                    break;
                case 3:  // square
                    markPath.addRect(x - r * 0.8f, y - r * 0.8f, x + r * 0.8f, y + r * 0.8f, Path.Direction.CW);
                    break;
                default:  // dot
                    markPath.addCircle(x, y, r * 0.7f, Path.Direction.CW);
                    break;
            }
            c.drawPath(markPath, markFill);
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
        int max = -1;  // durability when new (pouch units), -1 unknown
        final boolean equipped;
        final String actor, name;

        InvItem(int slot, int type, int use, int value, boolean equipped, String actor, String name) {
            this.slot = slot;
            this.type = type;
            this.use = use;
            this.value = value;
            this.equipped = equipped;
            this.actor = actor;
            String n = cleanText(name);
            this.name = !n.isEmpty() ? n : prettyActor(actor);
        }
    }

    /** Drops anything a phone font draws as an empty box (controls, private-use glyphs, U+FFFD, lone surrogates). */
    static String cleanText(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder b = new StringBuilder(s.length());
        boolean lastSpace = true;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int t = Character.getType(cp);
            if (t == Character.CONTROL || t == Character.PRIVATE_USE || t == Character.SURROGATE
                    || t == Character.UNASSIGNED || t == Character.FORMAT || cp == 0xFFFD) {
                if (cp == '\n' || cp == '\t') cp = ' ';
                else continue;
            }
            if (Character.isWhitespace(cp) || cp == 0x00A0 || cp == 0x3000) {
                if (lastSpace) continue;
                b.append(' ');
                lastSpace = true;
            } else {
                b.appendCodePoint(cp);
                lastSpace = false;
            }
        }
        int n = b.length();
        while (n > 0 && b.charAt(n - 1) == ' ') n--;
        b.setLength(n);
        return b.toString();
    }

    /** Last-resort label when the game's own name is missing: "Weapon_Sword_001" -> "Sword 001". */
    static String prettyActor(String actor) {
        if (actor == null || actor.isEmpty()) return "";
        String a = actor;
        String[] drop = {"Weapon_", "Armor_", "Item_", "Obj_", "Animal_", "Get_"};
        for (String d : drop) {
            if (a.startsWith(d) && a.length() > d.length()) {
                a = a.substring(d.length());
                break;
            }
        }
        return a.replace('_', ' ').trim();
    }

    /**
     * Second-screen Sheikah Slate laid out like a console companion: a Home page (round minimap, equipped gear, place,
     * rune), a full Map, Inventory with a detail pane and Status, each with a big command bar along the bottom and a
     * slim performance line under it.
     */
    private static final class SlatePresentation extends Presentation {
        private static final String PREFS = "botwrecomp_thor_slate_v3";
        private static final String KEY_PAGE = "active_page";
        private static final String[] INV_CATS = {"Weapons", "Bows", "Shields", "Armor", "Materials", "Food", "Key Items"};
        private static final int PAGE_HOME = 0, PAGE_MAP = 1, PAGE_INV = 2, PAGE_STATUS = 3, PAGE_HUD = 4, PAGE_AMIIBO = 5;

        // Eden-style panel palette: near-black panels, warm cream italic type, blue selection bars.
        private static final int P_BG = 0xFF0B0E12;
        private static final int P_PANEL = 0xFF12171D;
        private static final int P_PANEL_HI = 0xFF1B232C;
        private static final int P_STROKE = 0xFF2C3540;
        private static final int P_CREAM = 0xFFF2E6BF;
        private static final int P_BLUE = 0xFF2F8FFF;
        private static final int P_BAR = 0xFF080A0D;

        private final Handler ui = new Handler(Looper.getMainLooper());
        private final ExecutorService stateExec = Executors.newSingleThreadExecutor();
        private final ExecutorService invStateExec = Executors.newSingleThreadExecutor();
        private final ExecutorService invIconExec = Executors.newFixedThreadPool(2);
        private final LruCache<String, Bitmap> invIconCache = new LruCache<>(160);
        private final Set<String> invIconPending = Collections.synchronizedSet(new HashSet<>());
        private final Set<String> invIconFailed = Collections.synchronizedSet(new HashSet<>());
        private final SharedPreferences prefs;
        private final Runnable onDisableDual;
        private final Typeface faceItalic = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC);
        private float density = 2f;

        private int activePage;
        private boolean presStopped;
        private volatile boolean stateInFlight;

        private LinearLayout rootLayout, cmdBar;
        private FrameLayout pageHost;
        private TextView perfLine;

        // Home
        private LinearLayout pageHome;
        private SheikahMapView miniMap;
        private GearTile tileShield, tileBow, tileArrows, tileWeapon;
        private TextView homePlace, homeSub, homeRune, homeTowers;
        private RuneSymbol homeRuneSym, hudRuneSym;

        // HUD page: everything the in-game HUD shows, on this screen
        private LinearLayout pageHud;
        private LinearLayout pageAmiibo;
        private TextView amiiboHint;
        private int amiiboState = -1;
        private final java.util.ArrayList<TextView> amiiboButtons = new java.util.ArrayList<>();
        private HeartsView hudHearts;
        private SheikahMapView hudMap;
        private GearTile hudWeapon, hudBow, hudShield, hudArrows;
        private TextView hudPlace, hudInfo, hudEnv;
        private StaminaRing hudStamina;
        private SoundMeter hudSound;

        // Map
        private FrameLayout pageMap;
        private SheikahMapView mapView;
        private TextView mapTitle;
        private TextView mapBtnFollow;

        // Inventory
        private LinearLayout pageInv, invRuneStrip, invGridHost;
        private ScrollView invScroll;
        private final TextView[] invCatBtns = new TextView[INV_CATS.length];
        private TextView invCatTitle, invStatusText, invDetailName, invDetailMeta, invDetailNote;
        private ImageView invDetailIcon;
        private DurabilityBar invDetailBar;
        private TextView invActionBtn;
        private int activeInvCat = 0;
        private int invActiveRune = -1;
        private int invRunesOwned = 0xFF;
        private final List<InvItem> invItems = new ArrayList<>();
        private String lastInvJson = "";
        private String lastGridSig = "";
        private volatile boolean invInFlight;
        private int selectedInvSlot = -1;
        private String selectedInvActor = "";
        private InvItem currentDetailItem;
        private String invActionNote = "";
        private long invActionNoteUntilMs;
        private int invPollTick;

        // Status
        private ScrollView pageStatus;
        private CompassView compass;
        private TextView statusWorldText, statusGearText, statusRuneText, statusPerfText, statusDriverText, statusDiagText;
        private TextView sBtn30, sBtn40, sBtn60, sBtnHud, sBtnShadows, sBtnThermal, sBtnDurability, sBtnDirectEquip;
        private boolean curNoDurability;
        private int curGyroFine = 1;
        private TextView sBtnGyroFine;
        private TextView cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve;
        private boolean curShowFps = true, curShadows = true, curThermalCap = true;
        private int curCamCurve;

        SlatePresentation(Context outerContext, Display display, Runnable onDisableDual) {
            super(outerContext, display);
            this.onDisableDual = onDisableDual;
            this.prefs = outerContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            this.activePage = Math.max(0, Math.min(5, prefs.getInt(KEY_PAGE, PAGE_HOME)));
        }

        private int dp(float v) {
            return Math.round(v * density);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            density = getContext().getResources().getDisplayMetrics().density;
            Window w = getWindow();
            if (w != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }

            rootLayout = new LinearLayout(getContext());
            rootLayout.setOrientation(LinearLayout.VERTICAL);
            rootLayout.setBackgroundColor(P_BG);
            rootLayout.setPadding(dp(8), dp(8), dp(8), dp(2));

            pageHost = new FrameLayout(getContext());
            pageHome = buildHomePage();
            pageMap = buildMapPage();
            pageInv = buildInventoryPage();
            pageStatus = buildStatusPage();
            pageHost.addView(pageHome, matchParent());
            pageHost.addView(pageMap, matchParent());
            pageHost.addView(pageInv, matchParent());
            pageHost.addView(pageStatus, matchParent());
            pageHud = buildHudPage();
            pageHost.addView(pageHud, matchParent());
            pageAmiibo = buildAmiiboPage();
            pageHost.addView(pageAmiibo, matchParent());
            rootLayout.addView(pageHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            cmdBar = new LinearLayout(getContext());
            cmdBar.setOrientation(LinearLayout.HORIZONTAL);
            cmdBar.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
            barLp.topMargin = dp(8);
            rootLayout.addView(cmdBar, barLp);

            perfLine = makeText(11f, TEXT_MUTED);
            perfLine.setGravity(Gravity.CENTER);
            perfLine.setSingleLine(true);
            perfLine.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams perfLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            perfLp.topMargin = dp(3);
            rootLayout.addView(perfLine, perfLp);

            setContentView(rootLayout);
            showPage(activePage);
            updateDirectEquipToggle();
            refresh();
        }

        @Override
        protected void onStop() {
            presStopped = true;
            ui.removeCallbacksAndMessages(null);
            if (mapView != null) mapView.destroy();
            if (miniMap != null) miniMap.destroy();
            if (hudMap != null) hudMap.destroy();
            stateExec.shutdownNow();
            invStateExec.shutdownNow();
            invIconExec.shutdownNow();
            super.onStop();
        }

        // ------------------------------------------------------------------ pages

        private LinearLayout buildHomePage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.HORIZONTAL);

            // Left column: shield, place panel, rune
            LinearLayout left = new LinearLayout(getContext());
            left.setOrientation(LinearLayout.VERTICAL);
            tileShield = new GearTile("Shield", () -> openInventory(2));
            left.addView(tileShield.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f));

            LinearLayout placeBox = new LinearLayout(getContext());
            placeBox.setOrientation(LinearLayout.VERTICAL);
            placeBox.setGravity(Gravity.CENTER);
            placeBox.setPadding(dp(10), dp(8), dp(8), dp(8));
            placeBox.setBackground(blueEdgePanel(true));
            homePlace = makeText(20f, P_CREAM);
            homePlace.setTypeface(faceItalic);
            homePlace.setGravity(Gravity.CENTER);
            homePlace.setMaxLines(3);
            homePlace.setEllipsize(TextUtils.TruncateAt.END);
            homeSub = makeText(14f, TEXT_MUTED);
            homeSub.setTypeface(faceItalic);
            homeSub.setGravity(Gravity.CENTER);
            homeSub.setMaxLines(2);
            homeSub.setEllipsize(TextUtils.TruncateAt.END);
            homeTowers = makeText(14f, CYAN);
            homeTowers.setTypeface(faceItalic);
            homeTowers.setGravity(Gravity.CENTER);
            homeTowers.setSingleLine(true);
            placeBox.addView(homePlace, fillWidth());
            placeBox.addView(homeSub, fillWidthMargin(0, dp(6), 0, 0));
            placeBox.addView(homeTowers, fillWidthMargin(0, dp(8), 0, 0));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f);
            plp.setMargins(0, dp(8), 0, dp(8));
            left.addView(placeBox, plp);

            homeRuneSym = new RuneSymbol(() -> openInventory(6));
            homeRune = homeRuneSym.fallback;
            left.addView(homeRuneSym.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.9f));

            // Center: round minimap
            FrameLayout center = new FrameLayout(getContext());
            miniMap = new SheikahMapView(getContext(), true);
            miniMap.setOnTap(() -> showPage(PAGE_MAP));
            center.addView(miniMap, matchParent());

            // Right column: bow, arrows, weapon
            LinearLayout right = new LinearLayout(getContext());
            right.setOrientation(LinearLayout.VERTICAL);
            tileBow = new GearTile("Bow", () -> openInventory(1));
            tileArrows = new GearTile("Arrows", () -> openInventory(1));
            tileWeapon = new GearTile("Weapon", () -> openInventory(0));
            right.addView(tileBow.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            alp.setMargins(0, dp(8), 0, dp(8));
            right.addView(tileArrows.root, alp);
            right.addView(tileWeapon.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            page.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.85f));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.2f);
            clp.setMargins(dp(8), 0, dp(8), 0);
            page.addView(center, clp);
            page.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.85f));
            return page;
        }

        /** amiibo: the same virtual reader as the overlay menu. Tap a figure while the game looks for one. */
        private LinearLayout buildAmiiboPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);
            amiiboHint = makeText(16f, P_CREAM);
            amiiboHint.setTypeface(faceItalic);
            amiiboHint.setGravity(Gravity.CENTER);
            amiiboHint.setMaxLines(2);
            page.addView(amiiboHint, fillWidthMargin(0, dp(2), 0, dp(8)));
            android.widget.ScrollView scroll = new android.widget.ScrollView(getContext());
            LinearLayout list = new LinearLayout(getContext());
            list.setOrientation(LinearLayout.VERTICAL);
            String[] names = null;
            try { names = nativeAmiiboNames(); } catch (Throwable ignored) { }
            if (names != null) {
                for (int i = 0; i < names.length; i += 2) {
                    LinearLayout row = new LinearLayout(getContext());
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    for (int j = i; j < Math.min(i + 2, names.length); j++) {
                        final int idx = j;
                        TextView b = makeToggle(names[j], () -> {
                            try { nativeAmiiboTouch(idx); } catch (Throwable ignored) { }
                            updateAmiibo(true);
                        });
                        amiiboButtons.add(b);
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        if (j > i) lp.setMarginStart(dp(6));
                        row.addView(b, lp);
                    }
                    if (row.getChildCount() == 1) row.addView(new View(getContext()), new LinearLayout.LayoutParams(0, 1, 1f));
                    list.addView(row, fillWidthMargin(0, 0, 0, dp(6)));
                }
            }
            scroll.addView(list, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return page;
        }

        private void updateAmiibo(boolean force) {
            if (amiiboHint == null) return;
            int st = 0;
            try { st = nativeAmiiboState(); } catch (Throwable ignored) { }
            if (!force && st == amiiboState) return;
            amiiboState = st;
            setTextIfChanged(amiiboHint, st == 1 ? "The game is looking for an amiibo: tap one to touch it."
                    : st == 2 ? "An amiibo is on the reader. Lift it to use another."
                    : "Take out the amiibo rune and place it, then tap a figure here. Each gives items once a day.");
            for (TextView b : amiiboButtons) {
                b.setEnabled(st == 1);
                b.setAlpha(st == 1 ? 1f : 0.45f);
            }
        }

        /** Everything the in-game HUD shows: hearts, minimap with pins, equipped gear, rune, place and towers. */
        private LinearLayout buildHudPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            hudHearts = new HeartsView(getContext());
            page.addView(hudHearts, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

            // Stamina wheel + time, weather (now and forecast), temperature and the Sheikah Sensor
            LinearLayout envRow = new LinearLayout(getContext());
            envRow.setOrientation(LinearLayout.HORIZONTAL);
            envRow.setGravity(Gravity.CENTER_VERTICAL);
            hudStamina = new StaminaRing(getContext());
            envRow.addView(hudStamina, new LinearLayout.LayoutParams(dp(40), dp(40)));
            hudSound = new SoundMeter(getContext());
            LinearLayout.LayoutParams sml = new LinearLayout.LayoutParams(dp(54), dp(34));
            sml.leftMargin = dp(8);
            envRow.addView(hudSound, sml);
            hudEnv = makeText(15f, P_CREAM);
            hudEnv.setMaxLines(1);
            hudEnv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            elp.leftMargin = dp(10);
            envRow.addView(hudEnv, elp);
            page.addView(envRow, fillWidthMargin(0, dp(2), 0, 0));

            LinearLayout body = new LinearLayout(getContext());
            body.setOrientation(LinearLayout.HORIZONTAL);

            LinearLayout left = new LinearLayout(getContext());
            left.setOrientation(LinearLayout.VERTICAL);
            hudWeapon = new GearTile("Weapon", () -> openInventory(0));
            hudShield = new GearTile("Shield", () -> openInventory(2));
            left.addView(hudWeapon.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            slp.topMargin = dp(8);
            left.addView(hudShield.root, slp);

            LinearLayout center = new LinearLayout(getContext());
            center.setOrientation(LinearLayout.VERTICAL);
            hudMap = new SheikahMapView(getContext(), true);
            hudMap.setOnTap(() -> showPage(PAGE_MAP));
            center.addView(hudMap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            hudPlace = makeText(18f, P_CREAM);
            hudPlace.setTypeface(faceItalic);
            hudPlace.setGravity(Gravity.CENTER);
            hudPlace.setMaxLines(1);
            hudPlace.setEllipsize(TextUtils.TruncateAt.END);
            center.addView(hudPlace, fillWidthMargin(0, dp(4), 0, 0));
            hudInfo = makeText(14f, CYAN);
            hudInfo.setTypeface(faceItalic);
            hudInfo.setGravity(Gravity.CENTER);
            hudInfo.setMaxLines(1);
            center.addView(hudInfo, fillWidth());

            LinearLayout right = new LinearLayout(getContext());
            right.setOrientation(LinearLayout.VERTICAL);
            hudBow = new GearTile("Bow", () -> openInventory(1));
            hudArrows = new GearTile("Arrows", () -> openInventory(1));
            hudRuneSym = new RuneSymbol(() -> openInventory(6));
            right.addView(hudBow.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            alp.setMargins(0, dp(8), 0, dp(8));
            right.addView(hudArrows.root, alp);
            right.addView(hudRuneSym.root, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.8f));

            body.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.8f));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.2f);
            clp.setMargins(dp(8), 0, dp(8), 0);
            body.addView(center, clp);
            body.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.8f));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            blp.topMargin = dp(6);
            page.addView(body, blp);
            return page;
        }

        /**
         * The equipped rune as its symbol: the rune's own icon from the player's game files (tried by its known actor
         * names, then any key item in the pouch named after it). Until one decodes, the rune's name in text.
         */
        private final class RuneSymbol {
            final FrameLayout root;
            final ImageView icon;
            final TextView fallback;
            int shown = -2;

            RuneSymbol(Runnable onClick) {
                root = new FrameLayout(getContext());
                root.setPadding(dp(6), dp(6), dp(6), dp(6));
                styleBox(root, P_PANEL, P_STROKE, dp(4));
                root.setOnClickListener(v -> onClick.run());
                fallback = makeText(15f, P_CREAM);
                fallback.setTypeface(faceItalic);
                fallback.setGravity(Gravity.CENTER);
                fallback.setMaxLines(2);
                fallback.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP);
                root.addView(fallback, matchParent());
                icon = new ImageView(getContext());
                icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                root.addView(icon, matchParent());
            }

            void set(int rune, String name) {
                setTextIfChanged(fallback, name == null ? "" : name);
                if (rune == shown) return;
                shown = rune;
                icon.setImageDrawable(null);
                fallback.setVisibility(View.VISIBLE);
                if (rune < 0 || rune > 7) return;
                Bitmap cached = runeIconCache[rune];
                if (cached != null) {
                    icon.setImageBitmap(cached);
                    fallback.setVisibility(View.GONE);
                    return;
                }
                loadRuneIcon(rune);
            }
        }

        private static final String[][] RUNE_ACTORS = {
                {"Obj_RemoteBomb"}, {"Obj_RemoteBombCube"}, {"Obj_Magnetglove", "Obj_Magnet"},
                {"Obj_StopTimer"}, {"Obj_IceMaker"}, {"Obj_Camera"}, {"Obj_Motorcycle"}, {"Obj_Amiibo"}};
        private static final String[] RUNE_KEYWORDS = {"RemoteBomb", "RemoteBombCube", "Magnet", "StopTimer", "IceMaker",
                "Camera", "Motorcycle", "Amiibo"};
        private final Bitmap[] runeIconCache = new Bitmap[8];
        private final boolean[] runeIconTried = new boolean[8];

        private void loadRuneIcon(int rune) {
            if (runeIconTried[rune] || presStopped) return;
            runeIconTried[rune] = true;
            List<String> cands = new ArrayList<>(java.util.Arrays.asList(RUNE_ACTORS[rune]));
            for (InvItem it : invItems) {
                if (it.type == 9 && it.actor.contains(RUNE_KEYWORDS[rune]) && !cands.contains(it.actor)
                        && !(rune == 0 && it.actor.contains("Cube")))
                    cands.add(it.actor);
            }
            try {
                invIconExec.execute(() -> {
                    for (String a : cands) {
                        try {
                            int[] raw = nativeItemIcon(a);
                            if (raw == null || raw.length < 3 || raw[0] <= 0 || raw[1] <= 0 || raw.length < 2 + raw[0] * raw[1])
                                continue;
                            final Bitmap bmp = Bitmap.createBitmap(raw, 2, raw[0], raw[0], raw[1], Bitmap.Config.ARGB_8888);
                            ui.post(() -> {
                                runeIconCache[rune] = bmp;
                                for (RuneSymbol rs : new RuneSymbol[]{homeRuneSym, hudRuneSym}) {
                                    if (rs != null && rs.shown == rune) {
                                        rs.icon.setImageBitmap(bmp);
                                        rs.fallback.setVisibility(View.GONE);
                                    }
                                }
                            });
                            return;
                        } catch (Throwable ignored) { }
                    }
                    ui.postDelayed(() -> runeIconTried[rune] = false, 20000);  // the pouch may name it later
                });
            } catch (Throwable ignored) {
                runeIconTried[rune] = false;
            }
        }

        /** Hearts in quarters: red containers, then temporary yellow ones; empty containers dimmed. */
        /** The stamina wheel: green arc for what's left (over 1 full wheel the extra shows as a second ring). */
        private final class StaminaRing extends View {
            private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG), fg = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF box = new RectF();
            private float now = -1, max = -1, shown = -1;
            private long lastNs;

            StaminaRing(Context c) {
                super(c);
                bg.setStyle(Paint.Style.STROKE);
                fg.setStyle(Paint.Style.STROKE);
                fg.setStrokeCap(Paint.Cap.ROUND);
                bg.setColor(0x40FFFFFF);
            }

            void set(float n, float m) {
                if (n == now && m == max) return;
                if (shown < 0 || n < 0) shown = n;
                now = n;
                max = m;
                invalidate();
            }

            @Override
            protected void onDraw(Canvas c) {
                float w = Math.min(getWidth(), getHeight()), sw = w * 0.16f;
                bg.setStrokeWidth(sw);
                fg.setStrokeWidth(sw);
                box.set(sw, sw, w - sw, w - sw);
                c.drawOval(box, bg);
                if (now < 0 || max <= 0) return;
                long t = System.nanoTime();
                float dt = lastNs == 0 ? 0.016f : Math.min(0.1f, (t - lastNs) / 1e9f);
                lastNs = t;
                shown += (now - shown) * (1f - (float) Math.exp(-dt * 12f));
                if (Math.abs(now - shown) < 0.5f) shown = now;
                float v = shown;
                // The game's base wheel is 1000 points; more wheels come from stamina vessels.
                float frac = Math.min(1f, v / Math.max(1f, Math.min(max, 1000f)));
                fg.setColor(v < max * 0.25f ? 0xFFE05A3A : 0xFF7FD957);
                c.drawArc(box, -90f, 360f * frac, false, fg);
                if (v > 1000f) {
                    box.inset(sw * 1.1f, sw * 1.1f);
                    fg.setColor(0xFFC8F07A);
                    c.drawArc(box, -90f, 360f * Math.min(1f, (v - 1000f) / 1000f), false, fg);
                }
                if (shown != now && isShown()) postInvalidateDelayed(16);
                else lastNs = 0;
            }
        }

        /** The sound meter: bars that fill with how much noise Link makes (the game's own gauge is full at 2.0). */
        private final class SoundMeter extends View {
            private final Paint on = new Paint(Paint.ANTI_ALIAS_FLAG), off = new Paint(Paint.ANTI_ALIAS_FLAG);
            private float target = -1, shown = 0;
            private long lastNs;

            SoundMeter(Context c) {
                super(c);
                off.setColor(0x33FFFFFF);
            }

            void set(float v) {
                if (v == target) return;
                target = v;
                invalidate();
            }

            @Override
            protected void onDraw(Canvas c) {
                long t = System.nanoTime();
                float dt = lastNs == 0 ? 0.016f : Math.min(0.1f, (t - lastNs) / 1e9f);
                lastNs = t;
                float goal = target < 0 ? 0f : Math.max(0f, Math.min(1f, target * 0.5f));
                shown += (goal - shown) * (1f - (float) Math.exp(-dt * 14f));
                if (Math.abs(goal - shown) < 0.004f) shown = goal;
                int n = 9;
                float w = getWidth(), h = getHeight(), gap = w * 0.03f, bw = (w - gap * (n - 1)) / n;
                for (int i = 0; i < n; i++) {
                    float bh = h * (0.25f + 0.75f * (1f - Math.abs(i - (n - 1) / 2f) / ((n - 1) / 2f)));
                    float x = i * (bw + gap), y = (h - bh) / 2f;
                    boolean lit = target >= 0 && shown * n > i + 0.05f;
                    on.setColor(shown > 0.8f ? 0xFFFFB347 : 0xFF7FE0FF);
                    c.drawRoundRect(x, y, x + bw, y + bh, bw / 2f, bw / 2f, lit ? on : off);
                }
                if (shown != goal && isShown()) postInvalidateDelayed(16);
                else lastNs = 0;
            }
        }

        private static final String[] WEATHER = {"Clear", "Cloudy", "Rain", "Storm", "Snow"};
        private static final String[] WEATHER_ICON = {"\u2600", "\u2601", "\u2614", "\u26A1", "\u2744"};

        /** One line: 7:30 AM · ☀ Clear → ☁ ☔ · 18°C · Sensor on (shrine). Missing pieces are left out. */
        private String envLine(JSONObject st) {
            StringBuilder b = new StringBuilder();
            int min = st.optInt("minutes", -1);
            if (min >= 0) {
                int hr = min / 60, m = min % 60, h12 = hr % 12 == 0 ? 12 : hr % 12;
                b.append(String.format(Locale.ROOT, "%d:%02d %s", h12, m, hr < 12 ? "AM" : "PM"));
            }
            JSONArray fc = st.optJSONArray("fc");
            if (fc != null && fc.length() == 5 && fc.optInt(0, -1) >= 0) {
                int k = Math.min(4, fc.optInt(0));
                if (b.length() > 0) b.append("  \u00B7  ");
                b.append(WEATHER_ICON[k]).append(' ').append(WEATHER[k]).append("  \u2192");
                for (int i = 1; i < 5; i++) {
                    int f = fc.optInt(i, -1);
                    if (f >= 0 && f <= 4) b.append(' ').append(WEATHER_ICON[f]);
                }
            }
            double t = st.optDouble("tempC", -999);
            if (t > -200) {
                if (b.length() > 0) b.append("  \u00B7  ");
                b.append(String.format(Locale.ROOT, "%.0f\u00B0C", t));
            }
            int sensor = st.optInt("sensor", -1);
            if (sensor >= 0) {
                if (b.length() > 0) b.append("  \u00B7  ");
                b.append(sensor == 0 ? "Sensor off" : "Sensor on");
            }
            return b.length() == 0 ? "Time / weather: waiting for the game" : b.toString();
        }

        private final class HeartsView extends View {
            private final Paint full = new Paint(Paint.ANTI_ALIAS_FLAG), empty = new Paint(Paint.ANTI_ALIAS_FLAG),
                    yellow = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG),
                    note = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path heart = new Path();
            private int life = -1, max = -1, base = -1;

            HeartsView(Context c) {
                super(c);
                full.setColor(0xFFE5484D);
                empty.setColor(0x33FFFFFF);
                yellow.setColor(0xFFF5C542);
                edge.setStyle(Paint.Style.STROKE);
                edge.setStrokeWidth(1.5f * density);
                edge.setColor(0xCC05080B);
                note.setColor(TEXT_MUTED);
                note.setTextSize(14f * density);
                note.setTypeface(faceItalic);
            }

            void set(int l, int m, int b) {
                if (l == life && m == max && b == base) return;
                life = l;
                max = m;
                base = b;
                invalidate();
            }

            @Override
            protected void onDraw(Canvas c) {
                float w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;
                if (life < 0 || max <= 0) {
                    c.drawText("Hearts unavailable", dp(6), h * 0.6f, note);
                    return;
                }
                int containers = (max + 3) / 4;
                int perRow = containers > 15 ? (containers + 1) / 2 : containers;
                int rows = containers > perRow ? 2 : 1;
                float size = Math.min(h / rows * 0.92f, (w - dp(8)) / Math.max(10, perRow) * 0.92f);
                for (int i = 0; i < containers; i++) {
                    int row = i / perRow, col = i % perRow;
                    float x = dp(4) + col * size * 1.06f, y = row * size * 1.02f + (h - rows * size * 1.02f) / 2f;
                    int q = Math.max(0, Math.min(4, life - i * 4));
                    boolean temp = i * 4 >= base;
                    drawHeart(c, x, y, size, q, temp);
                }
            }

            private void drawHeart(Canvas c, float x, float y, float s, int quarters, boolean temp) {
                heart.reset();
                float cx = x + s / 2f, top = y + s * 0.28f;
                heart.moveTo(cx, y + s * 0.92f);
                heart.cubicTo(x - s * 0.05f, y + s * 0.55f, x + s * 0.05f, y + s * 0.02f, cx, top);
                heart.cubicTo(x + s * 0.95f, y + s * 0.02f, x + s * 1.05f, y + s * 0.55f, cx, y + s * 0.92f);
                heart.close();
                c.drawPath(heart, empty);
                if (quarters > 0) {
                    c.save();
                    c.clipPath(heart);
                    // quarters fill clockwise from the top: a pie slice of the heart's box
                    RectF box = new RectF(x - s * 0.2f, y - s * 0.2f, x + s * 1.2f, y + s * 1.2f);
                    c.drawArc(box, -90f, 90f * quarters, true, temp ? yellow : full);
                    c.restore();
                }
                c.drawPath(heart, edge);
            }
        }

        private FrameLayout buildMapPage() {
            FrameLayout wrap = new FrameLayout(getContext());
            styleBox(wrap, 0xFF0B1016, P_STROKE, dp(4));
            wrap.setPadding(dp(2), dp(2), dp(2), dp(2));

            mapView = new SheikahMapView(getContext(), false);
            mapView.setOnModeChanged(this::updateMapFollowButton);
            wrap.addView(mapView, matchParent());

            mapTitle = makeText(17f, 0xFF7FC4FF);
            mapTitle.setTypeface(faceItalic);
            mapTitle.setGravity(Gravity.CENTER);
            mapTitle.setPadding(dp(12), dp(3), dp(12), dp(4));
            GradientDrawable titleBg = new GradientDrawable();
            titleBg.setColor(0xE60B1016);
            titleBg.setStroke(dp(1), 0x667FC4FF);
            titleBg.setCornerRadius(dp(14));
            mapTitle.setBackground(titleBg);
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            tlp.topMargin = dp(6);
            wrap.addView(mapTitle, tlp);
            return wrap;
        }

        private LinearLayout buildInventoryPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            // Category title + tabs
            invCatTitle = makeText(20f, P_CREAM);
            invCatTitle.setTypeface(faceItalic);
            invCatTitle.setGravity(Gravity.CENTER);
            page.addView(invCatTitle, fillWidthMargin(0, 0, 0, dp(4)));

            LinearLayout catRow = new LinearLayout(getContext());
            catRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < INV_CATS.length; i++) {
                final int idx = i;
                TextView tab = makeText(14f, TEXT_MUTED);
                tab.setTypeface(faceItalic);
                tab.setGravity(Gravity.CENTER);
                tab.setText(INV_CATS[i]);
                tab.setMaxLines(1);
                tab.setPadding(dp(2), dp(6), dp(2), dp(6));
                tab.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP);
                tab.setOnClickListener(v -> selectInvCategory(idx));
                invCatBtns[i] = tab;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(44), 1f);
                if (i > 0) clp.setMarginStart(dp(4));
                catRow.addView(tab, clp);
            }
            page.addView(catRow, fillWidthMargin(0, 0, 0, dp(6)));

            invRuneStrip = new LinearLayout(getContext());
            invRuneStrip.setOrientation(LinearLayout.HORIZONTAL);
            invRuneStrip.setGravity(Gravity.CENTER_VERTICAL);
            invRuneStrip.setVisibility(View.GONE);
            page.addView(invRuneStrip, fillWidthMargin(0, 0, 0, dp(6)));

            LinearLayout body = new LinearLayout(getContext());
            body.setOrientation(LinearLayout.HORIZONTAL);

            FrameLayout gridCard = new FrameLayout(getContext());
            invScroll = new ScrollView(getContext());
            invScroll.setVerticalScrollBarEnabled(true);
            invScroll.setFocusable(false);
            invScroll.setFocusableInTouchMode(false);
            invGridHost = new LinearLayout(getContext());
            invGridHost.setOrientation(LinearLayout.VERTICAL);
            invScroll.addView(invGridHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            gridCard.addView(invScroll, matchParent());
            invStatusText = makeText(16f, TEXT_MUTED);
            invStatusText.setTypeface(faceItalic);
            invStatusText.setGravity(Gravity.CENTER);
            gridCard.addView(invStatusText, matchParent());
            body.addView(gridCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.55f));

            // Detail pane with a blue edge, like the game's own item card
            LinearLayout detail = new LinearLayout(getContext());
            detail.setOrientation(LinearLayout.VERTICAL);
            detail.setGravity(Gravity.CENTER_HORIZONTAL);
            detail.setPadding(dp(14), dp(10), dp(10), dp(10));
            detail.setBackground(blueEdgePanel(true));
            invDetailIcon = new ImageView(getContext());
            invDetailIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            detail.addView(invDetailIcon, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.3f));
            invDetailName = makeText(22f, P_CREAM);
            invDetailName.setTypeface(faceItalic);
            invDetailName.setMaxLines(2);
            invDetailName.setEllipsize(TextUtils.TruncateAt.END);
            invDetailName.setGravity(Gravity.START);
            detail.addView(invDetailName, fillWidthMargin(0, dp(6), 0, 0));
            View rule = new View(getContext());
            rule.setBackgroundColor(P_STROKE);
            detail.addView(rule, fillWidthHeightMargin(dp(1), 0, dp(8), 0, dp(8)));
            invDetailMeta = makeText(15f, P_CREAM);
            invDetailMeta.setTypeface(faceItalic);
            invDetailMeta.setMaxLines(3);
            invDetailMeta.setEllipsize(TextUtils.TruncateAt.END);
            detail.addView(invDetailMeta, fillWidth());
            invDetailBar = new DurabilityBar(getContext());
            detail.addView(invDetailBar, fillWidthHeightMargin(dp(10), 0, dp(6), dp(8), 0));
            invDetailNote = makeText(13f, TEXT_MUTED);
            invDetailNote.setTypeface(faceItalic);
            invDetailNote.setMaxLines(3);
            invDetailNote.setEllipsize(TextUtils.TruncateAt.END);
            detail.addView(invDetailNote, fillWidthMargin(0, dp(6), 0, 0));
            View spacer = new View(getContext());
            detail.addView(spacer, new LinearLayout.LayoutParams(1, 0, 0.4f));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            dlp.setMarginStart(dp(8));
            body.addView(detail, dlp);

            page.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            invActionBtn = makeCmdButton("Equip", () -> {});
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

            LinearLayout gearCard = makeCardBox();
            gearCard.addView(makeHeader("Equipped"), fillWidthMargin(0, 0, 0, dp(6)));
            statusGearText = makeText(15f, P_CREAM);
            statusGearText.setLineSpacing(dp(3), 1f);
            gearCard.addView(statusGearText, fillWidthMargin(0, 0, 0, dp(8)));
            statusRuneText = makeText(15f, GOLD);
            statusRuneText.setTypeface(faceItalic);
            gearCard.addView(statusRuneText, fillWidth());

            LinearLayout locCard = makeCardBox();
            locCard.addView(makeHeader("Link"), fillWidthMargin(0, 0, 0, dp(6)));
            LinearLayout locBody = new LinearLayout(getContext());
            locBody.setOrientation(LinearLayout.HORIZONTAL);
            locBody.setGravity(Gravity.CENTER_VERTICAL);
            statusWorldText = makeText(15f, P_CREAM);
            statusWorldText.setLineSpacing(dp(3), 1f);
            compass = new CompassView(getContext());
            locBody.addView(statusWorldText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            locBody.addView(compass, new LinearLayout.LayoutParams(dp(96), dp(96)));
            locCard.addView(locBody, fillWidth());

            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            glp.setMarginEnd(dp(8));
            topRow.addView(gearCard, glp);
            topRow.addView(locCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            page.addView(topRow, fillWidthMargin(0, 0, 0, dp(8)));

            LinearLayout ctrlCard = makeCardBox();
            ctrlCard.addView(makeHeader("Performance"), fillWidthMargin(0, 0, 0, dp(6)));
            LinearLayout fpsRow = new LinearLayout(getContext());
            fpsRow.setOrientation(LinearLayout.HORIZONTAL);
            sBtn30 = makeToggle("30 FPS", () -> safeAction(QA_FPS_MODE, 1));
            sBtn40 = makeToggle("40 FPS", () -> safeAction(QA_FPS_MODE, 4));
            sBtn60 = makeToggle("60 FPS", () -> safeAction(QA_FPS_MODE, 2));
            sBtnHud = makeToggle("FPS HUD", () -> safeAction(QA_SHOW_FPS, curShowFps ? 0 : 1));
            sBtnShadows = makeToggle("Shadows", () -> safeAction(QA_SHADOWS, curShadows ? 0 : 1));
            sBtnThermal = makeToggle("Thermal", () -> safeAction(QA_THERMAL_CAP, curThermalCap ? 0 : 1));
            addWeighted(fpsRow, sBtn30, sBtn40, sBtn60, sBtnHud, sBtnShadows, sBtnThermal);
            ctrlCard.addView(fpsRow, fillWidthMargin(0, 0, 0, dp(10)));

            ctrlCard.addView(makeHeader("Gameplay"), fillWidthMargin(0, 0, 0, dp(6)));
            LinearLayout gameRow = new LinearLayout(getContext());
            gameRow.setOrientation(LinearLayout.HORIZONTAL);
            sBtnDurability = makeToggle("Weapons never break: Off", () -> safeAction(QA_NO_DURABILITY, curNoDurability ? 0 : 1));
            sBtnDirectEquip = makeToggle("Equip: Wheel", () -> {
                prefs.edit().putBoolean("direct_equip", !prefs.getBoolean("direct_equip", false)).apply();
                updateDirectEquipToggle();
            });
            sBtnGyroFine = makeToggle("Gyro: Balanced", () -> safeAction(QA_GYRO_FINE, (curGyroFine + 1) % 3));
            addWeighted(gameRow, sBtnDurability, sBtnDirectEquip, sBtnGyroFine);
            ctrlCard.addView(gameRow, fillWidthMargin(0, 0, 0, dp(10)));

            ctrlCard.addView(makeHeader("Camera"), fillWidthMargin(0, 0, 0, dp(6)));
            LinearLayout camRow = new LinearLayout(getContext());
            camRow.setOrientation(LinearLayout.HORIZONTAL);
            cBtn100 = makeToggle("100%", () -> safeAction(QA_CAM_SENS, 100));
            cBtn150 = makeToggle("150%", () -> safeAction(QA_CAM_SENS, 150));
            cBtn200 = makeToggle("200%", () -> safeAction(QA_CAM_SENS, 200));
            cBtn300 = makeToggle("300%", () -> safeAction(QA_CAM_SENS, 300));
            cBtnCurve = makeToggle("Curve: Stock", () -> safeAction(QA_CAM_CURVE, (curCamCurve + 1) % 3));
            addWeighted(camRow, cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve);
            ctrlCard.addView(camRow, fillWidthMargin(0, 0, 0, dp(10)));

            statusPerfText = makeText(13f, P_CREAM);
            statusDriverText = makeText(12f, TEXT_MUTED);
            statusDiagText = makeText(11f, TEXT_MUTED);
            ctrlCard.addView(statusPerfText, fillWidth());
            ctrlCard.addView(statusDriverText, fillWidthMargin(0, dp(4), 0, 0));
            ctrlCard.addView(statusDiagText, fillWidthMargin(0, dp(6), 0, 0));
            page.addView(ctrlCard, fillWidth());
            return sv;
        }

        // ------------------------------------------------------------------ navigation & command bar

        private void updateDirectEquipToggle() {
            boolean d = prefs.getBoolean("direct_equip", false);
            setTextIfChanged(sBtnDirectEquip, d ? "Equip: Direct (test)" : "Equip: Wheel");
            styleToggle(sBtnDirectEquip, d);
        }

        /** Equip from the bottom screen: the game's own equip (no wheel) when that's on, else the wheel. */
        private int equipAction() {
            return prefs.getBoolean("direct_equip", false) ? USE_EQUIP_DIRECT : USE_EQUIP_SLOT;
        }

        private void openInventory(int cat) {
            showPage(PAGE_INV);
            selectInvCategory(cat);
        }

        private void showPage(int idx) {
            activePage = idx;
            if (prefs != null) prefs.edit().putInt(KEY_PAGE, idx).apply();
            pageHome.setVisibility(idx == PAGE_HOME ? View.VISIBLE : View.GONE);
            pageMap.setVisibility(idx == PAGE_MAP ? View.VISIBLE : View.GONE);
            pageInv.setVisibility(idx == PAGE_INV ? View.VISIBLE : View.GONE);
            pageStatus.setVisibility(idx == PAGE_STATUS ? View.VISIBLE : View.GONE);
            pageHud.setVisibility(idx == PAGE_HUD ? View.VISIBLE : View.GONE);
            pageAmiibo.setVisibility(idx == PAGE_AMIIBO ? View.VISIBLE : View.GONE);
            if (idx == PAGE_AMIIBO) updateAmiibo(true);
            if (idx == PAGE_HUD && hudMap != null) hudMap.invalidate();
            buildCommandBar();
            if (idx == PAGE_MAP && mapView != null) {
                mapView.invalidate();
                updateMapFollowButton();
            }
            if (idx == PAGE_HOME && miniMap != null) miniMap.invalidate();
            if (idx == PAGE_INV) refreshInventory(true);
        }

        private void buildCommandBar() {
            cmdBar.removeAllViews();
            if (invActionBtn.getParent() != null) ((ViewGroup) invActionBtn.getParent()).removeView(invActionBtn);
            switch (activePage) {
                case PAGE_HOME:
                    addCmd(makeCmdButton("Inventory", () -> openInventory(activeInvCat)), 1f);
                    addCmd(makeCmdButton("Map", () -> showPage(PAGE_MAP)), 1f);
                    addCmd(makeCmdButton("HUD", () -> showPage(PAGE_HUD)), 1f);
                    addCmd(makeCmdButton("amiibo", () -> showPage(PAGE_AMIIBO)), 1f);
                    addCmd(makeCmdButton("Status", () -> showPage(PAGE_STATUS)), 1f);
                    break;
                case PAGE_AMIIBO:
                    addCmd(makeCmdButton("Back", () -> showPage(PAGE_HOME)), 1f);
                    addCmd(makeCmdButton("Lift amiibo", () -> {
                        try { nativeAmiiboTouch(-1); } catch (Throwable ignored) { }
                        updateAmiibo(true);
                    }), 1f);
                    break;
                case PAGE_HUD:
                    addCmd(makeCmdButton("Back", () -> showPage(PAGE_HOME)), 1f);
                    addCmd(makeCmdButton("Map", () -> showPage(PAGE_MAP)), 1f);
                    addCmd(makeCmdButton("Inventory", () -> openInventory(activeInvCat)), 1f);
                    break;
                case PAGE_MAP: {
                    addCmd(makeCmdButton("Back", () -> showPage(PAGE_HOME)), 1f);
                    addCmd(makeCmdButton("−", () -> mapView.adjustZoom(0.75f)), 0.5f);
                    addCmd(makeCmdButton("+", () -> mapView.adjustZoom(1.33f)), 0.5f);
                    mapBtnFollow = makeCmdButton("Follow", () -> mapView.recenter());
                    addCmd(mapBtnFollow, 1f);
                    updateMapFollowButton();
                    final TextView allBtn = makeCmdButton(prefs.getBoolean("places_all", false) ? "All places" : "Found places", null);
                    allBtn.setOnClickListener(v -> {
                        boolean all = !prefs.getBoolean("places_all", false);
                        prefs.edit().putBoolean("places_all", all).apply();
                        allBtn.setText(all ? "All places" : "Found places");
                        mapView.setShowAllPlaces(all);
                        miniMap.setShowAllPlaces(all);
                        hudMap.setShowAllPlaces(all);
                    });
                    addCmd(allBtn, 1.1f);
                    break;
                }
                case PAGE_INV:
                    addCmd(makeCmdButton("Back", () -> showPage(PAGE_HOME)), 1f);
                    addCmd(makeCmdButton("Pause (+)", () -> safeAction(QA_GAME_PAUSE, 1)), 1f);
                    addCmd(invActionBtn, 1.3f);
                    break;
                default:
                    addCmd(makeCmdButton("Back", () -> showPage(PAGE_HOME)), 1f);
                    addCmd(makeCmdButton("Pause (+)", () -> safeAction(QA_GAME_PAUSE, 1)), 1f);
                    addCmd(makeCmdButton("App Menu", () -> safeAction(QA_APP_MENU, 1)), 1f);
                    break;
            }
        }

        private void addCmd(View v, float weight) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
            if (cmdBar.getChildCount() > 0) lp.setMarginStart(dp(8));
            cmdBar.addView(v, lp);
        }

        private void updateMapFollowButton() {
            if (mapBtnFollow != null && mapView != null) {
                boolean f = mapView.isFollowPlayer();
                setTextIfChanged(mapBtnFollow, f ? "Following" : "Find Link");
                mapBtnFollow.setTextColor(f ? 0xFF7FC4FF : P_CREAM);
            }
        }

        // ------------------------------------------------------------------ inventory

        private void selectInvCategory(int catIdx) {
            activeInvCat = catIdx;
            for (int i = 0; i < invCatBtns.length; i++) styleCatTab(invCatBtns[i], i == activeInvCat);
            setTextIfChanged(invCatTitle, INV_CATS[catIdx]);
            if (invScroll != null) invScroll.scrollTo(0, 0);
            lastGridSig = "";
            renderInventoryGrid();
        }

        private void styleCatTab(TextView tv, boolean active) {
            if (tv == null) return;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? P_PANEL_HI : 0x00000000);
            bg.setCornerRadius(dp(4));
            bg.setStroke(active ? dp(2) : dp(1), active ? P_BLUE : P_STROKE);
            tv.setBackground(bg);
            tv.setTextColor(active ? P_CREAM : TEXT_MUTED);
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
            if (it.type == 0 || it.type == 1 || it.type == 3) return "";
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
                case 4: return "Head armor";
                case 5: return "Body armor";
                case 6: return "Leg armor";
                case 7: return "Material";
                case 8: return "Food / Elixir";
                case 9: return "Key item";
                default: return "Item";
            }
        }

        private void refreshInventory(boolean force) {
            if ((!force && activePage != PAGE_INV) || presStopped || invInFlight) return;
            if (lastInvJson.isEmpty() && invItems.isEmpty() && invStatusText != null) {
                setTextIfChanged(invStatusText, "Opening the pouch...");
                invStatusText.setVisibility(View.VISIBLE);
            }
            invInFlight = true;
            try {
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
            } catch (Throwable t) {
                invInFlight = false;
            }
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
                        InvItem item = new InvItem(
                                o.optInt("s", -1),
                                o.optInt("t", -1),
                                o.optInt("u", -1),
                                o.optInt("v", 0),
                                o.optBoolean("eq", false),
                                o.optString("a", ""),
                                o.optString("n", ""));
                        item.max = o.optInt("m", -1);
                        invItems.add(item);
                    }
                }
                if (!inGame) invStatusText.setText("Start the game to open the pouch");
                else if (!ready) invStatusText.setText("Load a save to see your items");
                else invStatusText.setText("");
                for (int c = 0; c < INV_CATS.length; c++) {
                    int cnt = 0;
                    for (InvItem it : invItems) if (itemMatchesCategory(it, c)) cnt++;
                    setTextIfChanged(invCatBtns[c], INV_CATS[c]);
                }
                renderInventoryGrid();
            } catch (Throwable ignored) { }
        }

        private void renderInventoryGrid() {
            if (invGridHost == null) return;

            if (activeInvCat == 6 && invRuneStrip != null) {
                invRuneStrip.removeAllViews();
                invRuneStrip.setVisibility(View.VISIBLE);
                String[] shortRunes = {"Bomb ●", "Bomb ■", "Magnesis", "Stasis", "Cryonis", "Camera", "Cycle", "amiibo"};
                for (int r = 0; r < shortRunes.length; r++) {
                    final int runeIdx = r;
                    final String runeLabel = shortRunes[r];
                    final boolean owned = (invRunesOwned & (1 << r)) != 0;
                    final boolean sel = (invActiveRune == r);
                    TextView pill = makeText(13f, sel ? P_CREAM : owned ? 0xFFC9C2A8 : 0x558FA2B2);
                    pill.setText(runeLabel);
                    pill.setTypeface(faceItalic);
                    pill.setGravity(Gravity.CENTER);
                    pill.setMaxLines(1);
                    pill.setAutoSizeTextTypeUniformWithConfiguration(8, 13, 1, TypedValue.COMPLEX_UNIT_SP);
                    pill.setPadding(dp(2), dp(4), dp(2), dp(4));
                    styleBox(pill, sel ? P_PANEL_HI : P_PANEL, sel ? P_BLUE : P_STROKE, dp(4));
                    if (owned) {
                        pill.setOnClickListener(v -> triggerUseItem(
                                sel ? USE_ACTIVATE_RUNE : USE_SELECT_RUNE, runeIdx, runeLabel));
                    }
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
                    if (r > 0) lp.setMarginStart(dp(4));
                    invRuneStrip.addView(pill, lp);
                }
            } else if (invRuneStrip != null) {
                invRuneStrip.setVisibility(View.GONE);
            }

            List<InvItem> shown = new ArrayList<>();
            for (InvItem it : invItems) {
                if (itemMatchesCategory(it, activeInvCat)) shown.add(it);
            }
            if (shown.isEmpty()) {
                invGridHost.removeAllViews();
                lastGridSig = "";
                invStatusText.setVisibility(View.VISIBLE);
                if (invItems.isEmpty() && invStatusText.getText().length() == 0) {
                    invStatusText.setText("Nothing here yet");
                } else if (!invItems.isEmpty()) {
                    invStatusText.setText("No " + INV_CATS[activeInvCat].toLowerCase(Locale.ROOT));
                }
                currentDetailItem = null;
                invDetailIcon.setImageDrawable(null);
                invDetailName.setText(INV_CATS[activeInvCat]);
                invDetailMeta.setText("");
                invDetailNote.setText(activeActionNote(activeInvCat == 6 ? "Tap a rune above to switch to it" : ""));
                if (activeInvCat == 6 && invActiveRune >= 0) {
                    setAction("Use Rune (L)", true, () -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
                } else {
                    setAction("", false, null);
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

            // Rebuild the cells only when what they show changed (each rebuild re-binds every icon).
            StringBuilder sig = new StringBuilder();
            sig.append(activeInvCat).append('|').append(inspected.slot).append('|');
            for (InvItem it : shown) {
                sig.append(it.slot).append(',').append(it.actor).append(',').append(it.value).append(',')
                        .append(it.equipped ? 1 : 0).append(';');
            }
            String s = sig.toString();
            if (s.equals(lastGridSig) && invGridHost.getChildCount() > 0) return;
            lastGridSig = s;
            invGridHost.removeAllViews();

            final int cols = 5;
            int cell = dp(96);
            LinearLayout row = null;
            for (int i = 0; i < shown.size(); i++) {
                if (i % cols == 0) {
                    row = new LinearLayout(getContext());
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setWeightSum(cols);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (i > 0) rlp.topMargin = dp(6);
                    invGridHost.addView(row, rlp);
                }
                final InvItem it = shown.get(i);
                FrameLayout c = makeInvCell(it, it == inspected);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, cell, 1f);
                if (i % cols != 0) clp.setMarginStart(dp(6));
                row.addView(c, clp);
            }
            int rem = shown.size() % cols;
            if (rem != 0 && row != null) {
                for (int k = rem; k < cols; k++) {
                    View sp = new View(getContext());
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, cell, 1f);
                    slp.setMarginStart(dp(6));
                    row.addView(sp, slp);
                }
            }
        }

        private FrameLayout makeInvCell(InvItem it, boolean selected) {
            FrameLayout cell = new FrameLayout(getContext());
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(selected ? P_PANEL_HI : it.equipped ? 0xFF14202B : P_PANEL);
            bg.setCornerRadius(dp(3));
            bg.setStroke(selected ? dp(2) : dp(1), selected ? P_BLUE : it.equipped ? 0xFF3C6E99 : P_STROKE);
            cell.setBackground(bg);
            cell.setPadding(dp(4), dp(4), dp(4), dp(4));
            cell.setOnClickListener(v -> {
                boolean quickEquippable = (it.type == 0 || it.type == 1 || it.type == 2 || it.type == 3);
                if (selected && quickEquippable && !it.equipped) {
                    triggerUseItem(equipAction(), it.slot, it.name);
                    return;
                }
                selectedInvSlot = it.slot;
                selectedInvActor = it.actor;
                renderInventoryGrid();
            });

            TextView fallback = makeText(11f, TEXT_MUTED);
            fallback.setText(it.name);
            fallback.setGravity(Gravity.CENTER);
            fallback.setMaxLines(3);
            fallback.setEllipsize(TextUtils.TruncateAt.END);
            fallback.setTag("fb:" + it.actor);
            cell.addView(fallback, matchParent());

            ImageView icon = new ImageView(getContext());
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            cell.addView(icon, matchParent());
            bindItemIcon(it.actor, icon, fallback);

            if (it.equipped) {
                TextView eqTag = makeText(10f, 0xFF071019);
                eqTag.setText("E");
                eqTag.setTypeface(Typeface.DEFAULT_BOLD);
                eqTag.setPadding(dp(4), 0, dp(4), 0);
                GradientDrawable eb = new GradientDrawable();
                eb.setColor(P_BLUE);
                eb.setCornerRadius(dp(2));
                eqTag.setBackground(eb);
                cell.addView(eqTag, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START));
            }

            if (it.type == 0 || it.type == 1 || it.type == 3) {
                DurabilityBar bar = new DurabilityBar(getContext());
                bar.set(it.value, it.max);
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(6), Gravity.BOTTOM);
                blp.setMargins(dp(4), 0, dp(4), dp(2));
                cell.addView(bar, blp);
            }

            String badge = invBadgeText(it);
            if (!badge.isEmpty()) {
                TextView cnt = makeText(12f, 0xFFFFFFFF);
                cnt.setText(badge);
                cnt.setTypeface(faceItalic);
                cnt.setShadowLayer(dp(2), 0, 0, 0xFF000000);
                cnt.setPadding(dp(2), 0, dp(2), 0);
                cell.addView(cnt, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.END));
            }
            return cell;
        }

        /** Loads one item icon off the main thread and applies it to every view currently tagged with that actor. */
        private void bindItemIcon(String actor, ImageView iv, TextView fallback) {
            iv.setTag(actor);
            if (actor == null || actor.isEmpty()) return;
            Bitmap cached = invIconCache.get(actor);
            if (cached != null) {
                iv.setImageBitmap(cached);
                if (fallback != null) fallback.setVisibility(View.GONE);
                return;
            }
            iv.setImageDrawable(null);
            if (fallback != null) fallback.setVisibility(View.VISIBLE);
            if (invIconFailed.contains(actor) || presStopped || !invIconPending.add(actor)) return;
            try {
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
                            if (!presStopped) applyIconToTree(rootLayout, actor, bmp);
                        });
                    } catch (Throwable ignored) {
                    } finally {
                        invIconPending.remove(actor);
                    }
                });
            } catch (Throwable ignored) {
                invIconPending.remove(actor);
            }
        }

        private void applyIconToTree(View v, String actor, Bitmap bmp) {
            if (v == null) return;
            if (v instanceof ImageView && actor.equals(v.getTag())) {
                ((ImageView) v).setImageBitmap(bmp);
            } else if (v instanceof TextView && ("fb:" + actor).equals(v.getTag())) {
                v.setVisibility(View.GONE);
            } else if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) applyIconToTree(g.getChildAt(i), actor, bmp);
            }
        }

        private void updateInvDetail(InvItem it) {
            if (it == null) return;
            currentDetailItem = it;
            bindItemIcon(it.actor, invDetailIcon, null);
            setTextIfChanged(invDetailName, it.name);
            String badge = invBadgeText(it);
            String stat = "";
            boolean gear = it.type == 0 || it.type == 1 || it.type == 3;
            if (!gear && !badge.isEmpty()) stat = "Quantity " + badge.substring(1);
            invDetailBar.setVisibility(gear ? View.VISIBLE : View.GONE);
            if (gear) invDetailBar.set(it.value, it.max);
            String meta = invTypeLabel(it.type) + (it.equipped ? " · Equipped" : "") + (stat.isEmpty() ? "" : "\n" + stat);
            setTextIfChanged(invDetailMeta, meta);
            String hint = "";
            if ((it.type == 0 || it.type == 3) && !it.equipped) hint = "Tap again to equip";
            else if ((it.type == 1 || it.type == 2) && !it.equipped) hint = "Hold ZR, then tap Swap";
            setTextIfChanged(invDetailNote, activeActionNote(hint));

            if (it.type == 0 || it.type == 1 || it.type == 2 || it.type == 3) {
                if (it.equipped) {
                    setAction("Equipped", false, null);
                } else {
                    setAction((it.type == 1 || it.type == 2) ? "Swap (ZR)" : "Equip", true,
                            () -> triggerUseItem(equipAction(), it.slot, it.name));
                }
            } else {
                setAction("", false, null);
            }
        }

        private void setAction(String label, boolean enabled, Runnable r) {
            if (invActionBtn == null) return;
            invActionBtn.setVisibility(label.isEmpty() ? View.INVISIBLE : View.VISIBLE);
            setTextIfChanged(invActionBtn, label);
            invActionBtn.setEnabled(enabled);
            invActionBtn.setTextColor(enabled ? P_CREAM : 0xFF7FC4FF);
            invActionBtn.setOnClickListener(r != null ? v -> r.run() : null);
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
                case 0: msg = label + " is already equipped"; break;
                case 1: msg = "Switching to " + label + "..."; break;
                case 2: msg = "Close the pause menu first"; break;
                case 3: msg = "Let go of ZR first"; break;
                case 5: msg = "Hold ZR to swap bows and arrows"; break;
                default: msg = "Get into the game to use " + label; break;
            }
            invActionNote = msg;
            invActionNoteUntilMs = android.os.SystemClock.uptimeMillis() + 2600L;
            if (currentDetailItem != null) updateInvDetail(currentDetailItem);
            else if (invDetailNote != null) invDetailNote.setText(msg);
            if (code == 1) {
                ui.postDelayed(() -> refreshInventory(true), 600);
                ui.postDelayed(() -> refreshInventory(true), 1200);
            }
        }

        private void triggerUseItem(int action, int param, String label) {
            if (presStopped) return;
            try {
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
            } catch (Throwable ignored) { }
        }

        private void safeAction(int action, int value) {
            try { nativeQuickAction(action, value); } catch (Throwable ignored) { }
            refresh();
        }

        // ------------------------------------------------------------------ live state

        /** Reads the game state off the main thread (it can take a while on the first call), then applies it. */
        void refresh() {
            if (presStopped || stateInFlight) return;
            stateInFlight = true;
            try {
                stateExec.execute(() -> {
                    String raw = null;
                    float[] mk = null;
                    String[] mkNames = null;
                    try {
                        if (!presStopped) raw = nativeCompanionState();
                        long now = android.os.SystemClock.uptimeMillis();
                        if (!presStopped && now - lastMarkersMs > 3000) {
                            lastMarkersMs = now;
                            mk = nativeMapMarkers();
                            if (mk != null && markerNames == null) mkNames = nativeMapMarkerNames();
                        }
                    } catch (Throwable ignored) { }
                    final String result = raw;
                    final float[] fmk = mk;
                    final String[] fnames = mkNames;
                    ui.post(() -> {
                        stateInFlight = false;
                        if (fnames != null) markerNames = fnames;
                        if (fmk != null && !presStopped) {
                            boolean all = prefs != null && prefs.getBoolean("places_all", false);
                            mapView.setShowAllPlaces(all);
                            miniMap.setShowAllPlaces(all);
                            hudMap.setShowAllPlaces(all);
                            mapView.setPlaces(fmk, markerNames);
                            miniMap.setPlaces(fmk, markerNames);
                            hudMap.setPlaces(fmk, markerNames);
                        }
                        if (!presStopped && result != null) applyState(result);
                    });
                });
            } catch (Throwable t) {
                stateInFlight = false;
            }
        }

        private volatile long lastMarkersMs;
        private String[] markerNames;

        private void applyState(String raw) {
            try {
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
                curNoDurability = st.optBoolean("noDurability", false);
                setTextIfChanged(sBtnDurability, curNoDurability ? "Weapons never break: On" : "Weapons never break: Off");
                styleToggle(sBtnDurability, curNoDurability);
                curGyroFine = st.optInt("gyroFine", 1);
                setTextIfChanged(sBtnGyroFine, curGyroFine == 0 ? "Gyro: Steady" : curGyroFine == 2 ? "Gyro: Fine" : "Gyro: Balanced");
                styleToggle(sBtnGyroFine, curGyroFine != 1);
                if (st.optInt("dualScreen", -1) == 0 && onDisableDual != null) {
                    onDisableDual.run();
                    return;
                }

                String targetLbl = fpsNow == 4 ? "40" : fpsNow == 2 ? "60" : fpsNow == 3 ? "20" : fpsNow == 1 ? "30" : "Auto";
                float targetNum = fpsNow == 4 ? 40f : fpsNow == 2 ? 60f : fpsNow == 3 ? 20f : 30f;
                String thStr = thermal >= 3 ? "HOT" : thermal >= 0 ? "OK" : "--";

                setTextIfChanged(perfLine, String.format(Locale.ROOT,
                        "%.1f / %s FPS  ·  GPU %.1f ms  ·  %.0f%%  ·  %.1f°C  ·  %s",
                        fps, targetLbl, gpuMs, battPct, battTemp, thStr));
                perfLine.setTextColor(fps >= targetNum * 0.9f ? GREEN : fps >= targetNum * 0.65f ? AMBER : TEXT_MUTED);

                boolean inGame = st.optBoolean("inGame", false);
                boolean worldReady = st.optBoolean("worldReady", false);
                String map = st.optString("map", "MainField");
                double x = st.optDouble("x", 0), y = st.optDouble("y", 0), z = st.optDouble("z", 0);
                boolean hasH = !st.isNull("heading");
                double h = st.optDouble("heading", 0);
                int lit = st.optInt("lit", st.optInt("towers", -1));
                String place = cleanText(st.optString("place", ""));

                mapView.updateTelemetry(inGame, worldReady, map, x, z, h, hasH, lit);
                miniMap.updateTelemetry(inGame, worldReady, map, x, z, h, hasH, lit);
                hudMap.updateTelemetry(inGame, worldReady, map, x, z, h, hasH, lit);
                JSONArray marks = st.optJSONArray("marks");
                mapView.setMarks(marks);
                miniMap.setMarks(marks);
                hudMap.setMarks(marks);
                mapView.reprobeIfNeeded();
                miniMap.reprobeIfNeeded();
                hudMap.reprobeIfNeeded();
                hudHearts.set(st.optInt("life", -1), st.optInt("lifeMax", -1), st.optInt("lifeBase", -1));
                hudStamina.set((float) st.optDouble("stam", -1), (float) st.optDouble("stamMax", -1));
                hudSound.set((float) st.optDouble("noise", -1));
                if (activePage == PAGE_AMIIBO) updateAmiibo(false);
                setTextIfChanged(hudEnv, envLine(st));
                updateMapFollowButton();

                int litCount = lit >= 0 ? Integer.bitCount(lit & 0x7FFF) : -1;
                String towerStr = litCount >= 0 ? String.format(Locale.ROOT, "Towers %d / 15", litCount) : "Towers --";
                boolean field = "MainField".equals(map) || map.isEmpty();
                String near = field ? SheikahMapView.nearestLandmark((float) x, (float) z) : "";

                String hdgCompact = hasH ? String.format(Locale.ROOT, "%s %.0f°", cardinal(h), h) : "--";
                if (!inGame) {
                    setTextIfChanged(homePlace, "Sheikah Slate");
                    setTextIfChanged(homeSub, "Start the game");
                    setTextIfChanged(homeTowers, "");
                    setTextIfChanged(mapTitle, "Hyrule");
                    setTextIfChanged(statusWorldText, "Not in game yet");
                    setTextIfChanged(statusGearText, "Weapon: --\nBow: --\nShield: --\nArrows: --");
                    setTextIfChanged(statusRuneText, "Rune: --");
                    homeRuneSym.set(-1, "--");
                    hudRuneSym.set(-1, "--");
                    setTextIfChanged(hudPlace, "Start the game");
                    setTextIfChanged(hudInfo, "");
                    compass.setHeading(0, false);
                    clearGear();
                } else if (!worldReady) {
                    setTextIfChanged(homePlace, "Loading...");
                    setTextIfChanged(homeSub, "");
                    setTextIfChanged(homeTowers, "");
                    setTextIfChanged(mapTitle, "Hyrule");
                    setTextIfChanged(statusWorldText, "Title or loading screen");
                    setTextIfChanged(statusGearText, "Waiting for Hyrule...");
                    setTextIfChanged(statusRuneText, "Rune: --");
                    compass.setHeading(0, false);
                } else {
                    String placeName = !place.isEmpty() ? place : (field ? "Hyrule" : "Inside");
                    setTextIfChanged(homePlace, placeName);
                    setTextIfChanged(homeSub, field && !near.isEmpty() ? "near " + near : "");
                    setTextIfChanged(homeTowers, towerStr);
                    setTextIfChanged(mapTitle, field ? "Hyrule  ·  " + towerStr : placeName);
                    setTextIfChanged(statusWorldText, String.format(Locale.ROOT,
                            "%s%s\nPos %.0f, %.0f, %.0f\nFacing %s\n%s",
                            placeName, field && !near.isEmpty() ? " (near " + near + ")" : "", x, y, z, hdgCompact, towerStr));
                    compass.setHeading(h, hasH);
                    String sw = cleanText(st.optString("sword", "")), bw = cleanText(st.optString("bow", ""));
                    String sh = cleanText(st.optString("shield", "")), ar = cleanText(st.optString("arrows", ""));
                    setTextIfChanged(statusGearText, String.format(Locale.ROOT,
                            "Weapon: %s\nBow: %s\nShield: %s\nArrows: %s",
                            displayGear(sw), displayGear(bw), displayGear(sh), displayGear(ar)));
                    String rn = runeName(st.optInt("rune", -1));
                    setTextIfChanged(statusRuneText, "Rune: " + rn);
                    int runeIdx = st.optInt("rune", -1);
                    homeRuneSym.set(runeIdx, rn);
                    hudRuneSym.set(runeIdx, rn);
                    setTextIfChanged(hudPlace, placeName + (field && !near.isEmpty() ? "  ·  near " + near : ""));
                    setTextIfChanged(hudInfo, towerStr + "  ·  Facing " + hdgCompact);
                    hudWeapon.set(st.optString("swordA", ""), sw, "");
                    hudWeapon.setDurability(st.optInt("swordV", -1), st.optInt("swordM", -1));
                    hudBow.set(st.optString("bowA", ""), bw, "");
                    hudBow.setDurability(st.optInt("bowV", -1), st.optInt("bowM", -1));
                    hudShield.set(st.optString("shieldA", ""), sh, "");
                    hudShield.setDurability(st.optInt("shieldV", -1), st.optInt("shieldM", -1));
                    int hav = st.optInt("arrowsV", -1);
                    hudArrows.set(st.optString("arrowsA", ""), ar, hav >= 0 ? String.valueOf(hav) : "");
                    tileWeapon.set(st.optString("swordA", ""), sw, "");
                    tileWeapon.setDurability(st.optInt("swordV", -1), st.optInt("swordM", -1));
                    tileBow.set(st.optString("bowA", ""), bw, "");
                    tileBow.setDurability(st.optInt("bowV", -1), st.optInt("bowM", -1));
                    tileShield.set(st.optString("shieldA", ""), sh, "");
                    tileShield.setDurability(st.optInt("shieldV", -1), st.optInt("shieldM", -1));
                    int av = st.optInt("arrowsV", -1);
                    tileArrows.set(st.optString("arrowsA", ""), ar, av >= 0 ? String.valueOf(av) : "");
                }

                setTextIfChanged(statusPerfText, String.format(Locale.ROOT,
                        "%.1f / %s FPS · GPU %.2f ms · %.1f°C · %.2f W · Headroom %.2f · %s",
                        fps, targetLbl, gpuMs, battTemp, watts, headroom, thStr));
                setTextIfChanged(statusDriverText, "Driver: " + gpu);
                setTextIfChanged(statusDiagText, st.optString("diag", ""));

                styleToggle(sBtn30, fpsMode == 1);
                styleToggle(sBtn40, fpsMode == 4);
                styleToggle(sBtn60, fpsMode == 2);
                styleToggle(sBtnHud, curShowFps);
                styleToggle(sBtnShadows, curShadows);
                styleToggle(sBtnThermal, curThermalCap);

                int camPct = (int) Math.round(st.optDouble("camSens", 1.0) * 100.0);
                curCamCurve = st.optInt("camCurve", 0);
                styleToggle(cBtn100, camPct == 100);
                styleToggle(cBtn150, camPct == 150);
                styleToggle(cBtn200, camPct == 200);
                styleToggle(cBtn300, camPct == 300);
                setTextIfChanged(cBtnCurve, curCamCurve == 2 ? "Curve: Linear" : curCamCurve == 1 ? "Curve: Fast" : "Curve: Stock");
                styleToggle(cBtnCurve, curCamCurve != 0);

                if (activePage == PAGE_INV && (invPollTick++ % 4 == 0)) refreshInventory(false);
            } catch (Throwable ignored) { }
        }

        private void clearGear() {
            if (hudWeapon != null) {
                hudWeapon.set("", "", "");
                hudBow.set("", "", "");
                hudShield.set("", "", "");
                hudArrows.set("", "", "");
            }
            tileWeapon.set("", "", "");
            tileBow.set("", "", "");
            tileShield.set("", "", "");
            tileArrows.set("", "", "");
        }

        private static String durabilityText(int v) {
            if (v <= 0) return "";
            return String.valueOf(Math.max(1, (v + 50) / 100));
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
                case 0: return "Remote Bomb ●";
                case 1: return "Remote Bomb ■";
                case 2: return "Magnesis";
                case 3: return "Stasis";
                case 4: return "Cryonis";
                case 5: return "Camera";
                case 6: return "Master Cycle Zero";
                case 7: return "amiibo";
                default: return "--";
            }
        }

        // ------------------------------------------------------------------ widgets

        /**
         * Durability meter: fill = current / when-new. Unknown maximum: the bar is drawn full-width at a neutral color
         * with a notch, never a made-up fraction. Over the maximum (a "Durability up" bonus) it shows full.
         */
        private final class DurabilityBar extends View {
            private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG), fg = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF r = new RectF();
            private int v = -1, max = -1;

            DurabilityBar(Context c) {
                super(c);
                bg.setColor(0xCC05080B);
            }

            void set(int value, int maxValue) {
                if (value == v && maxValue == max) return;
                v = value;
                max = maxValue;
                invalidate();
            }

            @Override
            protected void onDraw(Canvas c) {
                float w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0 || v < 0) return;
                float rad = h / 2f;
                r.set(0, 0, w, h);
                c.drawRoundRect(r, rad, rad, bg);
                float frac;
                int color;
                if (max > 0) {
                    frac = Math.max(0f, Math.min(1f, v / (float) max));
                    color = frac > 0.5f ? 0xFF5BD46A : frac > 0.25f ? 0xFFF2C14E : 0xFFE5484D;
                } else {
                    frac = v > 0 ? 1f : 0f;
                    color = 0xFF8FA2B2;
                }
                if (frac <= 0f) return;
                fg.setColor(color);
                float inset = Math.max(1f, h * 0.18f);
                r.set(inset, inset, inset + (w - 2 * inset) * frac, h - inset);
                c.drawRoundRect(r, rad, rad, fg);
            }
        }

        /** Equipped-gear tile: icon, value (durability or count) and a name that wraps instead of being cut. */
        private final class GearTile {
            final FrameLayout root;
            final ImageView icon;
            final TextView value, name, fallback;
            DurabilityBar meter;
            String actor = "";

            /** Weapon / bow / shield: a durability meter instead of a number. */
            void setDurability(int v, int max) {
                if (v < 0 || actor.isEmpty()) {
                    meter.setVisibility(View.GONE);
                    return;
                }
                meter.setVisibility(View.VISIBLE);
                meter.set(v, max);
                setTextIfChanged(value, "");
                value.setVisibility(View.GONE);
            }

            GearTile(String label, Runnable onClick) {
                root = new FrameLayout(getContext());
                root.setPadding(dp(6), dp(6), dp(6), dp(6));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(P_PANEL);
                bg.setCornerRadius(dp(4));
                bg.setStroke(dp(1), P_STROKE);
                root.setBackground(bg);
                root.setOnClickListener(v -> onClick.run());

                View bar = new View(getContext());
                bar.setBackgroundColor(0xFFE8DDA8);
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP);
                blp.setMargins(dp(6), dp(2), dp(6), 0);
                root.addView(bar, blp);

                fallback = makeText(13f, TEXT_MUTED);
                fallback.setTypeface(faceItalic);
                fallback.setGravity(Gravity.CENTER);
                fallback.setText(label);
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
                flp.setMargins(0, dp(8), 0, dp(40));
                root.addView(fallback, flp);

                icon = new ImageView(getContext());
                icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
                ilp.setMargins(dp(4), dp(10), dp(4), dp(42));
                root.addView(icon, ilp);

                LinearLayout bottom = new LinearLayout(getContext());
                bottom.setOrientation(LinearLayout.VERTICAL);
                bottom.setGravity(Gravity.CENTER_HORIZONTAL);
                value = makeText(20f, 0xFFFFFFFF);
                value.setTypeface(faceItalic);
                value.setGravity(Gravity.CENTER);
                value.setSingleLine(true);
                name = makeText(11f, P_CREAM);
                name.setTypeface(faceItalic);
                name.setGravity(Gravity.CENTER);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.END);
                meter = new DurabilityBar(getContext());
                meter.setVisibility(View.GONE);
                bottom.addView(value, fillWidth());
                bottom.addView(meter, fillWidthHeightMargin(dp(7), dp(4), dp(2), dp(4), dp(3)));
                bottom.addView(name, fillWidth());
                root.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            }

            void set(String actorId, String displayName, String val) {
                String a = actorId != null ? actorId : "";
                if (!a.equals(actor)) {
                    actor = a;
                    fallback.setTag("fb:" + a);
                    if (a.isEmpty()) {
                        icon.setTag(null);
                        icon.setImageDrawable(null);
                        fallback.setVisibility(View.VISIBLE);
                    } else {
                        bindItemIcon(a, icon, fallback);
                    }
                }
                value.setVisibility(View.VISIBLE);
                setTextIfChanged(value, val);
                setTextIfChanged(name, displayName == null ? "" : displayName);
            }
        }

        /** Dark panel with a blue bar down one edge, like the game's own item card. */
        private Drawable blueEdgePanel(boolean left) {
            GradientDrawable panel = new GradientDrawable();
            panel.setColor(P_PANEL);
            panel.setCornerRadius(dp(3));
            ColorDrawable edge = new ColorDrawable(P_BLUE);
            LayerDrawable ld = new LayerDrawable(new Drawable[]{panel, edge});
            ld.setLayerWidth(1, dp(4));
            ld.setLayerGravity(1, (left ? Gravity.START : Gravity.END) | Gravity.FILL_VERTICAL);
            return ld;
        }

        private TextView makeHeader(String text) {
            TextView t = makeText(16f, 0xFF7FC4FF);
            t.setTypeface(faceItalic);
            t.setText(text);
            return t;
        }

        private LinearLayout makeCardBox() {
            LinearLayout box = new LinearLayout(getContext());
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(12), dp(10), dp(12), dp(10));
            styleBox(box, P_PANEL, P_STROKE, dp(4));
            return box;
        }

        private TextView makeText(float sp, int color) {
            TextView tv = new TextView(getContext());
            tv.setTextColor(color);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            tv.setIncludeFontPadding(true);
            return tv;
        }

        /** Big command-bar button: dark panel, cream italic label that shrinks to fit rather than being cut off. */
        private TextView makeCmdButton(String label, Runnable onClick) {
            TextView b = makeText(22f, P_CREAM);
            b.setText(label);
            b.setTypeface(faceItalic);
            b.setGravity(Gravity.CENTER);
            b.setMaxLines(1);
            b.setPadding(dp(6), dp(2), dp(6), dp(2));
            b.setAutoSizeTextTypeUniformWithConfiguration(11, 24, 1, TypedValue.COMPLEX_UNIT_SP);
            b.setBackground(cmdBackground());
            b.setClickable(true);
            b.setFocusable(false);
            b.setOnClickListener(v -> onClick.run());
            return b;
        }

        private StateListDrawable cmdBackground() {
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(P_BAR);
            normal.setCornerRadius(dp(3));
            normal.setStroke(dp(2), 0xFF3A3F33);
            GradientDrawable pressed = new GradientDrawable();
            pressed.setColor(0xFF1C2A3A);
            pressed.setCornerRadius(dp(3));
            pressed.setStroke(dp(2), P_BLUE);
            StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_pressed}, pressed);
            s.addState(new int[]{}, normal);
            return s;
        }

        private TextView makeToggle(String label, Runnable onClick) {
            TextView b = makeText(15f, P_CREAM);
            b.setText(label);
            b.setTypeface(faceItalic);
            b.setGravity(Gravity.CENTER);
            b.setMaxLines(2);
            b.setMinHeight(dp(48));
            b.setPadding(dp(4), dp(6), dp(4), dp(6));
            b.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP);
            b.setClickable(true);
            b.setOnClickListener(v -> onClick.run());
            styleToggle(b, false);
            return b;
        }

        private void styleToggle(TextView b, boolean active) {
            if (b == null) return;
            Object prev = b.getTag();
            if (prev instanceof Boolean && (Boolean) prev == active) return;
            b.setTag(active);
            GradientDrawable g = new GradientDrawable();
            g.setColor(active ? P_PANEL_HI : P_BAR);
            g.setCornerRadius(dp(3));
            g.setStroke(dp(2), active ? P_BLUE : 0xFF3A3F33);
            b.setBackground(g);
            b.setTextColor(active ? 0xFF7FC4FF : P_CREAM);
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

        private static LinearLayout.LayoutParams fillWidth() {
            return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private static LinearLayout.LayoutParams fillWidthMargin(int l, int t, int r, int b) {
            LinearLayout.LayoutParams lp = fillWidth();
            lp.setMargins(l, t, r, b);
            return lp;
        }

        private static LinearLayout.LayoutParams fillWidthHeightMargin(int height, int l, int t, int r, int b) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
            lp.setMargins(l, t, r, b);
            return lp;
        }

        private void addWeighted(LinearLayout row, View... children) {
            for (int i = 0; i < children.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) lp.setMarginStart(dp(6));
                row.addView(children[i], lp);
            }
        }
    }
}
