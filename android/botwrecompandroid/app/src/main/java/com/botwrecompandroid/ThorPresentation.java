package com.botwrecompandroid;

import android.app.Presentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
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
 * Dual-screen companion controller & Sheikah Slate telemetry dashboard for AYN Thor's bottom 1240x1080 display.
 * Uses FLAG_NOT_FOCUSABLE on the Presentation window so touching the bottom screen never steals gamepad focus
 * from SDLActivity on the primary top display.
 */
final class ThorPresentation implements DisplayManager.DisplayListener {
    private static final String TAG = "ThorPresentation";

    // Palette matched to BOTW's in-game Pause Menu (dark charcoal-slate + champagne-ivory highlights, Sheikah cyan for runes/equipped).
    private static final int BG_ROOT = 0xFF0E1013;
    private static final int BG_CARD = 0xFF16191E;
    private static final int BG_CARD_ALT = 0xFF1D2128;
    private static final int CYAN = 0xFF47C5F6;
    private static final int CYAN_DIM = 0xFF343842;
    private static final int BORDER_ACTIVE = 0xFFE8D08C;
    private static final int GOLD = 0xFFE8D08C;
    private static final int TEXT_PRIMARY = 0xFFF3EFE2;
    private static final int TEXT_MUTED = 0xFF9EA2AB;
    private static final int GREEN = 0xFF6CD992;
    private static final int AMBER = 0xFFEAB354;
    private static final int RED = 0xFFE66D6D;

    private static native String nativeCompanionState();
    private static native void nativeQuickAction(int action, int value);
    private static native int[] nativeMapTile(int col, int row, int maxDim);
    private static native int[] nativeMapTowerRegions(int dim);
    private static native int[] nativeItemIcon(String actor);
    private static native String nativeInventoryState();
    private static native int nativeUseItem(int action, int param);

    private static final int USE_SELECT_RUNE = 1;
    private static final int USE_ACTIVATE_RUNE = 2;
    private static final int USE_ACTIVE_RUNE_L = 3;
    private static final int USE_EQUIP_SLOT = 4;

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
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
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
     * Interactive 2D Sheikah Slate map for Hyrule MainField coordinates (x, z in [-5000, 5000]).
     * Decodes real MapTex1_<Col>-<Row>.sbmaptex tiles from user's RomFS on demand and renders crisp
     * Sheikah Slate markers, FOV cone, trail, 1-finger pan, and pinch zoom without taking focus.
     */
    private static final class HyruleMapView extends View {
        private static final float WORLD_HALF_W = 5000f;
        private static final float WORLD_HALF_H = 5000f;
        private static final int GRID_N = 10;
        private static final int REGION_DIM = 128;
        private static final int OVERVIEW_TILE_PX = 128;
        private static final int TRAIL_CAP = 180;

        private static final class Landmark {
            final String name;
            final float x, z;
            final int kind; // 0 = town/region, 1 = tower, 2 = castle

