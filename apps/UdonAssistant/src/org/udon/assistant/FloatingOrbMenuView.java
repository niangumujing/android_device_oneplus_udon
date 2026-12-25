package org.udon.assistant;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.OvershootInterpolator;

import java.util.List;

/**
 * Liquid-glass floating orb with long-press radial arc icon menu:
 * - Default state: translucent frosted-glass Zixiao orb docked at screen edge (only 54dp touchable)
 * - Short drag: move orb freely along left/right edges; drag to bottom glass zone to close
 * - Long-press (200ms) + drag to any glass icon + release: immediately opens that feature
 * - Single tap: opens sticky clickable glass arc menu (tap icon to open, tap outside/orb to fold)
 */
final class FloatingOrbMenuView extends View {
    interface Listener {
        void onActionTriggered(String actionId);
        void onCloseRequested();
        void onTouchableAreaChanged();
    }

    static final class MenuItem {
        final String id;
        final String shortLabel;
        final String fullLabel;
        final Drawable icon;
        float cx;
        float cy;
        float hoverScale = 1f;

        MenuItem(String id, String shortLabel, String fullLabel, Drawable icon) {
            this.id = id;
            this.shortLabel = shortLabel;
            this.fullLabel = fullLabel;
            this.icon = icon;
        }
    }

    private static final long LONG_PRESS_MS = 200L;
    private static final long IDLE_DIM_DELAY_MS = 2400L;

    private final UdonTheme mTheme;
    private final Listener mListener;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final MenuItem[] mItems;
    private final Drawable mCloseIcon;
    private final Bitmap mAvatarBitmap;

    // Geometry
    private final float mOrbRadius;
    private float mItemRadius;
    private float mArcRadius;
    private boolean mHideLabels = false;
    private final float mCloseRadius;
    private final float mEdgeMargin;

    private float mOrbCx = -1f;
    private float mOrbCy = -1f;
    private float mMenuAnchorX = -1f;
    private float mMenuAnchorY = -1f;
    private float mDragOrbX = -1f;
    private float mDragOrbY = -1f;
    private boolean mOnRight = true;
    private int mInsetTop = 0;
    private int mInsetBottom = 0;

    // State
    private boolean mMenuOpen = false;
    private boolean mStickyOpen = false; // true when opened by tap; false during long-press drag
    private boolean mDraggingOrb = false;
    private boolean mLongPressFired = false;
    private boolean mPointerInsideOrb = false;
    private int mHoveredIndex = -1;
    private boolean mHoveringClose = false;
    private float mTouchX;
    private float mTouchY;
    private float mDownX;
    private float mDownY;
    private float mDownOrbCx;
    private float mDownOrbCy;

    // Background ComputerControl status indicator
    private boolean mBgActive = false;
    private boolean mBgRunning = false;

    // Animations
    private float mExpandProgress = 0f;
    private float mOrbAlpha = 1f;
    private ValueAnimator mExpandAnim;
    private ValueAnimator mSnapAnim;
    private ValueAnimator mAlphaAnim;

    // Paints
    private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlassRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSpecPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mAvatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBeamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mShortLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mShortLabelBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBannerTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBridgeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBridgeRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mUnifiedPath = new Path();
    private final RectF mOvalA = new RectF();
    private final RectF mOvalB = new RectF();
    private final Matrix mAvatarMatrix = new Matrix();
    private final RectF mTempRectF = new RectF();
    private BitmapShader mAvatarShader;

    private final Runnable mLongPressRunnable = () -> {
        if (!mPointerInsideOrb || mDraggingOrb) return;
        mLongPressFired = true;
        mStickyOpen = false;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        openMenu(false);
    };

    private final Runnable mIdleDimRunnable = () -> animateOrbAlpha(0.76f);

