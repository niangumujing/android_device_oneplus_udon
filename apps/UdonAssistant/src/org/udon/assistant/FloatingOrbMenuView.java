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
        mMenuOpen = true;
        mStickyOpen = sticky;
        mHoveredIndex = -1;
        mHoveringClose = false;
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

        float anchorX = mOrbCx;
        float minSafeY = Math.max(mInsetTop + dp(72), dp(120)) + mArcRadius * 0.55f;
        float maxSafeY = h - Math.max(mInsetBottom + dp(92), dp(128)) - mArcRadius * 0.55f;
        float anchorY = Math.max(minSafeY, Math.min(maxSafeY, mOrbCy));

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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        ensureOrbInitialized();

        // 1. Bottom close drop zone when dragging orb or holding radial menu
        if (mDraggingOrb || (mMenuOpen && mExpandProgress > 0.1f)) {
            drawCloseZone(canvas, mDraggingOrb ? 1f : mExpandProgress);
        }

        // 2. Radial glass icon menu items
        if (mExpandProgress > 0.01f) {
            computeArcLayout();
            drawMenuItems(canvas);
            drawHoverBanner(canvas);
        }

        // 3. Main liquid-glass Zixiao orb
        drawMainOrb(canvas);
    }

    private void drawMainOrb(Canvas canvas) {
        int alpha = Math.round(255 * (mMenuOpen || mDraggingOrb ? 1f : mOrbAlpha));
        float r = mOrbRadius * (mMenuOpen ? 0.96f : 1f);

        // Soft ambient drop shadow
        mShadowPaint.setColor(Color.argb(Math.round(52 * (alpha / 255f)), 0, 0, 0));
        canvas.drawCircle(mOrbCx, mOrbCy + dp(2.5f), r + dp(1.5f), mShadowPaint);

        // Frosted translucent glass body
        int topFill = mTheme.isDark
                ? Color.argb(Math.round(168 * alpha / 255f), 42, 42, 54)
                : Color.argb(Math.round(178 * alpha / 255f), 255, 255, 255);
        int botFill = mTheme.isDark
                ? Color.argb(Math.round(122 * alpha / 255f), 20, 20, 28)
                : Color.argb(Math.round(112 * alpha / 255f), 236, 234, 228);
        mGlassFillPaint.setShader(new LinearGradient(
                mOrbCx, mOrbCy - r, mOrbCx, mOrbCy + r, topFill, botFill, Shader.TileMode.CLAMP));
        canvas.drawCircle(mOrbCx, mOrbCy, r, mGlassFillPaint);
        mGlassFillPaint.setShader(null);

        // Embedded chibi avatar with translucent glass feel
        if (mAvatarBitmap != null && mAvatarShader != null) {
            float avR = r - dp(5.5f);
            float scale = (avR * 2f) / Math.min(mAvatarBitmap.getWidth(), mAvatarBitmap.getHeight());
            mAvatarMatrix.reset();
            mAvatarMatrix.setScale(scale, scale);
            mAvatarMatrix.postTranslate(
                    mOrbCx - mAvatarBitmap.getWidth() * scale / 2f,
                    mOrbCy - mAvatarBitmap.getHeight() * scale / 2f);
            mAvatarShader.setLocalMatrix(mAvatarMatrix);
            mAvatarPaint.setAlpha(Math.round(225 * (alpha / 255f)));
            canvas.drawCircle(mOrbCx, mOrbCy, avR, mAvatarPaint);
        }

        // Specular liquid-glass top crescent sheen
        mSpecPaint.setShader(new RadialGradient(
                mOrbCx - r * 0.25f, mOrbCy - r * 0.45f, r * 0.9f,
                Color.argb(Math.round(125 * (alpha / 255f)), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(mOrbCx, mOrbCy, r - dp(1), mSpecPaint);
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
                mOrbCx, mOrbCy - r, mOrbCx, mOrbCy + r, rimTop, rimBot, Shader.TileMode.CLAMP));
        canvas.drawCircle(mOrbCx, mOrbCy, r - dp(0.7f), mGlassRimPaint);
        mGlassRimPaint.setShader(null);

        // Background ComputerControl active dot
        if (mBgActive) {
            float dotR = dp(5.2f);
            float dx = mOrbCx + r * 0.65f;
            float dy = mOrbCy - r * 0.65f;
            mDotPaint.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, dotR + dp(1.4f), mDotPaint);
            mDotPaint.setColor(mBgRunning ? mTheme.green : mTheme.amber);
            canvas.drawCircle(dx, dy, dotR, mDotPaint);
        }
    }

    private void drawMenuItems(Canvas canvas) {
        float p = Math.max(0f, mExpandProgress);

        // Soft glass indicator beam from orb to hovered icon during long-press drag
        if (mHoveredIndex >= 0 && mHoveredIndex < mItems.length) {
            MenuItem hi = mItems[mHoveredIndex];
            float ix = mOrbCx + (hi.cx - mOrbCx) * p;
            float iy = mOrbCy + (hi.cy - mOrbCy) * p;
            mBeamPaint.setShader(new LinearGradient(mOrbCx, mOrbCy, ix, iy,
                    Color.argb(60, 226, 112, 74), Color.argb(200, 226, 112, 74),
                    Shader.TileMode.CLAMP));
            canvas.drawLine(mOrbCx, mOrbCy, ix, iy, mBeamPaint);
            mBeamPaint.setShader(null);
        }

        for (int i = 0; i < mItems.length; i++) {
            MenuItem item = mItems[i];
            boolean hovered = (i == mHoveredIndex);
            float ix = mOrbCx + (item.cx - mOrbCx) * p;
            float iy = mOrbCy + (item.cy - mOrbCy) * p;
            float scale = (0.45f + 0.55f * Math.min(1.08f, p)) * (hovered ? 1.20f : 1.0f);
            float r = mItemRadius * scale;
            int a = Math.max(0, Math.min(255, Math.round(255 * Math.min(1f, p * 1.3f))));

            // Drop shadow
            mShadowPaint.setColor(Color.argb(Math.round((hovered ? 78 : 44) * a / 255f), 0, 0, 0));
            canvas.drawCircle(ix, iy + dp(2.5f), r + dp(1.5f), mShadowPaint);

            // Liquid glass orb background (accented terracotta glass on hover)
            int fillTop;
            int fillBot;
            if (hovered) {
                fillTop = Color.argb(Math.round(230 * a / 255f), 232, 118, 80);
                fillBot = Color.argb(Math.round(205 * a / 255f), 196, 78, 44);
            } else if (mTheme.isDark) {
                fillTop = Color.argb(Math.round(168 * a / 255f), 46, 46, 60);
                fillBot = Color.argb(Math.round(126 * a / 255f), 22, 22, 30);
            } else {
                fillTop = Color.argb(Math.round(186 * a / 255f), 255, 255, 255);
                fillBot = Color.argb(Math.round(138 * a / 255f), 238, 236, 230);
            }
            mGlassFillPaint.setShader(new LinearGradient(
                    ix, iy - r, ix, iy + r, fillTop, fillBot, Shader.TileMode.CLAMP));
            canvas.drawCircle(ix, iy, r, mGlassFillPaint);
            mGlassFillPaint.setShader(null);

            // Top specular glass highlight
            mSpecPaint.setShader(new RadialGradient(
                    ix - r * 0.25f, iy - r * 0.45f, r * 0.9f,
                    Color.argb(Math.round((hovered ? 95 : 115) * a / 255f), 255, 255, 255),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP));
            canvas.drawCircle(ix, iy, r - dp(1), mSpecPaint);
            mSpecPaint.setShader(null);

            // Refractive glass rim
            int rimTop = hovered
                    ? Color.argb(a, 255, 255, 255)
                    : Color.argb(Math.round(215 * a / 255f), 255, 255, 255);
            int rimBot = Color.argb(Math.round(70 * a / 255f), 255, 255, 255);
            mGlassRimPaint.setStrokeWidth(dp(hovered ? 1.6f : 1.15f));
            mGlassRimPaint.setShader(new LinearGradient(
                    ix, iy - r, ix, iy + r, rimTop, rimBot, Shader.TileMode.CLAMP));
            canvas.drawCircle(ix, iy, r - dp(0.6f), mGlassRimPaint);
            mGlassRimPaint.setShader(null);

            // Crisp icon centered in the glass sphere
            if (item.icon != null) {
                int half = Math.round(dp(9.5f) * (hovered ? 1.14f : 1f));
                item.icon.setBounds(
                        Math.round(ix) - half, Math.round(iy) - half,
                        Math.round(ix) + half, Math.round(iy) + half);
                int iconColor = hovered ? Color.WHITE
                        : (mTheme.isDark ? Color.parseColor("#F4F4F6") : Color.parseColor("#1D1D22"));
                item.icon.setTint(Color.argb(a, Color.red(iconColor),
                        Color.green(iconColor), Color.blue(iconColor)));
                item.icon.draw(canvas);
            }

            // Compact frosted pill directly under each icon (hidden when compact icon-only mode is on)
            if (!mHideLabels && p > 0.55f) {
                int la = Math.round(a * Math.min(1f, (p - 0.55f) / 0.45f));
                float labelY = iy + r + dp(11f);
                float tw = mShortLabelPaint.measureText(item.shortLabel);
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
                canvas.drawText(item.shortLabel, ix, labelY, mShortLabelPaint);
            }
        }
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

    private void drawCloseZone(Canvas canvas, float progress) {
        float cx = closeZoneCx();
        float cy = closeZoneCy();
        float r = mCloseRadius * (mHoveringClose ? 1.24f : 1.0f) * Math.min(1f, progress);
        int a = Math.max(0, Math.min(255, Math.round(255 * Math.min(1f, progress))));

        int fill = mHoveringClose
                ? Color.argb(Math.round(220 * a / 255f), 220, 62, 62)
                : (mTheme.isDark
                        ? Color.argb(Math.round(145 * a / 255f), 34, 34, 44)
                        : Color.argb(Math.round(168 * a / 255f), 255, 255, 255));
        mGlassFillPaint.setColor(fill);
        canvas.drawCircle(cx, cy, r, mGlassFillPaint);

        mGlassRimPaint.setStrokeWidth(dp(1.2f));
        mGlassRimPaint.setColor(Color.argb(Math.round(190 * a / 255f), 255, 255, 255));
        canvas.drawCircle(cx, cy, r - dp(0.6f), mGlassRimPaint);

        if (mCloseIcon != null) {
            int half = Math.round(dp(10) * (mHoveringClose ? 1.15f : 1f));
            mCloseIcon.setBounds(
                    Math.round(cx) - half, Math.round(cy) - half,
                    Math.round(cx) + half, Math.round(cy) + half);
            int tint = mHoveringClose || mTheme.isDark ? Color.WHITE : mTheme.textPrimary;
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
                    // Long-press drag-to-select with generous directional snap so sliding toward
                    // any button effortlessly locks onto it; sliding back into the orb cancels.
                    boolean closeHit = hitTestCloseZone(x, y);
                    int hit = closeHit ? -1 : hitTestDragMenuItem(x, y);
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
        float fromOrb = dist(x, y, mOrbCx, mOrbCy);
        if (fromOrb < mOrbRadius * 0.88f || fromOrb > mArcRadius + mItemRadius + dp(72)) {
            return -1;
        }
        // Only snap when sliding toward the interior side where the arc lives
        if (mOnRight && x > mOrbCx + dp(18)) return -1;
        if (!mOnRight && x < mOrbCx - dp(18)) return -1;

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