            Landmark(String name, float x, float z, int kind) {
                this.name = name;
                this.x = x;
                this.z = z;
                this.kind = kind;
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

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint tileScrimPaint = new Paint();
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint majorGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint slateCornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fogPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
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
        private final Paint playerGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path playerPath = new Path();
        private final Path towerPath = new Path();
        private final Path trailPath = new Path();
        private final Rect srcRect = new Rect();
        private final RectF dstRect = new RectF();
        private final RectF coneRect = new RectF();

        private final float[] trailX = new float[TRAIL_CAP];
        private final float[] trailZ = new float[TRAIL_CAP];
        private int trailHead = 0;
        private int trailCount = 0;

        private float camX = -950f;
        private float camZ = 1950f;
        private float zoom = 1.6f; // 1.0 = whole Hyrule, up to 8.5
        private boolean followPlayer = true;

        private boolean inGame;
        private boolean worldReady;
        private String mapName = "";
        private float playerX, playerY, playerZ;
        private float headingDeg;
        private boolean hasHeading;
        private int towersMask = -1;
        private int fogTowersMask = -2;
        private volatile int[] regionGrid;
        private Bitmap fogBitmap;

        private final ExecutorService tileExec = Executors.newSingleThreadExecutor();
        private final Handler mainUi = new Handler(Looper.getMainLooper());
        private final Bitmap[][] overviewTiles = new Bitmap[GRID_N][GRID_N];
        private boolean overviewRequested = false;
        private final LruCache<Integer, Bitmap> hiTiles = new LruCache<>(24);
        private final Set<Integer> pendingTiles = Collections.synchronizedSet(new HashSet<>());
        private volatile boolean destroyed = false;

        private final ScaleGestureDetector scaleDetector;
        private float lastTouchX, lastTouchY;
        private boolean dragging;
        private Runnable onModeChanged;

        HyruleMapView(Context ctx) {
            super(ctx);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            bgPaint.setColor(0xFF07111B);
            tileScrimPaint.setColor(0x1604101A);
            gridPaint.setColor(0x1843C6F7);
            gridPaint.setStrokeWidth(1f);
            majorGridPaint.setColor(0x3643C6F7);
            majorGridPaint.setStrokeWidth(1.5f);
            majorGridPaint.setPathEffect(new DashPathEffect(new float[]{6f, 6f}, 0f));

            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0x6643C6F7);

            slateCornerPaint.setStyle(Paint.Style.STROKE);
            slateCornerPaint.setStrokeWidth(3f);
            slateCornerPaint.setColor(0xAA43C6F7);

            towerGlowPaint.setStyle(Paint.Style.STROKE);
            towerGlowPaint.setStrokeWidth(2f);
            towerGlowPaint.setColor(0x8833D6FF);

            towerPaint.setStyle(Paint.Style.FILL);
            towerPaint.setColor(0xFF33D6FF);

            towerLockedPaint.setStyle(Paint.Style.STROKE);
            towerLockedPaint.setStrokeWidth(2f);
            towerLockedPaint.setColor(0x99E0B050);

            townPaint.setStyle(Paint.Style.STROKE);
            townPaint.setStrokeWidth(2.2f);
            townPaint.setColor(0xFFE7C573);

            castlePaint.setStyle(Paint.Style.STROKE);
            castlePaint.setStrokeWidth(2.6f);
            castlePaint.setColor(0xFFF06A6A);

            labelShadowPaint.setColor(0xDD040B12);
            labelShadowPaint.setTextSize(19f);
            labelShadowPaint.setTextAlign(Paint.Align.CENTER);
            labelShadowPaint.setTypeface(Typeface.DEFAULT_BOLD);

            labelPaint.setColor(0xFFE3F5FC);
            labelPaint.setTextSize(19f);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setTypeface(Typeface.DEFAULT_BOLD);

            trailPaint.setStyle(Paint.Style.STROKE);
            trailPaint.setStrokeWidth(3f);
            trailPaint.setColor(0x9933D6FF);
            trailPaint.setStrokeCap(Paint.Cap.ROUND);
            trailPaint.setStrokeJoin(Paint.Join.ROUND);

            conePaint.setStyle(Paint.Style.FILL);
            conePaint.setColor(0x3633D6FF);

            playerGlow.setStyle(Paint.Style.FILL);
            playerGlow.setColor(0x3033D6FF);

            playerOutlinePaint.setStyle(Paint.Style.STROKE);
            playerOutlinePaint.setStrokeWidth(3.5f);
            playerOutlinePaint.setStrokeJoin(Paint.Join.ROUND);
            playerOutlinePaint.setColor(0xFF08131C);

            playerPaint.setStyle(Paint.Style.FILL);
            playerPaint.setColor(0xFFF5D77F);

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
            startOverviewDecode();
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

        private void startOverviewDecode() {
            if (overviewRequested || destroyed) return;
            overviewRequested = true;
            tileExec.execute(() -> {
                if (!destroyed) {
                    try {
                        int[] reg = nativeMapTowerRegions(REGION_DIM);
                        if (reg != null && reg.length == REGION_DIM * REGION_DIM) {
                            mainUi.post(() -> {
                                if (destroyed) return;
                                regionGrid = reg;
                                fogTowersMask = -2;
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
                            raw = nativeMapTile(c, r, OVERVIEW_TILE_PX);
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
                             double x, double y, double z, double hdg, boolean hasH, int towers) {
            float fx = (float) x, fy = (float) y, fz = (float) z;
            float fh = hasH ? (float) hdg : this.headingDeg;
            boolean effHasH = this.hasHeading || hasH;
            int nextTowers = (inGame && worldReady && towers >= 0) ? (towers & 0x7FFF) : -1;
            boolean towersChanged = this.towersMask != nextTowers;
            boolean dirty = this.inGame != inGame || this.worldReady != worldReady || towersChanged
                    || !TextUtils.equals(this.mapName, map)
                    || Math.abs(this.playerX - fx) > 0.5f || Math.abs(this.playerZ - fz) > 0.5f
                    || (effHasH && Math.abs(this.headingDeg - fh) > 1.0f);
            this.inGame = inGame;
            this.worldReady = worldReady;
            this.towersMask = nextTowers;
            if (towersChanged) rebuildFogBitmap();
            this.mapName = map != null ? map : "";
            this.playerX = fx;
            this.playerY = fy;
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
                        // Teleport / shrine warp resets breadcrumb line
                        trailCount = 0;
                        trailHead = 0;
                        dirty = true;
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
            if (dirty) invalidate();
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

        private boolean isRegionLit(float wx, float wz) {
            int mask = towersMask;
            int[] grid = regionGrid;
            if (mask < 0 || grid == null) return true;
            if (mask == 0x7FFF) return true;
            int ix = Math.max(0, Math.min(REGION_DIM - 1, (int) ((wx + WORLD_HALF_W) / (WORLD_HALF_W * 2f) * REGION_DIM)));
            int iz = Math.max(0, Math.min(REGION_DIM - 1, (int) ((wz + WORLD_HALF_H) / (WORLD_HALF_H * 2f) * REGION_DIM)));
            int rid = grid[iz * REGION_DIM + ix];
            return rid >= 0 && rid < 15 && ((mask & (1 << rid)) != 0);
        }

        private void rebuildFogBitmap() {
            int[] grid = regionGrid;
            int mask = towersMask;
            if (grid == null || mask < 0 || mask == 0x7FFF) {
                fogTowersMask = mask;
                return;
            }
            if (fogTowersMask == mask && fogBitmap != null && !fogBitmap.isRecycled()) return;
            fogTowersMask = mask;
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
                    px[row + x] = edge ? 0xD80C3E58 : 0xEC060D15;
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

            // Hyrule world bounds box [-5000, 5000]
            float bx0 = cx + (-WORLD_HALF_W - camX) * scale;
            float bx1 = cx + (WORLD_HALF_W - camX) * scale;
            float bz0 = cy + (-WORLD_HALF_H - camZ) * scale;
            float bz1 = cy + (WORLD_HALF_H - camZ) * scale;

            // 1) In-game Sheikah Slate topographic terrain layer (MapTex1_A-0 .. J-9)
            c.save();
            c.clipRect(0f, 0f, w, h);
            float tileWorld = 1000f;
            int c0 = Math.max(0, (int) Math.floor((-cx / scale + camX + WORLD_HALF_W) / tileWorld));
            int c1 = Math.min(GRID_N - 1, (int) Math.floor((cx / scale + camX + WORLD_HALF_W) / tileWorld));
            int r0 = Math.max(0, (int) Math.floor((-cy / scale + camZ + WORLD_HALF_H) / tileWorld));
            int r1 = Math.min(GRID_N - 1, (int) Math.floor((cy / scale + camZ + WORLD_HALF_H) / tileWorld));
            boolean wantHi = zoom >= 1.65f;
            for (int r = r0; r <= r1; r++) {
                for (int col = c0; col <= c1; col++) {
                    Bitmap tile = wantHi ? hiTiles.get((col << 8) | r) : null;
                    if (tile == null || tile.isRecycled()) {
                        tile = overviewTiles[col][r];
                        if (wantHi) requestHiTile(col, r);
                    }
                    if (tile != null && !tile.isRecycled()) {
                        float tx0 = cx + (-WORLD_HALF_W + col * tileWorld - camX) * scale;
                        float tz0 = cy + (-WORLD_HALF_H + r * tileWorld - camZ) * scale;
                        float tx1 = cx + (-WORLD_HALF_W + (col + 1) * tileWorld - camX) * scale;
                        float tz1 = cy + (-WORLD_HALF_H + (r + 1) * tileWorld - camZ) * scale;
                        srcRect.set(0, 0, tile.getWidth(), tile.getHeight());
                        dstRect.set(tx0, tz0, tx1, tz1);
                        c.drawBitmap(tile, srcRect, dstRect, tilePaint);
                    }
                }
            }
            c.drawRect(bx0, bz0, bx1, bz1, tileScrimPaint);
            if (towersMask >= 0 && towersMask != 0x7FFF && fogBitmap != null && !fogBitmap.isRecycled()) {
                srcRect.set(0, 0, REGION_DIM, REGION_DIM);
                dstRect.set(bx0, bz0, bx1, bz1);
                c.drawBitmap(fogBitmap, srcRect, dstRect, fogPaint);
            }
            c.restore();

            // 2) Subtle Sheikah blueprint grid lines & region border
            for (int m = -5000; m <= 5000; m += 1000) {
                float sx = cx + (m - camX) * scale;
                if (sx >= 0 && sx <= w) c.drawLine(sx, Math.max(0, bz0), sx, Math.min(h, bz1), m == 0 ? majorGridPaint : gridPaint);
                float sz = cy + (m - camZ) * scale;
                if (sz >= 0 && sz <= h) c.drawLine(Math.max(0, bx0), sz, Math.min(w, bx1), sz, m == 0 ? majorGridPaint : gridPaint);
            }
            c.drawRect(bx0, bz0, bx1, bz1, borderPaint);

            // 3) Sheikah Towers, Towns & Castle
            boolean showAllLabels = zoom >= 1.25f;
            for (Landmark lm : LANDMARKS) {
                float sx = cx + (lm.x - camX) * scale;
                float sy = cy + (lm.z - camZ) * scale;
                if (sx < -60 || sx > w + 60 || sy < -40 || sy > h + 40) continue;
                boolean lit = isRegionLit(lm.x, lm.z);
                if (lm.kind == 1) {
                    float d = 8.5f, g = 13f;
                    if (lit) {
                        towerPath.reset();
                        towerPath.moveTo(sx, sy - g);
                        towerPath.lineTo(sx + g, sy);
                        towerPath.lineTo(sx, sy + g);
                        towerPath.lineTo(sx - g, sy);
                        towerPath.close();
                        c.drawPath(towerPath, towerGlowPaint);
                        towerPath.reset();
                        towerPath.moveTo(sx, sy - d);
                        towerPath.lineTo(sx + d, sy);
                        towerPath.lineTo(sx, sy + d);
                        towerPath.lineTo(sx - d, sy);
                        towerPath.close();
                        c.drawPath(towerPath, towerPaint);
                    } else {
                        towerPath.reset();
                        towerPath.moveTo(sx, sy - d);
                        towerPath.lineTo(sx + d, sy);
                        towerPath.lineTo(sx, sy + d);
                        towerPath.lineTo(sx - d, sy);
                        towerPath.close();
                        c.drawPath(towerPath, towerLockedPaint);
                    }
                    if (showAllLabels && (lit || zoom >= 2.2f)) {
                        c.drawText(lm.name, sx + 1f, sy + 27f, labelShadowPaint);
                        c.drawText(lm.name, sx, sy + 26f, labelPaint);
                    }
                } else if (lm.kind == 2) {
                    c.drawCircle(sx, sy, 9f, castlePaint);
                    c.drawCircle(sx, sy, 3.5f, playerPaint);
                    c.drawText(lm.name, sx + 1f, sy + 27f, labelShadowPaint);
                    c.drawText(lm.name, sx, sy + 26f, labelPaint);
                } else if (lit) {
                    c.drawCircle(sx, sy, 6f, townPaint);
                    c.drawText(lm.name, sx + 1f, sy + 27f, labelShadowPaint);
                    c.drawText(lm.name, sx, sy + 26f, labelPaint);
                }
            }

            // 4) Hero's Path breadcrumb trail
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

            // 5) Link arrow & Sheikah FOV cone
            boolean onMainField = worldReady && ("MainField".equals(mapName) || mapName.isEmpty());
            if (onMainField) {
                float px = cx + (playerX - camX) * scale;
                float py = cy + (playerZ - camZ) * scale;
                c.drawCircle(px, py, 24f, playerGlow);
                if (hasHeading) {
                    float coneR = 46f;
                    coneRect.set(px - coneR, py - coneR, px + coneR, py + coneR);
                    c.drawArc(coneRect, headingDeg - 90f - 26f, 52f, true, conePaint);
                }

                c.save();
                c.translate(px, py);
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
            } else {
                String msg = !inGame ? "Launch BOTW to stream live Hyrule position"
                        : !worldReady ? "Loading world telemetry..."
                        : ("Interior / Dungeon: " + mapName);
                c.drawText(msg, cx + 1f, cy + 1f, labelShadowPaint);
                c.drawText(msg, cx, cy, statusPaint);
            }

            // 6) Sheikah Slate corner brackets
            float pad = 8f, len = 20f;
            c.drawLine(pad, pad, pad + len, pad, slateCornerPaint);
            c.drawLine(pad, pad, pad, pad + len, slateCornerPaint);
            c.drawLine(w - pad - len, pad, w - pad, pad, slateCornerPaint);
            c.drawLine(w - pad, pad, w - pad, pad + len, slateCornerPaint);
            c.drawLine(pad, h - pad, pad + len, h - pad, slateCornerPaint);
            c.drawLine(pad, h - pad - len, pad, h - pad, slateCornerPaint);
            c.drawLine(w - pad - len, h - pad, w - pad, h - pad, slateCornerPaint);
            c.drawLine(w - pad, h - pad - len, w - pad, h - pad, slateCornerPaint);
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
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            bg.setColor(0xFF111418);
            grid.setColor(0x283A3F4A);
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
        private static final String PREFS_NAME = "thor_companion";
        private static final String KEY_TAB = "active_tab";
        private static final String KEY_MAP_FULL = "map_fullscreen";

        private SharedPreferences prefs;
        private int activeTab = 0; // 0 Slate, 1 Map Only, 2 Inventory, 3 Perf & Controls
        private boolean mapFullscreen = false;

        private LinearLayout rootLayout, topBar, tabRow;
        private TextView topStatsBadge, topBatteryBadge, mapHudBadge;
        private Button tabSlateBtn, tabMapBtn, tabInvBtn, tabPerfBtn, headerMenuBtn;
        private LinearLayout pageSlate, slateRightCol, pageInv, pagePerf;
        private FrameLayout mapCard;

        // Tab 0 & Tab 1 shared map + Tab 0 side column
        private HyruleMapView mapView;
        private Button btnFollow, btnZoomIn, btnZoomOut, btnMapFullscreen;
        private CompassView compass;
        private TextView worldText, runeText, gearText, quickStatusText;
        private Button qBtn30, qBtn40, qBtn60, qBtnHud, slateUseRuneBtn;

        // Tab 2: Inventory
        private static final String[] INV_CATS = {"Weapons", "Bows", "Shields", "Armor", "Materials", "Food", "Key"};
        private int activeInvCat = 0;
        private final Button[] invCatBtns = new Button[INV_CATS.length];
        private LinearLayout invRuneStrip, invGridHost;
        private ScrollView invScroll;
        private TextView invStatusText, invDetailName, invDetailMeta;
        private Button invActionBtn;
        private String lastInvJson = "";
        private int selectedInvSlot = -1;
        private String selectedInvActor = "";
        private InvItem currentDetailItem;
        private String invActionNote = "";
        private long invActionNoteUntilMs = 0L;
        private int invPollTick = 0;
        private final List<InvItem> invItems = new ArrayList<>();
        private int invActiveRune = -1;
        private int invRunesOwned = 0xFF;
        private final ExecutorService invStateExec = Executors.newSingleThreadExecutor();
        private final ExecutorService invIconExec = Executors.newFixedThreadPool(2);
        private final LruCache<String, Bitmap> invIconCache = new LruCache<>(160);
        private final Set<String> invIconPending = Collections.synchronizedSet(new HashSet<>());
        private final Set<String> invIconFailed = Collections.synchronizedSet(new HashSet<>());
        private volatile boolean invInFlight = false;
        private volatile boolean presStopped = false;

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
                this.name = name;
            }
        }

        // Tab 3: System & Camera
        private FrameHistoryView frameHist;
        private TextView perfDetailText, driverText;
        private Button pBtnAuto, pBtn20, pBtn30, pBtn40, pBtn60;
        private Button pBtnHud, pBtnShadows, pBtnThermal, pBtnMenu;
        private Button cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve;
        private int curCamCurve = 0;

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

            prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int savedTab = prefs.getInt(KEY_TAB, 0);
            mapFullscreen = prefs.getBoolean(KEY_MAP_FULL, false);

            rootLayout = new LinearLayout(getContext());
            rootLayout.setOrientation(LinearLayout.VERTICAL);
            rootLayout.setBackgroundColor(BG_ROOT);
            rootLayout.setPadding(20, 16, 20, 16);

            // Top persistent Sheikah header bar
            topBar = new LinearLayout(getContext());
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(getContext());
            title.setText("◆ SHEIKAH SLATE");
            title.setTextColor(GOLD);
            title.setTextSize(14f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            topBar.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            topStatsBadge = makeCardText(13f, TEXT_PRIMARY);
            topStatsBadge.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            slp.setMarginStart(16);
            topBar.addView(topStatsBadge, slp);

            topBatteryBadge = makeCardText(12f, TEXT_MUTED);
            topBatteryBadge.setGravity(Gravity.END);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginEnd(12);
            topBar.addView(topBatteryBadge, blp);

            headerMenuBtn = makeBtn("Menu", () -> safeAction(5, 0));
            headerMenuBtn.setPadding(18, 7, 18, 7);
            topBar.addView(headerMenuBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rootLayout.addView(topBar, lpMargin(0, 0, 0, 8));

            // Tab switcher row (BOTW pause-menu horizontal underline tabs)
            tabRow = new LinearLayout(getContext());
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabRow.setBackgroundColor(BG_CARD);
            tabSlateBtn = makeBtn("Slate", () -> switchTab(0));
            tabMapBtn = makeBtn("Map Only", () -> switchTab(1));
            tabInvBtn = makeBtn("Inventory", () -> switchTab(2));
            tabPerfBtn = makeBtn("System", () -> switchTab(3));
            addWeighted(tabRow, tabSlateBtn, tabMapBtn, tabInvBtn, tabPerfBtn);
            rootLayout.addView(tabRow, lpMargin(0, 0, 0, 10));

            // Content host
            FrameLayout pages = new FrameLayout(getContext());
            pageSlate = buildSlatePage();
            pageInv = buildInventoryPage();
            pagePerf = buildPerfPage();
            pages.addView(pageSlate, matchParent());
            pages.addView(pageInv, matchParent());
            pages.addView(pagePerf, matchParent());
            rootLayout.addView(pages, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            setContentView(rootLayout);
            switchTab(savedTab >= 0 && savedTab <= 3 ? savedTab : 0);
            refresh();
        }

        @Override
        protected void onStop() {
            presStopped = true;
            invStateExec.shutdownNow();
            invIconExec.shutdownNow();
            invIconCache.evictAll();
            if (mapView != null) mapView.destroy();
            super.onStop();
        }

        private LinearLayout buildSlatePage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.HORIZONTAL);
            page.setWeightSum(1f);

            // Left (or full screen in Map Only tab): Interactive Hyrule Radar Map with overlay controls
            mapCard = new FrameLayout(getContext());
            styleBox(mapCard, BG_CARD, CYAN_DIM, 6f);
            mapCard.setPadding(8, 8, 8, 8);

            mapView = new HyruleMapView(getContext());
            mapView.setOnModeChanged(() -> ui.post(this::updateMapFollowButton));
            mapCard.addView(mapView, matchParent());

            mapHudBadge = makeCardText(12f, TEXT_PRIMARY);
            mapHudBadge.setPadding(12, 7, 12, 7);
            styleBox(mapHudBadge, 0xCC111418, CYAN_DIM, 4f);
            FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            hlp.setMargins(10, 10, 10, 10);
            mapCard.addView(mapHudBadge, hlp);

            btnMapFullscreen = makeBtn("Hide Bar", () -> {
                mapFullscreen = !mapFullscreen;
                if (prefs != null) prefs.edit().putBoolean(KEY_MAP_FULL, mapFullscreen).apply();
                applyMapLayout();
            });
            FrameLayout.LayoutParams fblp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            fblp.setMargins(10, 10, 10, 10);
            mapCard.addView(btnMapFullscreen, fblp);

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
            slateRightCol = new LinearLayout(getContext());
            LinearLayout right = slateRightCol;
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
            LinearLayout runeRow = new LinearLayout(getContext());
            runeRow.setOrientation(LinearLayout.HORIZONTAL);
            runeRow.setGravity(Gravity.CENTER_VERTICAL);
            runeText = makeCardText(14f, GOLD);
            runeText.setTypeface(Typeface.DEFAULT_BOLD);
            runeText.setSingleLine(true);
            runeText.setEllipsize(TextUtils.TruncateAt.END);
            runeRow.addView(runeText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            slateUseRuneBtn = makeBtn("Use (L)", () -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
            slateUseRuneBtn.setTextSize(11f);
            slateUseRuneBtn.setPadding(14, 6, 14, 6);
            LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            srlp.setMarginStart(8);
            runeRow.addView(slateUseRuneBtn, srlp);
            gearText = makeCardText(13f, TEXT_MUTED);
            gearCol.addView(runeRow);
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

        private LinearLayout buildInventoryPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            LinearLayout catRow = new LinearLayout(getContext());
            catRow.setOrientation(LinearLayout.HORIZONTAL);
            catRow.setBackgroundColor(BG_CARD);
            for (int i = 0; i < INV_CATS.length; i++) {
                final int catIdx = i;
                invCatBtns[i] = makeBtn(INV_CATS[i], () -> selectInvCategory(catIdx));
                invCatBtns[i].setTextSize(12f);
                invCatBtns[i].setPadding(4, 9, 4, 9);
                invCatBtns[i].setFocusable(false);
                invCatBtns[i].setFocusableInTouchMode(false);
            }
            addWeighted(catRow, invCatBtns);
            page.addView(catRow, lpMargin(0, 0, 0, 8));

            invRuneStrip = new LinearLayout(getContext());
            invRuneStrip.setOrientation(LinearLayout.HORIZONTAL);
            invRuneStrip.setPadding(10, 7, 10, 7);
            styleBox(invRuneStrip, BG_CARD, CYAN_DIM, 4f);
            invRuneStrip.setVisibility(View.GONE);
            page.addView(invRuneStrip, lpMargin(0, 0, 0, 8));

            FrameLayout gridCard = new FrameLayout(getContext());
            styleBox(gridCard, BG_CARD, CYAN_DIM, 6f);
            gridCard.setPadding(12, 12, 12, 12);

            invScroll = new ScrollView(getContext());
            invScroll.setVerticalScrollBarEnabled(true);
            invScroll.setFocusable(false);
            invScroll.setFocusableInTouchMode(false);

            invGridHost = new LinearLayout(getContext());
            invGridHost.setOrientation(LinearLayout.VERTICAL);
            invScroll.addView(invGridHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            gridCard.addView(invScroll, matchParent());

            invStatusText = makeCardText(14f, TEXT_MUTED);
            invStatusText.setGravity(Gravity.CENTER);
            gridCard.addView(invStatusText, matchParent());

            page.addView(gridCard, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout detailBox = new LinearLayout(getContext());
            detailBox.setOrientation(LinearLayout.HORIZONTAL);
            detailBox.setGravity(Gravity.CENTER_VERTICAL);
            detailBox.setPadding(16, 10, 16, 10);
            styleBox(detailBox, 0xEE14171C, CYAN_DIM, 6f);

            LinearLayout detailTextCol = new LinearLayout(getContext());
            detailTextCol.setOrientation(LinearLayout.VERTICAL);
            invDetailName = makeCardText(15f, GOLD);
            invDetailName.setTypeface(Typeface.DEFAULT_BOLD);
            invDetailName.setSingleLine(true);
            invDetailName.setEllipsize(TextUtils.TruncateAt.END);
            invDetailMeta = makeCardText(12f, TEXT_MUTED);
            invDetailMeta.setSingleLine(true);
            invDetailMeta.setEllipsize(TextUtils.TruncateAt.END);
            detailTextCol.addView(invDetailName);
            detailTextCol.addView(invDetailMeta, lpMargin(0, 3, 0, 0));
            detailBox.addView(detailTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            invActionBtn = makeBtn("Equip", () -> {});
            invActionBtn.setPadding(20, 10, 20, 10);
            invActionBtn.setVisibility(View.GONE);
            LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ablp.setMarginStart(12);
            detailBox.addView(invActionBtn, ablp);
            page.addView(detailBox, lpMargin(0, 10, 0, 0));

            selectInvCategory(0);
            return page;
        }

        private void selectInvCategory(int catIdx) {
            activeInvCat = catIdx;
            for (int i = 0; i < invCatBtns.length; i++) {
                stylePauseTab(invCatBtns[i], i == activeInvCat);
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
                int dur = Math.max(1, (it.value + 50) / 100);
                return String.valueOf(dur);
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
            if ((!force && activeTab != 2) || presStopped || invInFlight) return;
            if (lastInvJson.isEmpty() && invItems.isEmpty() && invStatusText != null) {
                setTextIfChanged(invStatusText, "Loading inventory...");
                invStatusText.setVisibility(View.VISIBLE);
            }
            invInFlight = true;
            invStateExec.execute(() -> {
                String raw = null;
                try {
                    if (!presStopped) raw = nativeInventoryState();
                } catch (Throwable ignored) {
                }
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
                    invStatusText.setText("Launch BOTW to browse Link's inventory");
                } else if (!ready) {
                    invStatusText.setText("Load a save file to inspect inventory slots");
                } else {
                    invStatusText.setText("");
                }
                updateInvCategoryCounts();
                renderInventoryGrid();
            } catch (Throwable ignored) { }
        }

        private void updateInvCategoryCounts() {
            int[] counts = new int[INV_CATS.length];
            for (InvItem it : invItems) {
                for (int c = 0; c < INV_CATS.length; c++) {
                    if (itemMatchesCategory(it, c)) counts[c]++;
                }
            }
            for (int c = 0; c < INV_CATS.length; c++) {
                invCatBtns[c].setText(counts[c] > 0 ? (INV_CATS[c] + " (" + counts[c] + ")") : INV_CATS[c]);
            }
        }

        private void renderInventoryGrid() {
            if (invGridHost == null) return;
            invGridHost.removeAllViews();

            // Key Items tab displays owned Sheikah Slate runes across top (tap to select, tap active or Use (L) to activate)
            if (activeInvCat == 6 && invRuneStrip != null) {
                invRuneStrip.removeAllViews();
                invRuneStrip.setVisibility(View.VISIBLE);
                String[] shortRunes = {"Bomb ○", "Bomb □", "Magnesis", "Stasis", "Cryonis", "Camera", "Cycle", "amiibo"};
                for (int r = 0; r < shortRunes.length; r++) {
                    final int runeIdx = r;
                    final String runeLabel = shortRunes[r];
                    final boolean owned = (invRunesOwned & (1 << r)) != 0;
                    final boolean sel = (invActiveRune == r);
                    TextView pill = makeCardText(11f, sel ? 0xFFFFFFFF : owned ? TEXT_PRIMARY : 0x559EA2AB);
                    pill.setText(runeLabel);
                    pill.setGravity(Gravity.CENTER);
                    pill.setPadding(6, 7, 6, 7);
                    pill.setFocusable(false);
                    pill.setFocusableInTouchMode(false);
                    if (sel || owned) pill.setTypeface(Typeface.DEFAULT_BOLD);
                    styleBox(pill, sel ? 0xFF1A3649 : owned ? BG_CARD_ALT : 0x5512151A,
                            sel ? CYAN : owned ? CYAN_DIM : 0x33343842, 4f);
                    if (owned) {
                        pill.setOnClickListener(v -> triggerUseItem(
                                sel ? USE_ACTIVATE_RUNE : USE_SELECT_RUNE, runeIdx, runeLabel));
                    }
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    if (r > 0) lp.setMarginStart(5);
                    invRuneStrip.addView(pill, lp);
                }
                TextView useRuneBtn = makeCardText(11f, GOLD);
                useRuneBtn.setText("Use (L)");
                useRuneBtn.setGravity(Gravity.CENTER);
                useRuneBtn.setTypeface(Typeface.DEFAULT_BOLD);
                useRuneBtn.setPadding(12, 7, 12, 7);
                useRuneBtn.setFocusable(false);
                useRuneBtn.setFocusableInTouchMode(false);
                styleBox(useRuneBtn, 0xFF282D36, BORDER_ACTIVE, 4f);
                useRuneBtn.setOnClickListener(v -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
                LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ulp.setMarginStart(8);
                invRuneStrip.addView(useRuneBtn, ulp);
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
                invDetailMeta.setText(activeActionNote("Empty category"
                        + (activeInvCat == 6 ? "  ·  Tap a rune above to switch / Use (L)" : "")));
                updateEmptyInvActionBtn();
                return;
            }
            invStatusText.setVisibility(View.GONE);

            InvItem inspected = shown.get(0);
            if (selectedInvSlot >= 0) {
                for (InvItem it : shown) {
                    if (it.slot == selectedInvSlot) {
                        inspected = it;
                        break;
                    }
                }
            } else if (!selectedInvActor.isEmpty()) {
                for (InvItem it : shown) {
                    if (it.actor.equals(selectedInvActor)) {
                        inspected = it;
                        break;
                    }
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
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, 152, 1f);
                if (i % cols != 0) clp.setMarginStart(10);
                row.addView(cell, clp);
            }
            int rem = shown.size() % cols;
            if (rem != 0 && row != null) {
                for (int k = rem; k < cols; k++) {
                    View spacer = new View(getContext());
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 152, 1f);
                    slp.setMarginStart(10);
                    row.addView(spacer, slp);
                }
            }
        }

        private FrameLayout makeInvCell(InvItem it, boolean selected) {
            FrameLayout cell = new FrameLayout(getContext());
            int fill = it.equipped ? 0xFF182936 : BG_CARD_ALT;
            int stroke = selected ? BORDER_ACTIVE : it.equipped ? CYAN : 0xFF2E323B;
            styleBox(cell, fill, stroke, 4f);
            cell.setPadding(8, 8, 8, 8);
            cell.setFocusable(false);
            cell.setFocusableInTouchMode(false);
            cell.setOnClickListener(v -> {
                if (selected && (it.type == 0 || it.type == 3) && !it.equipped) {
                    triggerUseItem(USE_EQUIP_SLOT, it.slot, it.name);
                    return;
                }
                selectedInvSlot = it.slot;
                selectedInvActor = it.actor;
                updateInvDetail(it);
                renderInventoryGrid();
            });

            TextView fallback = makeCardText(11f, TEXT_MUTED);
            fallback.setText(!it.name.isEmpty() ? it.name : shortItem(it.actor));
            fallback.setGravity(Gravity.CENTER);
            cell.addView(fallback, matchParent());

            ImageView icon = new ImageView(getContext());
            icon.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            ilp.setMargins(6, 6, 6, 18);
            cell.addView(icon, ilp);
            bindItemIcon(it.actor, icon, fallback);

            if (it.equipped) {
                TextView eqTag = makeCardText(10f, 0xFF091018);
                eqTag.setText("E");
                eqTag.setTypeface(Typeface.DEFAULT_BOLD);
                eqTag.setGravity(Gravity.CENTER);
                eqTag.setPadding(6, 1, 6, 1);
                GradientDrawable eb = new GradientDrawable();
                eb.setColor(CYAN);
                eb.setCornerRadius(2f);
                eqTag.setBackground(eb);
                FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START);
                cell.addView(eqTag, elp);
            }

            String badge = invBadgeText(it);
            if (!badge.isEmpty()) {
                TextView cnt = makeCardText(11f, 0xFFFFFFFF);
                cnt.setText(badge);
                cnt.setTypeface(Typeface.DEFAULT_BOLD);
                cnt.setPadding(6, 1, 6, 1);
                GradientDrawable cb = new GradientDrawable();
                cb.setColor(0xCC0B0D10);
                cb.setStroke(1, 0xFF3E434D);
                cb.setCornerRadius(3f);
                cnt.setBackground(cb);
                FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.END);
                cell.addView(cnt, clp);
            }

            TextView nameLbl = makeCardText(10f, TEXT_PRIMARY);
            nameLbl.setText(it.name);
            nameLbl.setSingleLine(true);
            nameLbl.setEllipsize(TextUtils.TruncateAt.END);
            FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            nlp.setMarginEnd(38);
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
                    if (raw == null || raw.length < 3) {
                        invIconFailed.add(actor);
                        return;
                    }
                    int w = raw[0], h = raw[1];
                    if (w <= 0 || h <= 0 || raw.length < 2 + w * h) {
                        invIconFailed.add(actor);
                        return;
                    }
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
            if (invGridHost == null) return;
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
                        if (actor.equals(iv.getTag()) && !bmp.isRecycled()) {
                            iv.setImageBitmap(bmp);
                            cell.getChildAt(0).setVisibility(View.GONE);
                        }
                    }
                }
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
                case 1: msg = "Using " + label + "..."; break;
                case 2: msg = "Close game menu (+) before quick-swapping"; break;
                case 3: msg = "Release ZR before quick-swapping sword/shield"; break;
                case 5: msg = label + ": equip or eat from Pause (+)"; break;
                default: msg = "Load into gameplay to use " + label; break;
            }
            invActionNote = msg;
            invActionNoteUntilMs = android.os.SystemClock.uptimeMillis() + 2600L;
            if (currentDetailItem != null) {
                updateInvDetail(currentDetailItem);
            } else if (invDetailMeta != null) {
                invDetailMeta.setText(msg);
            }
            if (code == 1) {
                ui.postDelayed(() -> refreshInventory(true), 450);
                ui.postDelayed(() -> refreshInventory(true), 950);
            }
        }

        private void triggerUseItem(int action, int param, String label) {
            if (presStopped) return;
            invStateExec.execute(() -> {
                int code = 4;
                try {
                    if (!presStopped) code = nativeUseItem(action, param);
                } catch (Throwable ignored) {
                }
                final int result = code;
                ui.post(() -> {
                    if (!presStopped) showUseFeedback(result, label);
                });
            });
        }

        private void updateEmptyInvActionBtn() {
            if (invActionBtn == null) return;
            if (activeInvCat == 6 && invActiveRune >= 0) {
                invActionBtn.setVisibility(View.VISIBLE);
                invActionBtn.setEnabled(true);
                invActionBtn.setText("Use Rune (L)");
                styleBtn(invActionBtn, true);
                invActionBtn.setOnClickListener(v -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
            } else {
                invActionBtn.setVisibility(View.GONE);
            }
        }

        private void updateInvDetail(InvItem it) {
            if (it == null) return;
            currentDetailItem = it;
            invDetailName.setText(it.name + (it.equipped ? "  [Equipped]" : ""));
            String badge = invBadgeText(it);
            String stat = "";
            if (it.type == 0 || it.type == 1 || it.type == 3) {
                stat = !badge.isEmpty() ? ("  ·  Durability " + badge) : "";
            } else if (!badge.isEmpty()) {
                stat = "  ·  Count " + badge;
            }
            String baseMeta = invTypeLabel(it.type) + stat;
            if ((it.type == 0 || it.type == 3) && !it.equipped) {
                baseMeta += "  ·  Tap again or Equip";
            }
            invDetailMeta.setText(activeActionNote(baseMeta));

            if (invActionBtn == null) return;
            if (it.type == 0 || it.type == 3) {
                invActionBtn.setVisibility(View.VISIBLE);
                if (it.equipped) {
                    invActionBtn.setText("Equipped");
                    invActionBtn.setEnabled(false);
                    invActionBtn.setTag(null);
                    styleBox(invActionBtn, 0xFF182936, CYAN, 4f);
                    invActionBtn.setTextColor(CYAN);
                    invActionBtn.setOnClickListener(null);
                } else {
                    invActionBtn.setText("Equip");
                    invActionBtn.setEnabled(true);
                    styleBtn(invActionBtn, true);
                    invActionBtn.setOnClickListener(v -> triggerUseItem(USE_EQUIP_SLOT, it.slot, it.name));
                }
            } else if (activeInvCat == 6 && invActiveRune >= 0) {
                invActionBtn.setVisibility(View.VISIBLE);
                invActionBtn.setText("Use Rune (L)");
                invActionBtn.setEnabled(true);
                styleBtn(invActionBtn, true);
                invActionBtn.setOnClickListener(v -> triggerUseItem(USE_ACTIVE_RUNE_L, 0, "Active Rune"));
            } else {
                invActionBtn.setVisibility(View.VISIBLE);
                invActionBtn.setText("Pause (+)");
                invActionBtn.setEnabled(false);
                invActionBtn.setTag(null);
                styleBox(invActionBtn, BG_CARD_ALT, CYAN_DIM, 4f);
                invActionBtn.setTextColor(TEXT_MUTED);
                invActionBtn.setOnClickListener(null);
            }
        }

        private LinearLayout buildPerfPage() {
            LinearLayout page = new LinearLayout(getContext());
            page.setOrientation(LinearLayout.VERTICAL);

            FrameLayout chartBox = new FrameLayout(getContext());
            styleBox(chartBox, BG_CARD, CYAN_DIM, 6f);
            chartBox.setPadding(12, 12, 12, 12);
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

            TextView fpsHdr = makeCardText(12f, GOLD);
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

            TextView togHdr = makeCardText(12f, GOLD);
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
            page.addView(togRow, lpMargin(0, 0, 0, 12));

            TextView camHdr = makeCardText(12f, GOLD);
            camHdr.setText("CAMERA SENSITIVITY (RIGHT STICK)");
            camHdr.setTypeface(Typeface.DEFAULT_BOLD);
            page.addView(camHdr, lpMargin(4, 0, 0, 6));

            LinearLayout camRow = new LinearLayout(getContext());
            camRow.setOrientation(LinearLayout.HORIZONTAL);
            cBtn100 = makeBtn("100%", () -> safeAction(6, 100));
            cBtn150 = makeBtn("150%", () -> safeAction(6, 150));
            cBtn200 = makeBtn("200%", () -> safeAction(6, 200));
            cBtn300 = makeBtn("300%", () -> safeAction(6, 300));
            cBtnCurve = makeBtn("Curve: Stock", () -> safeAction(7, (curCamCurve + 1) % 3));
            addWeighted(camRow, cBtn100, cBtn150, cBtn200, cBtn300, cBtnCurve);
            page.addView(camRow);

            return page;
        }

        private void switchTab(int idx) {
            activeTab = idx;
            if (prefs != null) prefs.edit().putInt(KEY_TAB, idx).apply();
            boolean showMapContainer = idx == 0 || idx == 1;
            pageSlate.setVisibility(showMapContainer ? View.VISIBLE : View.GONE);
            pageInv.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
            pagePerf.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
            stylePauseTab(tabSlateBtn, idx == 0);
            stylePauseTab(tabMapBtn, idx == 1);
            stylePauseTab(tabInvBtn, idx == 2);
            stylePauseTab(tabPerfBtn, idx == 3);
            applyMapLayout();
            if (idx == 2) refreshInventory(true);
        }

        private void applyMapLayout() {
            boolean mapOnly = activeTab == 1;
            boolean edgeToEdge = mapOnly && mapFullscreen;
            topBar.setVisibility(edgeToEdge ? View.GONE : View.VISIBLE);
            tabRow.setVisibility(edgeToEdge ? View.GONE : View.VISIBLE);
            if (edgeToEdge) {
                rootLayout.setPadding(0, 0, 0, 0);
                mapCard.setPadding(0, 0, 0, 0);
                styleBox(mapCard, BG_CARD, 0x00000000, 0f);
            } else {
                rootLayout.setPadding(20, 14, 20, 14);
                mapCard.setPadding(8, 8, 8, 8);
                styleBox(mapCard, BG_CARD, CYAN_DIM, 6f);
            }
            slateRightCol.setVisibility(mapOnly ? View.GONE : View.VISIBLE);
            LinearLayout.LayoutParams mlp = (LinearLayout.LayoutParams) mapCard.getLayoutParams();
            mlp.weight = mapOnly ? 1f : 0.56f;
            mlp.setMarginEnd(mapOnly ? 0 : 12);
            mapCard.setLayoutParams(mlp);
            mapHudBadge.setVisibility(mapOnly ? View.VISIBLE : View.GONE);
            btnMapFullscreen.setVisibility(mapOnly ? View.VISIBLE : View.GONE);
            btnMapFullscreen.setText(edgeToEdge ? "Show Bar" : "Full Screen");
            styleBtn(btnMapFullscreen, edgeToEdge);
        }

        private void updateMapFollowButton() {
            if (btnFollow != null && mapView != null) {
                styleBtn(btnFollow, mapView.isFollowPlayer());
                setTextIfChanged(btnFollow, mapView.isFollowPlayer() ? "Following" : "Recenter");
            }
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

                setTextIfChanged(topStatsBadge, String.format(Locale.ROOT,
                        "%.1f / %s FPS  ·  GPU %.1f ms  ·  v%d",
                        fps, targetLabel, gpuMs, st.optInt("gameVersion", 0)));
                topStatsBadge.setTextColor(fps >= targetNum * 0.9f ? GREEN : fps >= targetNum * 0.65f ? AMBER : TEXT_PRIMARY);

                String thText = thermal >= 3 ? "HOT" : thermal >= 0 ? "OK" : "--";
                setTextIfChanged(topBatteryBadge, String.format(Locale.ROOT,
                        "%.0f%%  ·  %.1f°C  ·  %.2f W  ·  %s",
                        battPct, battTemp, watts, thText));
                topBatteryBadge.setTextColor(thermal >= 3 ? RED : thermal == 2 ? AMBER : TEXT_MUTED);

                boolean inGame = st.optBoolean("inGame", false);
                boolean worldReady = st.optBoolean("worldReady", false);
                String map = st.optString("map", "MainField");
                double x = st.optDouble("x", 0), y = st.optDouble("y", 0), z = st.optDouble("z", 0);
                boolean hasH = !st.isNull("heading");
                double h = st.optDouble("heading", 0);
                int towers = st.optInt("towers", -1);

                mapView.updateTelemetry(inGame, worldReady, map, x, y, z, h, hasH, towers);
                updateMapFollowButton();
                if (mapHudBadge != null) {
                    if (!inGame) {
                        setTextIfChanged(mapHudBadge, String.format(Locale.ROOT, "Launcher · %.1f FPS", fps));
                    } else if (!worldReady) {
                        setTextIfChanged(mapHudBadge, String.format(Locale.ROOT, "Loading (v%d) · %.1f FPS",
                                st.optInt("gameVersion", 0), fps));
                    } else {
                        String hdgCompact = hasH ? String.format(Locale.ROOT, "%s %.0f°", cardinal(h), h) : "--";
                        String towerStr = towers >= 0
                                ? String.format(Locale.ROOT, " · Towers %d/15", Integer.bitCount(towers & 0x7FFF))
                                : "";
                        setTextIfChanged(mapHudBadge, String.format(Locale.ROOT,
                                "%s%s · %.0f, %.0f (Alt %.0fm) · %s · %.1f FPS",
                                map, towerStr, x, z, y, hdgCompact, fps));
                    }
                }

                if (!inGame) {
                    setTextIfChanged(worldText, "Prelaunch / Launcher active\n\nStart BOTW to view live Hyrule map");
                    setTextIfChanged(runeText, "Rune: --");
                    setTextIfChanged(gearText, "Sword: --\nBow: --\nShield: --\nArrows: --");
                    compass.setHeading(0, false);
                    if (slateUseRuneBtn != null) slateUseRuneBtn.setVisibility(View.GONE);
                } else if (!worldReady) {
                    setTextIfChanged(worldText, "Loading / Title Screen\nGame v" + st.optInt("gameVersion", 0));
                    setTextIfChanged(runeText, "Rune: --");
                    setTextIfChanged(gearText, "Waiting for Hyrule world pointer...");
                    compass.setHeading(0, false);
                    if (slateUseRuneBtn != null) slateUseRuneBtn.setVisibility(View.GONE);
                } else {
                    int curRune = st.optInt("rune", -1);
                    String hdgStr = hasH ? String.format(Locale.ROOT, "%.0f° (%s)", h, cardinal(h)) : "--";
                    setTextIfChanged(worldText, String.format(Locale.ROOT,
                            "Area: %s\nPos: %.0f, %.0f, %.0f\nAlt: %.0f m\nHdg: %s",
                            map, x, y, z, y, hdgStr));
                    compass.setHeading(h, hasH);
                    setTextIfChanged(runeText, "Rune: " + runeName(curRune));
                    if (slateUseRuneBtn != null) {
                        slateUseRuneBtn.setVisibility(curRune >= 0 ? View.VISIBLE : View.GONE);
                        styleBtn(slateUseRuneBtn, curRune >= 0);
                    }
                    setTextIfChanged(gearText, String.format(Locale.ROOT,
                            "Sword: %s\nBow: %s\nShield: %s\nArrows: %s",
                            shortItem(st.optString("sword", "")),
                            shortItem(st.optString("bow", "")),
                            shortItem(st.optString("shield", "")),
                            shortItem(st.optString("arrows", ""))));
                }

                setTextIfChanged(quickStatusText, String.format(Locale.ROOT,
                        "Quick Target (%s) · Shadows %s · Thermal %s",
                        targetLabel, curShadows ? "On" : "Off", curThermalCap ? "On" : "Off"));
                styleBtn(qBtn30, fpsMode == 1);
                styleBtn(qBtn40, fpsMode == 4);
                styleBtn(qBtn60, fpsMode == 2);
                styleBtn(qBtnHud, curShowFps);

                // Tab 3 updates
                if (activeTab == 3) {
                    frameHist.pushSample((float) fps, (float) gpuMs, targetNum);
                    String hrStr = headroom >= 0 ? String.format(Locale.ROOT, "%.0f%%", headroom * 100.0) : "--";
                    setTextIfChanged(perfDetailText, String.format(Locale.ROOT,
                            "Framerate: %.1f FPS (Configured: %s · Active: %s)   ·   GPU Frame: %.2f ms\n"
                                    + "Battery: %.0f%%   ·   Temp: %.1f°C   ·   Power: %.2f W   ·   Thermal Status: %d   ·   Headroom: %s",
                            fps, modeName(fpsMode), targetLabel, gpuMs,
                            battPct, battTemp, watts, thermal, hrStr));
                    setTextIfChanged(driverText, "Vulkan Device / Driver: " + st.optString("gpu", "--"));
                } else {
                    frameHist.pushSample((float) fps, (float) gpuMs, targetNum);
                }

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
                int camPct = (int) Math.round(st.optDouble("camSens", 1.0) * 100.0);
                curCamCurve = st.optInt("camCurve", 0);
                styleBtn(cBtn100, camPct == 100);
                styleBtn(cBtn150, camPct == 150);
                styleBtn(cBtn200, camPct == 200);
                styleBtn(cBtn300, camPct == 300);
                String curveLbl = curCamCurve == 2 ? "Curve: Linear" : curCamCurve == 1 ? "Curve: Fast" : "Curve: Stock";
                setTextIfChanged(cBtnCurve, curveLbl);
                styleBtn(cBtnCurve, curCamCurve != 0);
                if (activeTab == 2 && (invPollTick++ % 4 == 0)) {
                    refreshInventory(false);
                }
            } catch (Throwable ignored) { }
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
            if (s.startsWith("Weapon_") || s.startsWith("Armor_")) {
                return s.replace("Weapon_", "").replace("Armor_", "");
            }
            return s;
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
            box.setPadding(14, 11, 14, 11);
            styleBox(box, BG_CARD, CYAN_DIM, 6f);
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
            b.setPadding(12, 9, 12, 9);
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setOnClickListener(v -> onClick.run());
            styleBtn(b, false);
            return b;
        }

        private void setTextIfChanged(TextView tv, String text) {
            if (tv != null && !TextUtils.equals(tv.getText(), text)) tv.setText(text);
        }

        private void stylePauseTab(Button b, boolean active) {
            String key = active ? "tab_on" : "tab_off";
            if (key.equals(b.getTag())) return;
            b.setTag(key);
            GradientDrawable fill = new GradientDrawable();
            fill.setColor(active ? BG_CARD_ALT : BG_CARD);
            GradientDrawable line = new GradientDrawable();
            line.setColor(active ? TEXT_PRIMARY : 0xFF2D3139);
            LayerDrawable layers = new LayerDrawable(new Drawable[]{fill, line});
            layers.setLayerInset(1, 8, 0, 8, 0);
            layers.setLayerGravity(1, Gravity.BOTTOM);
            layers.setLayerHeight(1, active ? 4 : 1);
            b.setBackground(layers);
            b.setTextColor(active ? TEXT_PRIMARY : TEXT_MUTED);
            b.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }

        private void styleBtn(Button b, boolean active) {
            Object prev = b.getTag();
            if (prev instanceof Boolean && (Boolean) prev == active) return;
            b.setTag(active);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF282D36 : BG_CARD_ALT);
            bg.setCornerRadius(4f);
            bg.setStroke(2, active ? BORDER_ACTIVE : CYAN_DIM);
            b.setBackground(bg);
            b.setTextColor(active ? TEXT_PRIMARY : TEXT_MUTED);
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