    FloatingOrbMenuView(Context context, UdonTheme theme, Listener listener) {
        super(context);
        mTheme = theme;
        mListener = listener;

        mOrbRadius = dp(31);
        mCloseRadius = dp(26);
        mEdgeMargin = dp(8);
        refreshCompactMetrics();

        mItems = new MenuItem[]{
                new MenuItem("translate", "翻译", "截屏翻译", loadIcon(R.drawable.ic_orb_translate)),
                new MenuItem("crop", "框选", "框选识图", loadIcon(R.drawable.ic_orb_crop)),
                new MenuItem("vision", "识图", "全屏识图", loadIcon(R.drawable.ic_orb_vision)),
                new MenuItem("ocr", "文字", "提取文字", loadIcon(R.drawable.ic_orb_ocr)),
                new MenuItem("summary", "总结", "屏幕总结", loadIcon(R.drawable.ic_orb_summary)),
                new MenuItem("chat", "对话", "对话 · 后台代办", loadIcon(R.drawable.ic_orb_chat)),
        };
        mCloseIcon = loadIcon(R.drawable.ic_orb_close);
        mAvatarBitmap = BitmapFactory.decodeResource(getResources(), R.drawable.udon_chibi_mini);
        if (mAvatarBitmap != null) {
            mAvatarShader = new BitmapShader(mAvatarBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mAvatarPaint.setShader(mAvatarShader);
        }

        mGlassRimPaint.setStyle(Paint.Style.STROKE);
        mGlassRimPaint.setStrokeWidth(dp(1.25f));

        mBeamPaint.setStyle(Paint.Style.STROKE);
        mBeamPaint.setStrokeWidth(dp(2.2f));
        mBeamPaint.setStrokeCap(Paint.Cap.ROUND);

        mShortLabelPaint.setTextSize(sp(9.5f));
        mShortLabelPaint.setTypeface(UdonTheme.FONT_MEDIUM);
        mShortLabelPaint.setTextAlign(Paint.Align.CENTER);

        mBannerTextPaint.setTextSize(sp(14f));
        mBannerTextPaint.setTypeface(UdonTheme.FONT_MEDIUM);
        mBannerTextPaint.setTextAlign(Paint.Align.CENTER);

        mBridgeRimPaint.setStyle(Paint.Style.STROKE);
        mBridgeRimPaint.setStrokeWidth(dp(1.25f));
        mBridgeRimPaint.setStrokeCap(Paint.Cap.ROUND);

        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    private Drawable loadIcon(int resId) {
        Drawable d = getContext().getDrawable(resId);
        return d != null ? d.mutate() : null;
    }

    void updateInsets(int insetTop, int insetBottom) {
        mInsetTop = insetTop;
        mInsetBottom = insetBottom;
        clampOrbPosition();
        invalidate();
    }

    void setBackgroundTaskStatus(boolean active, boolean running) {
        mBgActive = active;
        mBgRunning = running;
        invalidate();
    }

    private void refreshCompactMetrics() {
        mHideLabels = TaskStore.isOrbHideLabels(getContext());
        if (mHideLabels) {
            mItemRadius = dp(20);
            mArcRadius = dp(100);
        } else {
            mItemRadius = dp(21);
            mArcRadius = dp(122);
        }
    }

    void resetToOrb() {
        refreshCompactMetrics();
        mMenuOpen = false;
        mStickyOpen = false;
        mDraggingOrb = false;
        mLongPressFired = false;
        mHoveredIndex = -1;
        mHoveringClose = false;
        mExpandProgress = 0f;
        if (mExpandAnim != null) mExpandAnim.cancel();
        restoreSavedPosition();
        mMenuAnchorX = mOrbCx;
        mMenuAnchorY = mOrbCy;
        mDragOrbX = mOrbCx;
        mDragOrbY = mOrbCy;
        wakeOrbAlpha();
        invalidate();
        mListener.onTouchableAreaChanged();
    }

    boolean isMenuExpanded() {
        return mMenuOpen || mExpandProgress > 0.01f || mDraggingOrb;
    }

    void collapseMenu() {
        if (!mMenuOpen && mExpandProgress <= 0.01f) return;
        mMenuOpen = false;
        mStickyOpen = false;
        mHoveredIndex = -1;
        mHoveringClose = false;
        animateExpand(0f, () -> {
            scheduleIdleDim();
            mListener.onTouchableAreaChanged();
        });
    }

    void collectTouchableRects(List<Rect> out) {
        if (getVisibility() != VISIBLE || getWidth() <= 0 || getHeight() <= 0) return;
        ensureOrbInitialized();
        if (isMenuExpanded()) {
            // While radial menu is expanded or dragging, capture full frame so drag/outside-tap works.
            out.add(new Rect(0, 0, getWidth(), getHeight()));
            return;
        }
        int pad = dp(6);
        int l = Math.max(0, Math.round(mOrbCx - mOrbRadius - pad));
        int t = Math.max(0, Math.round(mOrbCy - mOrbRadius - pad));
        int r = Math.min(getWidth(), Math.round(mOrbCx + mOrbRadius + pad));
        int b = Math.min(getHeight(), Math.round(mOrbCy + mOrbRadius + pad));
        out.add(new Rect(l, t, r, b));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            restoreSavedPosition();
            mListener.onTouchableAreaChanged();
        }
    }

    private void restoreSavedPosition() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        mOnRight = TaskStore.isOrbOnRight(getContext());
        float frac = TaskStore.getOrbYFraction(getContext());
        mOrbCx = mOnRight ? (w - mEdgeMargin - mOrbRadius) : (mEdgeMargin + mOrbRadius);
        mOrbCy = h * frac;
        clampOrbPosition();
    }

    private void ensureOrbInitialized() {
        if (mOrbCx < 0 || mOrbCy < 0) {
            restoreSavedPosition();
        }
    }

    private void clampOrbPosition() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float minX = mEdgeMargin + mOrbRadius;
        float maxX = w - mEdgeMargin - mOrbRadius;
        float minY = Math.max(mInsetTop + dp(24), dp(88)) + mOrbRadius;
        float maxY = h - Math.max(mInsetBottom + dp(28), dp(64)) - mOrbRadius;
        mOrbCx = Math.max(minX, Math.min(maxX, mOrbCx));
        mOrbCy = Math.max(minY, Math.min(maxY, mOrbCy));
    }

    private void openMenu(boolean sticky) {
        refreshCompactMetrics();
        ensureOrbInitialized();
        mMenuOpen = true;
        mStickyOpen = sticky;
        mHoveredIndex = -1;
        mHoveringClose = false;
        mMenuAnchorX = mOrbCx;
        mMenuAnchorY = mOrbCy;
        mDragOrbX = mOrbCx;
        mDragOrbY = mOrbCy;
        wakeOrbAlpha();
        computeArcLayout();
        mListener.onTouchableAreaChanged();
        animateExpand(1f, null);
    }

    private void animateExpand(float target, Runnable endAction) {
        if (mExpandAnim != null) mExpandAnim.cancel();
        mExpandAnim = ValueAnimator.ofFloat(mExpandProgress, target);
        mExpandAnim.setDuration(target > 0.5f ? 220 : 150);
        if (target > 0.5f) {
            mExpandAnim.setInterpolator(new OvershootInterpolator(1.08f));
        }
        mExpandAnim.addUpdateListener(a -> {
            mExpandProgress = (float) a.getAnimatedValue();
            invalidate();
        });
        if (endAction != null) {
            mExpandAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    endAction.run();
                }
            });
        }
        mExpandAnim.start();
    }

    private void wakeOrbAlpha() {
        mHandler.removeCallbacks(mIdleDimRunnable);
        animateOrbAlpha(1f);
        if (!mMenuOpen && !mDraggingOrb) {
            scheduleIdleDim();
        }
    }

    private void scheduleIdleDim() {
        mHandler.removeCallbacks(mIdleDimRunnable);
        mHandler.postDelayed(mIdleDimRunnable, IDLE_DIM_DELAY_MS);
    }

    private void animateOrbAlpha(float target) {
        if (mAlphaAnim != null) mAlphaAnim.cancel();
        mAlphaAnim = ValueAnimator.ofFloat(mOrbAlpha, target);
        mAlphaAnim.setDuration(240);
        mAlphaAnim.addUpdateListener(a -> {
            mOrbAlpha = (float) a.getAnimatedValue();
            invalidate();
        });
        mAlphaAnim.start();
    }

    /**
     * Computes a clean inward-facing radial arc for all 6 glass icon items so every item
     * stays comfortably inside screen bounds and within single-thumb reach.
     */
    private void computeArcLayout() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float anchorX = (mMenuAnchorX >= 0) ? mMenuAnchorX : mOrbCx;
        float rawAnchorY = (mMenuAnchorY >= 0) ? mMenuAnchorY : mOrbCy;
        float minSafeY = Math.max(mInsetTop + dp(72), dp(120)) + mArcRadius * 0.55f;
        float maxSafeY = h - Math.max(mInsetBottom + dp(92), dp(128)) - mArcRadius * 0.55f;
        float anchorY = Math.max(minSafeY, Math.min(maxSafeY, rawAnchorY));

        // Base angle faces screen interior: left (180 deg) when docked right; right (0 deg) when left.
        // Order items naturally from top to bottom on both edges.
        double spanDeg = mHideLabels ? 162.0 : 166.0;
        int n = mItems.length;
        float vRatio = anchorY / Math.max(1f, h);
        double tilt = 0.0;
        if (vRatio < 0.28f) tilt = 16.0;
        else if (vRatio > 0.74f) tilt = -16.0;

        double topDeg = mOnRight ? (180.0 + spanDeg / 2.0 - tilt) : (-spanDeg / 2.0 + tilt);
        double stepDeg = mOnRight ? (-spanDeg / (n - 1)) : (spanDeg / (n - 1));

        float margin = mItemRadius + dp(10);
        for (int i = 0; i < n; i++) {
            double rad = Math.toRadians(topDeg + i * stepDeg);
            float ix = (float) (anchorX + Math.cos(rad) * mArcRadius);
            float iy = (float) (anchorY + Math.sin(rad) * mArcRadius);
            mItems[i].cx = Math.max(margin, Math.min(w - margin, ix));
            mItems[i].cy = Math.max(mInsetTop + mItemRadius + dp(16),
                    Math.min(h - mInsetBottom - mItemRadius - dp(32), iy));
        }
    }

    private float closeZoneCx() {
        return getWidth() / 2f;
    }

    private float closeZoneCy() {
        return getHeight() - Math.max(mInsetBottom, dp(24)) - dp(54);
    }

    /** Current rendered center of the main orb (tracks finger smoothly during long-press drag). */
    private float currentOrbX() {
        return (mLongPressFired && mMenuOpen) ? mDragOrbX : mOrbCx;
    }

    private float currentOrbY() {
        return (mLongPressFired && mMenuOpen) ? mDragOrbY : mOrbCy;
    }

    /** Smooth [0..1] metaball fusion factor between two circles at distance {@code d}. */
    private float computeFusionFactor(float d, float r1, float r2, float reachExtra) {
        float maxDist = r1 + r2 + reachExtra;
        if (d <= 0.5f || d >= maxDist) return 0f;
        float minDist = (r1 + r2) * 0.35f;
        float t = 1f - (d - minDist) / Math.max(1f, maxDist - minDist);
        t = Math.max(0f, Math.min(1f, t));
        // Smoothstep easing for organic liquid surface-tension feel
        return t * t * (3f - 2f * t);
    }

    /**
     * Builds a single seamless closed Metaball contour uniting two circles (outer arc A ->
     * concave liquid neck -> outer arc B -> concave liquid neck) with ZERO inner seam borders.
     */
    private boolean buildUnifiedMetaballPath(Path out, float x1, float y1, float r1,
            float x2, float y2, float r2, float fusion) {
        out.reset();
        float dx = x2 - x1;
        float dy = y2 - y1;
        float d = (float) Math.hypot(dx, dy);
        if (d <= Math.abs(r1 - r2) + dp(2)) {
            // Completely absorbed into one droplet
            float rx = (r1 >= r2) ? x1 : x2;
            float ry = (r1 >= r2) ? y1 : y2;
            out.addCircle(rx, ry, Math.max(r1, r2), Path.Direction.CW);
            return true;
        }

        double angle = Math.atan2(dy, dx);
        double angleDeg = Math.toDegrees(angle);

        // Ensure spread angles stay cleanly outside the circle intersection when circles overlap
        double minSpread1 = 0.0;
        double minSpread2 = 0.0;
        if (d < r1 + r2) {
            double cos1 = (r1 * r1 + d * d - r2 * r2) / (2.0 * r1 * d);
            double cos2 = (r2 * r2 + d * d - r1 * r1) / (2.0 * r2 * d);
            minSpread1 = Math.acos(Math.max(-1.0, Math.min(1.0, cos1))) + 0.08;
            minSpread2 = Math.acos(Math.max(-1.0, Math.min(1.0, cos2))) + 0.08;
        }

        double baseSpread = 0.44 + 0.72 * fusion;
        double spread1 = Math.min(1.48, Math.max(baseSpread, minSpread1));
        double spread2 = Math.min(1.48, Math.max(baseSpread, minSpread2));
        float spread1Deg = (float) Math.toDegrees(spread1);
        float spread2Deg = (float) Math.toDegrees(spread2);

        // Anchor points on both circles
        float p4x = (float) (x1 + Math.cos(angle + spread1) * r1);
        float p4y = (float) (y1 + Math.sin(angle + spread1) * r1);
        float p2x = (float) (x2 + Math.cos(angle + Math.PI + spread2) * r2);
        float p2y = (float) (y2 + Math.sin(angle + Math.PI + spread2) * r2);

        // Concave neck control points (nx, ny points to the "p3->p4" side; -nx, -ny to "p1->p2")
        float weight = r1 / Math.max(1f, r1 + r2);
        float midX = x1 + dx * weight;
        float midY = y1 + dy * weight;
        float nx = -dy / d;
        float ny = dx / d;

        float chordHalf1 = (float) (Math.sin(spread1) * r1);
        float chordHalf2 = (float) (Math.sin(spread2) * r2);
        float maxWaist = Math.min(chordHalf1, chordHalf2) * 0.94f;
        float minWaist = dp(2.0f);
        float waist = minWaist + (maxWaist - minWaist) * (0.28f * fusion + 0.72f * fusion * fusion);
        if (d < r1 + r2) {
            float overlapBoost = 1f - Math.max(0f, d - Math.abs(r1 - r2)) / Math.max(1f, r1 + r2 - Math.abs(r1 - r2));
            waist = Math.max(waist, maxWaist * (0.72f + 0.28f * overlapBoost));
        }

        float c1x = midX - nx * waist;
        float c1y = midY - ny * waist;
        float c2x = midX + nx * waist;
        float c2y = midY + ny * waist;

        mOvalA.set(x1 - r1, y1 - r1, x1 + r1, y1 + r1);
        mOvalB.set(x2 - r2, y2 - r2, x2 + r2, y2 + r2);

        // Single continuous outer path: outer arc A -> concave neck 1 -> outer arc B -> concave neck 2
        out.moveTo(p4x, p4y);
        out.arcTo(mOvalA, (float) (angleDeg + spread1Deg), 360f - 2f * spread1Deg, false);
        out.quadTo(c1x, c1y, p2x, p2y);
        out.arcTo(mOvalB, (float) (angleDeg + 180.0 + spread2Deg), 360f - 2f * spread2Deg, false);
        out.quadTo(c2x, c2y, p4x, p4y);
        out.close();
        return true;
    }

    /**
     * Renders a completely seamless fused liquid-glass droplet uniting the main Zixiao orb
     * and the target sphere (action item or close target), with one unified glass fill,
     * one outer refractive rim, and zero dividing inner circle borders.
     */
    private void drawSeamlessFusedDroplet(Canvas canvas,
            float orbX, float orbY, float orbR,
            float tgtX, float tgtY, float tgtR,
            float fusion, boolean isCloseTarget, Drawable targetIcon, int alpha) {
        buildUnifiedMetaballPath(mUnifiedPath, orbX, orbY, orbR, tgtX, tgtY, tgtR, fusion);

        // 1. Unified ambient shadow under the entire fused droplet
        canvas.save();
        canvas.translate(0f, dp(2.5f));
        mShadowPaint.setColor(Color.argb(Math.round((56 + 24 * fusion) * alpha / 255f), 0, 0, 0));
        canvas.drawPath(mUnifiedPath, mShadowPaint);
        canvas.restore();

        // 2. Single continuous frosted-glass gradient across both merged orbs (zero double-alpha seam)
        int orbCol = mTheme.isDark
                ? Color.argb(Math.round(182 * alpha / 255f), 44, 44, 56)
                : Color.argb(Math.round(196 * alpha / 255f), 255, 255, 255);
        int tgtCol = isCloseTarget
                ? Color.argb(Math.round(224 * alpha / 255f), 220, 64, 64)
                : Color.argb(Math.round((168 + 64 * fusion) * alpha / 255f), 226, 112, 74);
        mBridgeFillPaint.setShader(new LinearGradient(
                orbX, orbY, tgtX, tgtY, orbCol, tgtCol, Shader.TileMode.CLAMP));
        canvas.drawPath(mUnifiedPath, mBridgeFillPaint);
        mBridgeFillPaint.setShader(null);

        // 3. Soft internal specular sheen clipped strictly inside the unified droplet
        canvas.save();
        canvas.clipPath(mUnifiedPath);
        mSpecPaint.setShader(new RadialGradient(
                orbX - orbR * 0.25f, orbY - orbR * 0.45f, orbR * 0.95f,
                Color.argb(Math.round(115 * alpha / 255f), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(orbX, orbY, orbR, mSpecPaint);
        mSpecPaint.setShader(new RadialGradient(
                tgtX - tgtR * 0.25f, tgtY - tgtR * 0.45f, tgtR * 0.95f,
                Color.argb(Math.round(95 * alpha / 255f), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(tgtX, tgtY, tgtR, mSpecPaint);
        mSpecPaint.setShader(null);

        // 4. Embedded Zixiao avatar (no inner ring border!) + crisp white target icon
        if (mAvatarBitmap != null && mAvatarShader != null) {
            float avR = orbR - dp(5.5f);
            float scale = (avR * 2f) / Math.min(mAvatarBitmap.getWidth(), mAvatarBitmap.getHeight());
            mAvatarMatrix.reset();
            mAvatarMatrix.setScale(scale, scale);
            mAvatarMatrix.postTranslate(
                    orbX - mAvatarBitmap.getWidth() * scale / 2f,
                    orbY - mAvatarBitmap.getHeight() * scale / 2f);
            mAvatarShader.setLocalMatrix(mAvatarMatrix);
            mAvatarPaint.setAlpha(Math.round((225 - 30 * fusion) * alpha / 255f));
            canvas.drawCircle(orbX, orbY, avR, mAvatarPaint);
        }

        if (targetIcon != null) {
            int half = Math.round(dp(isCloseTarget ? 10f : 10.5f) * (1f + 0.14f * fusion));
            targetIcon.setBounds(
                    Math.round(tgtX) - half, Math.round(tgtY) - half,
                    Math.round(tgtX) + half, Math.round(tgtY) + half);
            targetIcon.setTint(Color.argb(alpha, 255, 255, 255));
            targetIcon.draw(canvas);
        }
        canvas.restore();

        // 5. Single continuous refractive outer glass rim around the entire merged silhouette
        float minY = Math.min(orbY - orbR, tgtY - tgtR);
        float maxY = Math.max(orbY + orbR, tgtY + tgtR);
        mBridgeRimPaint.setStrokeWidth(dp(1.45f));
        mBridgeRimPaint.setShader(new LinearGradient(
                0f, minY, 0f, maxY,
                Color.argb(Math.round(235 * alpha / 255f), 255, 255, 255),
                Color.argb(Math.round(105 * alpha / 255f), 255, 255, 255),
                Shader.TileMode.CLAMP));
        canvas.drawPath(mUnifiedPath, mBridgeRimPaint);
        mBridgeRimPaint.setShader(null);

        // Background ComputerControl status dot on the outer edge of the orb
        if (mBgActive) {
            float dotR = dp(5.2f);
            float dx = orbX + orbR * 0.65f;
            float dy = orbY - orbR * 0.65f;
            mDotPaint.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, dotR + dp(1.4f), mDotPaint);
            mDotPaint.setColor(mBgRunning ? mTheme.green : mTheme.amber);
            canvas.drawCircle(dx, dy, dotR, mDotPaint);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureOrbInitialized();

        float curOrbX = currentOrbX();
        float curOrbY = currentOrbY();
        float curOrbR = mOrbRadius * (mMenuOpen ? 0.96f : 1f);

        // Check if orb is fusing seamlessly with the bottom close zone
        float closeFusion = 0f;
        float closeProg = 0f;
        if (mDraggingOrb || (mMenuOpen && mExpandProgress > 0.1f)) {
            closeProg = mDraggingOrb ? 1f : mExpandProgress;
            float dClose = dist(curOrbX, curOrbY, closeZoneCx(), closeZoneCy());
            closeFusion = (mDraggingOrb || mLongPressFired)
                    ? computeFusionFactor(dClose, curOrbR, mCloseRadius, dp(52)) : 0f;
            if (closeFusion <= 0.04f) {
                drawCloseZone(canvas, closeProg, 0f);
            }
        }

        // 2. Radial glass icon menu items + seamless 1-to-1 fused droplet
        if (mExpandProgress > 0.01f) {
            computeArcLayout();
            drawMenuItemsAndOrb(canvas, curOrbX, curOrbY, curOrbR, closeFusion, closeProg);
            drawHoverBanner(canvas);
        } else if (closeFusion > 0.04f) {
            float czx = closeZoneCx();
            float czy = closeZoneCy();
            float czR = mCloseRadius * (1f + 0.22f * closeFusion);
            drawSeamlessFusedDroplet(canvas, curOrbX, curOrbY, curOrbR,
                    czx, czy, czR, closeFusion, true, mCloseIcon,
                    Math.round(255 * Math.min(1f, closeProg)));
        } else {
            // 3. Main liquid-glass Zixiao orb (when menu is folded)
            drawMainOrb(canvas, curOrbX, curOrbY, curOrbR);
        }
    }

    private void drawMainOrb(Canvas canvas, float cx, float cy, float r) {
        int alpha = Math.round(255 * (mMenuOpen || mDraggingOrb ? 1f : mOrbAlpha));

        // Soft ambient drop shadow
        mShadowPaint.setColor(Color.argb(Math.round(52 * (alpha / 255f)), 0, 0, 0));
        canvas.drawCircle(cx, cy + dp(2.5f), r + dp(1.5f), mShadowPaint);

        // Frosted translucent glass body
        int topFill = mTheme.isDark
                ? Color.argb(Math.round(168 * alpha / 255f), 42, 42, 54)
                : Color.argb(Math.round(178 * alpha / 255f), 255, 255, 255);
        int botFill = mTheme.isDark
                ? Color.argb(Math.round(122 * alpha / 255f), 20, 20, 28)
                : Color.argb(Math.round(112 * alpha / 255f), 236, 234, 228);
        mGlassFillPaint.setShader(new LinearGradient(
                cx, cy - r, cx, cy + r, topFill, botFill, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, mGlassFillPaint);
        mGlassFillPaint.setShader(null);

        // Embedded chibi avatar with translucent glass feel
        if (mAvatarBitmap != null && mAvatarShader != null) {
            float avR = r - dp(5.5f);
            float scale = (avR * 2f) / Math.min(mAvatarBitmap.getWidth(), mAvatarBitmap.getHeight());
            mAvatarMatrix.reset();
            mAvatarMatrix.setScale(scale, scale);
            mAvatarMatrix.postTranslate(
                    cx - mAvatarBitmap.getWidth() * scale / 2f,
                    cy - mAvatarBitmap.getHeight() * scale / 2f);
            mAvatarShader.setLocalMatrix(mAvatarMatrix);
            mAvatarPaint.setAlpha(Math.round(225 * (alpha / 255f)));
            canvas.drawCircle(cx, cy, avR, mAvatarPaint);
        }

        // Specular liquid-glass top crescent sheen
        mSpecPaint.setShader(new RadialGradient(
                cx - r * 0.25f, cy - r * 0.45f, r * 0.9f,
                Color.argb(Math.round(125 * (alpha / 255f)), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r - dp(1), mSpecPaint);
        mSpecPaint.setShader(null);

        // Crisp refractive rim border
        int rimTop = mMenuOpen
                ? Color.argb(235, 226, 112, 74)
                : Color.argb(Math.round(220 * (alpha / 255f)), 255, 255, 255);
        int rimBot = mMenuOpen
                ? Color.argb(140, 226, 112, 74)
                : Color.argb(Math.round(80 * (alpha / 255f)), 255, 255, 255);
        mGlassRimPaint.setStrokeWidth(dp(mMenuOpen ? 1.8f : 1.3f));
        mGlassRimPaint.setShader(new LinearGradient(
                cx, cy - r, cx, cy + r, rimTop, rimBot, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r - dp(0.7f), mGlassRimPaint);
        mGlassRimPaint.setShader(null);

        // Background ComputerControl active dot
        if (mBgActive) {
            float dotR = dp(5.2f);
            float dx = cx + r * 0.65f;
            float dy = cy - r * 0.65f;
            mDotPaint.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, dotR + dp(1.4f), mDotPaint);
            mDotPaint.setColor(mBgRunning ? mTheme.green : mTheme.amber);
            canvas.drawCircle(dx, dy, dotR, mDotPaint);
        }
    }

    private void drawMenuItemsAndOrb(Canvas canvas, float curOrbX, float curOrbY, float curOrbR,
            float closeFusion, float closeProg) {
        float p = Math.max(0f, mExpandProgress);
        float anchorX = (mMenuAnchorX >= 0) ? mMenuAnchorX : mOrbCx;
        float anchorY = (mMenuAnchorY >= 0) ? mMenuAnchorY : mOrbCy;

        float[] drawX = new float[mItems.length];
        float[] drawY = new float[mItems.length];
        float[] drawR = new float[mItems.length];
        int baseAlpha = Math.max(0, Math.min(255, Math.round(255 * Math.min(1f, p * 1.3f))));

        // Exclusive 1-to-1 fusion: ONLY the currently hovered target fuses seamlessly with the main orb.
        int focusIdx = (mLongPressFired && p > 0.55f && closeFusion <= 0.04f) ? mHoveredIndex : -1;
        float focusFusion = 0f;

        for (int i = 0; i < mItems.length; i++) {
            MenuItem item = mItems[i];
            boolean isFocus = (i == focusIdx);
            boolean hovered = (i == mHoveredIndex);
            float ix = anchorX + (item.cx - anchorX) * p;
            float iy = anchorY + (item.cy - anchorY) * p;

            if (isFocus) {
                float d = dist(curOrbX, curOrbY, ix, iy);
                focusFusion = computeFusionFactor(d, curOrbR, mItemRadius, dp(56));
                if (focusFusion > 0.02f && d > 1f) {
                    // Magnetic pull toward the incoming Zixiao orb
                    float pull = dp(8f) * focusFusion;
                    ix += (curOrbX - ix) / d * pull;
                    iy += (curOrbY - iy) / d * pull;
                }
            }
            float hoverBoost = isFocus ? Math.max(0.14f, 0.24f * focusFusion) : (hovered ? 0.20f : 0f);
            float scale = (0.45f + 0.55f * Math.min(1.08f, p)) * (1.0f + hoverBoost);
            drawX[i] = ix;
            drawY[i] = iy;
            drawR[i] = mItemRadius * scale;
        }

        // Layer A: Draw all non-fusing pristine frosted glass spheres
        boolean fuseAction = (focusIdx >= 0 && focusFusion > 0.04f);
        for (int i = 0; i < mItems.length; i++) {
            if (fuseAction && i == focusIdx) continue;
            boolean hovered = (i == mHoveredIndex);
            drawSingleMenuItem(canvas, mItems[i], drawX[i], drawY[i], drawR[i],
                    hovered ? 1f : 0f, hovered, baseAlpha, p);
        }

        // Layer B: Draw either the seamless fused droplet (ZERO inner seam borders) or standalone orb
        if (closeFusion > 0.04f) {
            float czx = closeZoneCx();
            float czy = closeZoneCy();
            float czR = mCloseRadius * (1f + 0.22f * closeFusion);
            drawSeamlessFusedDroplet(canvas, curOrbX, curOrbY, curOrbR,
                    czx, czy, czR, closeFusion, true, mCloseIcon,
                    Math.round(255 * Math.min(1f, closeProg)));
        } else if (fuseAction) {
            float renderedOrbR = curOrbR * (1f - 0.05f * focusFusion);
            drawSeamlessFusedDroplet(canvas, curOrbX, curOrbY, renderedOrbR,
                    drawX[focusIdx], drawY[focusIdx], drawR[focusIdx],
                    focusFusion, false, mItems[focusIdx].icon, baseAlpha);
            // If labels mode is enabled, draw the short label pill cleanly underneath the fused target
            if (!mHideLabels && p > 0.55f) {
                drawShortLabelPill(canvas, mItems[focusIdx].shortLabel,
                        drawX[focusIdx], drawY[focusIdx], drawR[focusIdx], true, baseAlpha, p);
            }
        } else {
            drawMainOrb(canvas, curOrbX, curOrbY, curOrbR);
        }
    }

    private void drawShortLabelPill(Canvas canvas, String label, float ix, float iy, float r,
            boolean hovered, int a, float p) {
        int la = Math.round(a * Math.min(1f, (p - 0.55f) / 0.45f));
        float labelY = iy + r + dp(11f);
        float tw = mShortLabelPaint.measureText(label);
        float padH = dp(6);
        float padV = dp(2f);
        mTempRectF.set(ix - tw / 2f - padH, labelY - sp(8.5f) - padV,
                ix + tw / 2f + padH, labelY + dp(2.5f) + padV);
        mShortLabelBgPaint.setColor(hovered
                ? Color.argb(Math.round(230 * la / 255f), 212, 91, 53)
                : (mTheme.isDark
                        ? Color.argb(Math.round(188 * la / 255f), 20, 20, 28)
                        : Color.argb(Math.round(212 * la / 255f), 255, 255, 255)));
        canvas.drawRoundRect(mTempRectF, dp(9), dp(9), mShortLabelBgPaint);
        mGlassRimPaint.setStrokeWidth(dp(0.8f));
        mGlassRimPaint.setColor(hovered
                ? Color.argb(Math.round(180 * la / 255f), 255, 255, 255)
                : Color.argb(Math.round(110 * la / 255f),
                        mTheme.isDark ? 255 : 180, mTheme.isDark ? 255 : 178, mTheme.isDark ? 255 : 170));
        canvas.drawRoundRect(mTempRectF, dp(9), dp(9), mGlassRimPaint);
        mShortLabelPaint.setColor(hovered
                ? Color.argb(la, 255, 255, 255)
                : Color.argb(la, Color.red(mTheme.textPrimary),
                        Color.green(mTheme.textPrimary), Color.blue(mTheme.textPrimary)));
        canvas.drawText(label, ix, labelY, mShortLabelPaint);
    }

    private void drawSingleMenuItem(Canvas canvas, MenuItem item, float ix, float iy, float r,
            float blend, boolean hovered, int a, float p) {
        // Drop shadow
        mShadowPaint.setColor(Color.argb(Math.round((44 + 38 * blend) * a / 255f), 0, 0, 0));
        canvas.drawCircle(ix, iy + dp(2.5f), r + dp(1.5f), mShadowPaint);

        // Liquid glass orb background smoothly blending into terracotta glow on focus
        int idleTop = mTheme.isDark
                ? Color.argb(Math.round(168 * a / 255f), 46, 46, 60)
                : Color.argb(Math.round(186 * a / 255f), 255, 255, 255);
        int idleBot = mTheme.isDark
                ? Color.argb(Math.round(126 * a / 255f), 22, 22, 30)
                : Color.argb(Math.round(138 * a / 255f), 238, 236, 230);
        int hotTop = Color.argb(Math.round(234 * a / 255f), 232, 118, 80);
        int hotBot = Color.argb(Math.round(212 * a / 255f), 196, 78, 44);
        int fillTop = blendColor(idleTop, hotTop, blend);
        int fillBot = blendColor(idleBot, hotBot, blend);

        mGlassFillPaint.setShader(new LinearGradient(
                ix, iy - r, ix, iy + r, fillTop, fillBot, Shader.TileMode.CLAMP));
        canvas.drawCircle(ix, iy, r, mGlassFillPaint);
        mGlassFillPaint.setShader(null);

        // Top specular glass highlight
        mSpecPaint.setShader(new RadialGradient(
                ix - r * 0.25f, iy - r * 0.45f, r * 0.9f,
                Color.argb(Math.round((115 - 20 * blend) * a / 255f), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(ix, iy, r - dp(1), mSpecPaint);
        mSpecPaint.setShader(null);

        // Refractive glass rim
        int rimTop = Color.argb(Math.round((215 + 40 * blend) * a / 255f), 255, 255, 255);
        int rimBot = Color.argb(Math.round((70 + 70 * blend) * a / 255f), 255, 255, 255);
        mGlassRimPaint.setStrokeWidth(dp(1.15f + 0.55f * blend));
        mGlassRimPaint.setShader(new LinearGradient(
                ix, iy - r, ix, iy + r, rimTop, rimBot, Shader.TileMode.CLAMP));
        canvas.drawCircle(ix, iy, r - dp(0.6f), mGlassRimPaint);
        mGlassRimPaint.setShader(null);

        // Crisp icon centered in the glass sphere (crisp white once focused/merging)
        if (item.icon != null) {
            int half = Math.round(dp(9.5f) * (1f + 0.14f * blend));
            item.icon.setBounds(
                    Math.round(ix) - half, Math.round(iy) - half,
                    Math.round(ix) + half, Math.round(iy) + half);
            int idleIcon = mTheme.isDark ? Color.parseColor("#F4F4F6") : Color.parseColor("#1D1D22");
            int iconColor = hovered ? Color.WHITE : blendColor(idleIcon, Color.WHITE, blend);
            item.icon.setTint(Color.argb(a, Color.red(iconColor),
                    Color.green(iconColor), Color.blue(iconColor)));
            item.icon.draw(canvas);
        }

        // Compact frosted pill directly under each icon (hidden when compact icon-only mode is on)
        if (!mHideLabels && p > 0.55f) {
            drawShortLabelPill(canvas, item.shortLabel, ix, iy, r, hovered, a, p);
        }
    }

    private static int blendColor(int c1, int c2, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = Math.round(Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * t);
        int r = Math.round(Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t);
        int g = Math.round(Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t);
        int b = Math.round(Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t);
        return Color.argb(a, r, g, b);
    }

    private void drawHoverBanner(Canvas canvas) {
        String text = null;
        if (mHoveringClose) {
            text = "松手关闭悬浮球";
        } else if (mHoveredIndex >= 0 && mHoveredIndex < mItems.length) {
            text = (mStickyOpen ? "" : "松手打开 · ") + mItems[mHoveredIndex].fullLabel;
        } else if (!mStickyOpen && mExpandProgress > 0.7f) {
            text = "滑动至图标松手打开";
        }
        if (text == null) return;

        float cx = getWidth() / 2f;
        float topY = Math.max(mInsetTop + dp(16), dp(54));
        float tw = mBannerTextPaint.measureText(text);
        float pillW = tw + dp(34);
        float pillH = dp(38);
        mTempRectF.set(cx - pillW / 2f, topY, cx + pillW / 2f, topY + pillH);

        // Glass banner pill
        int bgTop = mHoveringClose
                ? Color.argb(215, 220, 68, 68)
                : (mHoveredIndex >= 0
                        ? Color.argb(215, 212, 91, 53)
                        : (mTheme.isDark ? Color.argb(175, 28, 28, 36) : Color.argb(200, 255, 255, 255)));
        int bgBot = mHoveringClose
                ? Color.argb(190, 185, 42, 42)
                : (mHoveredIndex >= 0
                        ? Color.argb(195, 186, 72, 38)
                        : (mTheme.isDark ? Color.argb(145, 18, 18, 24) : Color.argb(165, 242, 240, 235)));
        mGlassFillPaint.setShader(new LinearGradient(
                cx, mTempRectF.top, cx, mTempRectF.bottom, bgTop, bgBot, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(mTempRectF, pillH / 2f, pillH / 2f, mGlassFillPaint);
        mGlassFillPaint.setShader(null);

        mGlassRimPaint.setStrokeWidth(dp(1.1f));
        mGlassRimPaint.setShader(new LinearGradient(
                cx, mTempRectF.top, cx, mTempRectF.bottom,
                Color.argb(200, 255, 255, 255), Color.argb(70, 255, 255, 255),
                Shader.TileMode.CLAMP));
        canvas.drawRoundRect(mTempRectF, pillH / 2f, pillH / 2f, mGlassRimPaint);
        mGlassRimPaint.setShader(null);

        boolean lightText = mHoveringClose || mHoveredIndex >= 0 || mTheme.isDark;
        mBannerTextPaint.setColor(lightText ? Color.WHITE : mTheme.textPrimary);
        Paint.FontMetrics fm = mBannerTextPaint.getFontMetrics();
        float baseline = mTempRectF.centerY() - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, cx, baseline, mBannerTextPaint);
    }

    private void drawCloseZone(Canvas canvas, float progress, float fusion) {
        float cx = closeZoneCx();
        float cy = closeZoneCy();
        float blend = Math.max(mHoveringClose ? 1f : 0f, fusion);
        float r = mCloseRadius * (1.0f + 0.24f * blend) * Math.min(1f, progress);
        int a = Math.max(0, Math.min(255, Math.round(255 * Math.min(1f, progress))));

        int idleFill = mTheme.isDark
                ? Color.argb(Math.round(145 * a / 255f), 34, 34, 44)
                : Color.argb(Math.round(168 * a / 255f), 255, 255, 255);
        int hotFill = Color.argb(Math.round(220 * a / 255f), 220, 62, 62);
        mGlassFillPaint.setColor(blendColor(idleFill, hotFill, blend));
        canvas.drawCircle(cx, cy, r, mGlassFillPaint);

        mGlassRimPaint.setStrokeWidth(dp(1.2f + 0.4f * blend));
        mGlassRimPaint.setColor(Color.argb(Math.round(200 * a / 255f), 255, 255, 255));
        canvas.drawCircle(cx, cy, r - dp(0.6f), mGlassRimPaint);

        if (mCloseIcon != null) {
            int half = Math.round(dp(10) * (1f + 0.15f * blend));
            mCloseIcon.setBounds(
                    Math.round(cx) - half, Math.round(cy) - half,
                    Math.round(cx) + half, Math.round(cy) + half);
            int idleTint = mTheme.isDark ? Color.WHITE : mTheme.textPrimary;
            int tint = blendColor(idleTint, Color.WHITE, blend);
            mCloseIcon.setTint(Color.argb(a, Color.red(tint), Color.green(tint), Color.blue(tint)));
            mCloseIcon.draw(canvas);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        ensureOrbInitialized();
        float x = ev.getX();
        float y = ev.getY();
        mTouchX = x;
        mTouchY = y;

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = x;
                mDownY = y;
                mDownOrbCx = mOrbCx;
                mDownOrbCy = mOrbCy;
                mLongPressFired = false;
                mDraggingOrb = false;
                mHoveringClose = false;
                wakeOrbAlpha();

                if (mMenuOpen && mStickyOpen) {
                    // Sticky menu mode: check item tap, close zone tap, or outside tap
                    int hit = hitTestMenuItem(x, y, dp(10));
                    if (hit >= 0) {
                        mHoveredIndex = hit;
                        invalidate();
                        return true;
                    }
                    if (hitTestCloseZone(x, y)) {
                        mHoveringClose = true;
                        invalidate();
                        return true;
                    }
                    // Tap orb or blank space folds menu cleanly
                    collapseMenu();
                    return true;
                }

                mPointerInsideOrb = dist(x, y, mOrbCx, mOrbCy) <= mOrbRadius + dp(14);
                if (!mPointerInsideOrb) {
                    return false;
                }
                mHandler.removeCallbacks(mLongPressRunnable);
                mHandler.postDelayed(mLongPressRunnable, LONG_PRESS_MS);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (mMenuOpen && mStickyOpen) {
                    int hit = hitTestMenuItem(x, y, dp(10));
                    boolean closeHit = hitTestCloseZone(x, y);
                    if (hit != mHoveredIndex || closeHit != mHoveringClose) {
                        mHoveredIndex = hit;
                        mHoveringClose = closeHit;
                        invalidate();
                    }
                    return true;
                }

                if (mLongPressFired && mMenuOpen) {
                    // Move the main liquid-glass Zixiao orb smoothly with the finger toward buttons
                    int w = getWidth();
                    int h = getHeight();
                    mDragOrbX = Math.max(mOrbRadius, Math.min(w - mOrbRadius, x));
                    mDragOrbY = Math.max(mInsetTop + mOrbRadius,
                            Math.min(h - mInsetBottom - mOrbRadius, y));

                    boolean closeHit = hitTestCloseZone(mDragOrbX, mDragOrbY);
                    int hit = closeHit ? -1 : hitTestDragMenuItem(mDragOrbX, mDragOrbY);
                    if (hit != mHoveredIndex) {
                        mHoveredIndex = hit;
                        if (hit >= 0) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    }
                    if (closeHit != mHoveringClose) {
                        mHoveringClose = closeHit;
                        if (closeHit) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    }
                    invalidate();
                    return true;
                }

                if (mPointerInsideOrb) {
                    float moveDist = dist(x, y, mDownX, mDownY);
                    if (!mDraggingOrb && moveDist > dp(10)) {
                        // User started dragging orb before long-press threshold -> reposition orb
                        mHandler.removeCallbacks(mLongPressRunnable);
                        mDraggingOrb = true;
                        mListener.onTouchableAreaChanged();
                    }
                    if (mDraggingOrb) {
                        mOrbCx = mDownOrbCx + (x - mDownX);
                        mOrbCy = mDownOrbCy + (y - mDownY);
                        clampOrbPosition();
                        boolean nearClose = hitTestCloseZone(mOrbCx, mOrbCy);
                        if (nearClose != mHoveringClose) {
                            mHoveringClose = nearClose;
                            if (nearClose) {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            }
                        }
                        invalidate();
                    }
                    return true;
                }
                return false;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mHandler.removeCallbacks(mLongPressRunnable);
                boolean isUp = ev.getActionMasked() == MotionEvent.ACTION_UP;

                if (mMenuOpen && mStickyOpen) {
                    if (isUp && mHoveringClose) {
                        collapseMenu();
                        mListener.onCloseRequested();
                    } else if (isUp && mHoveredIndex >= 0 && mHoveredIndex < mItems.length) {
                        String id = mItems[mHoveredIndex].id;
                        collapseMenu();
                        mListener.onActionTriggered(id);
                    } else {
                        mHoveredIndex = -1;
                        mHoveringClose = false;
                        invalidate();
                    }
                    return true;
                }

                if (mLongPressFired && mMenuOpen) {
                    int selected = mHoveredIndex;
                    boolean close = mHoveringClose;
                    mLongPressFired = false;
                    mPointerInsideOrb = false;
                    mDragOrbX = mMenuAnchorX;
                    mDragOrbY = mMenuAnchorY;
                    collapseMenu();
                    if (isUp && close) {
                        mListener.onCloseRequested();
                    } else if (isUp && selected >= 0 && selected < mItems.length) {
                        mListener.onActionTriggered(mItems[selected].id);
                    }
                    return true;
                }

                if (mDraggingOrb) {
                    boolean close = isUp && mHoveringClose;
                    mDraggingOrb = false;
                    mHoveringClose = false;
                    mPointerInsideOrb = false;
                    if (close) {
                        mListener.onCloseRequested();
                    } else {
                        snapOrbToEdge();
                    }
                    return true;
                }

                if (mPointerInsideOrb && isUp) {
                    // Clean short tap on orb -> toggle sticky clickable glass arc menu
                    mPointerInsideOrb = false;
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    openMenu(true);
                    return true;
                }
                mPointerInsideOrb = false;
                scheduleIdleDim();
                return false;

            default:
                return false;
        }
    }

    private void snapOrbToEdge() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        mOnRight = (mOrbCx >= w / 2f);
        float targetX = mOnRight ? (w - mEdgeMargin - mOrbRadius) : (mEdgeMargin + mOrbRadius);
        TaskStore.saveOrbPosition(getContext(), mOnRight, mOrbCy / Math.max(1f, h));

        if (mSnapAnim != null) mSnapAnim.cancel();
        mSnapAnim = ValueAnimator.ofFloat(mOrbCx, targetX);
        mSnapAnim.setDuration(180);
        mSnapAnim.addUpdateListener(a -> {
            mOrbCx = (float) a.getAnimatedValue();
            invalidate();
        });
        mSnapAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                scheduleIdleDim();
                mListener.onTouchableAreaChanged();
            }
        });
        mSnapAnim.start();
    }

    private int hitTestMenuItem(float x, float y, float extraSlop) {
        float bestDist = mItemRadius + extraSlop;
        int best = -1;
        for (int i = 0; i < mItems.length; i++) {
            float d = dist(x, y, mItems[i].cx, mItems[i].cy);
            if (d <= bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Forgiving hit-test for long-press drag: direct hit on any icon wins immediately;
     * otherwise once the finger leaves the orb body toward the arc, snap to the nearest
     * icon within generous reach so single-thumb flicks feel effortless.
     */
    private int hitTestDragMenuItem(float x, float y) {
        int direct = hitTestMenuItem(x, y, dp(20));
        if (direct >= 0) return direct;
        float anchorX = (mMenuAnchorX >= 0) ? mMenuAnchorX : mOrbCx;
        float anchorY = (mMenuAnchorY >= 0) ? mMenuAnchorY : mOrbCy;
        float fromAnchor = dist(x, y, anchorX, anchorY);
        if (fromAnchor < mOrbRadius * 0.88f || fromAnchor > mArcRadius + mItemRadius + dp(72)) {
            return -1;
        }
        // Only snap when sliding toward the interior side where the arc lives
        if (mOnRight && x > anchorX + dp(18)) return -1;
        if (!mOnRight && x < anchorX - dp(18)) return -1;

        float best = Float.MAX_VALUE;
        int bestIdx = -1;
        for (int i = 0; i < mItems.length; i++) {
            float d = dist(x, y, mItems[i].cx, mItems[i].cy);
            if (d < best) {
                best = d;
                bestIdx = i;
            }
        }
        return best <= mArcRadius * 0.78f ? bestIdx : -1;
    }

    private boolean hitTestCloseZone(float x, float y) {
        return dist(x, y, closeZoneCx(), closeZoneCy()) <= mCloseRadius + dp(20);
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        return (float) Math.hypot(x2 - x1, y2 - y1);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private float sp(float v) {
        return v * getResources().getDisplayMetrics().scaledDensity;
    }
}
