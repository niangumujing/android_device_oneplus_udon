package org.udon.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen region selection overlay over a frozen screenshot.
 * Supports freehand drag-to-select, corner resizing, dragging the selection box,
 * one-tap full-screen selection, and quick vision/translate actions.
 */
final class RegionSelectOverlayView extends FrameLayout {
    interface Listener {
        void onActionSelected(String action, Rect cropRectInScreen);
        void onCancelled();
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_NEW = 1;
    private static final int MODE_MOVE = 2;
    private static final int MODE_RESIZE_TL = 3;
    private static final int MODE_RESIZE_TR = 4;
    private static final int MODE_RESIZE_BL = 5;
    private static final int MODE_RESIZE_BR = 6;

    private final UdonTheme mTheme;
    private final Listener mListener;
    private final SelectionCanvas mCanvasView;
    private final LinearLayout mActionBar;
    private final TextView mHintPill;

    private Bitmap mScreenBitmap;
    private final List<RectF> mDetectedInView = new ArrayList<>();
    private final List<Rect> mDetectedInScreen = new ArrayList<>();
    private final RectF mSel = new RectF();
    private boolean mHasSelection = false;
    private int mDragMode = MODE_NONE;
    private float mDownX;
    private float mDownY;
    private boolean mMovedSinceDown = false;
    private final RectF mStartSel = new RectF();

    RegionSelectOverlayView(Context context, UdonTheme theme, Listener listener) {
        super(context);
        mTheme = theme;
        mListener = listener;
        setVisibility(GONE);

        mCanvasView = new SelectionCanvas(context);
        addView(mCanvasView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top floating hint pill
        mHintPill = new TextView(context);
        mHintPill.setText("手指拖拽框选区域 · 或直接点「选全屏」");
        mHintPill.setTextColor(Color.WHITE);
        mHintPill.setTextSize(13);
        mHintPill.setTypeface(UdonTheme.FONT_MEDIUM);
        mHintPill.setPadding(dp(14), dp(8), dp(14), dp(8));
        mHintPill.setBackground(UdonTheme.roundRect(
                Color.parseColor("#CC17171C"), Color.parseColor("#44FFFFFF"), dp(1), dp(20)));
        LayoutParams hintLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hintLp.topMargin = dp(52);
        addView(mHintPill, hintLp);

        // Bottom floating action bar
        mActionBar = buildActionBar();
        LayoutParams barLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        barLp.bottomMargin = dp(40);
        barLp.leftMargin = dp(12);
        barLp.rightMargin = dp(12);
        addView(mActionBar, barLp);
    }

    private LinearLayout buildActionBar() {
        LinearLayout outer = new LinearLayout(getContext());
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setGravity(Gravity.CENTER_VERTICAL);
        outer.setBackground(UdonTheme.roundRect(
                mTheme.surfaceElevated, mTheme.hairline, dp(1), dp(24)));
        outer.setElevation(dp(8));
        outer.setPadding(dp(8), dp(6), dp(8), dp(6));

        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        row.addView(chip("存图", true, () -> dispatchAction("save_img")));
        row.addView(chip("录动图", true, () -> dispatchAction("record_gif")));
        row.addView(chip("贴边", false, this::tightenSelectionToImageEdges));
        row.addView(chip("翻译", false, () -> dispatchAction("translate")));
        row.addView(chip("识图", false, () -> dispatchAction("explain")));
        row.addView(chip("提文字", false, () -> dispatchAction("ocr")));
        row.addView(chip("解题", false, () -> dispatchAction("solve")));
        row.addView(chip("问一问", false, () -> dispatchAction("custom")));
        row.addView(chip("选全屏", false, this::selectFullScreen));
        row.addView(chip("取消", false, () -> mListener.onCancelled()));

        scroll.addView(row);
        outer.addView(scroll);
        return outer;
    }

    private TextView chip(String label, boolean accent, Runnable onClick) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextSize(13);
        tv.setTypeface(UdonTheme.FONT_MEDIUM);
        tv.setTextColor(accent ? Color.WHITE : mTheme.textPrimary);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        tv.setBackground(UdonTheme.roundRect(
                accent ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(16)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    void show(Bitmap screenshot, List<Rect> assistImageBounds, int insetTop, int insetBottom) {
        mScreenBitmap = screenshot;
        mHasSelection = false;
        mSel.setEmpty();
        mDetectedInScreen.clear();
        mDetectedInView.clear();

        LayoutParams hlp = (LayoutParams) mHintPill.getLayoutParams();
        hlp.topMargin = insetTop + dp(14);
        mHintPill.setLayoutParams(hlp);

        LayoutParams blp = (LayoutParams) mActionBar.getLayoutParams();
        blp.bottomMargin = insetBottom + dp(20);
        mActionBar.setLayoutParams(blp);

        // Run fast on-device image/sticker region detection (~15ms)
        if (screenshot != null && !screenshot.isRecycled()) {
            mDetectedInScreen.addAll(
                    SmartImageDetector.detectCandidates(screenshot, assistImageBounds));
        }

        if (!mDetectedInScreen.isEmpty()) {
            mHintPill.setText("已识别 " + mDetectedInScreen.size()
                    + " 处图片 · 点一下直接吸附，也可拖拽微调");
        } else {
            mHintPill.setText("手指拖拽框选区域 · 或点「贴边」自动去底色");
        }

        post(() -> {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            mapDetectedToView(w, h);
            if (!mHasSelection) {
                if (!mDetectedInView.isEmpty()) {
                    // Auto-snap to the most prominent detected sticker/image (prefer center-lower feed)
                    RectF best = pickDefaultCandidate(w, h);
                    mSel.set(best);
                    mHasSelection = true;
                } else {
                    mSel.set(w * 0.12f, h * 0.22f, w * 0.88f, h * 0.64f);
                    mHasSelection = true;
                }
                mCanvasView.invalidate();
            }
        });
        setVisibility(VISIBLE);
        mCanvasView.invalidate();
    }

    private void mapDetectedToView(int vw, int vh) {
        mDetectedInView.clear();
        if (mScreenBitmap == null || mScreenBitmap.isRecycled()) return;
        float sx = (float) vw / mScreenBitmap.getWidth();
        float sy = (float) vh / mScreenBitmap.getHeight();
        for (Rect r : mDetectedInScreen) {
            mDetectedInView.add(new RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy));
        }
    }

    private RectF pickDefaultCandidate(int vw, int vh) {
        RectF best = mDetectedInView.get(0);
        float bestScore = -1f;
        float cx = vw * 0.5f;
        float cy = vh * 0.52f;
        for (RectF rf : mDetectedInView) {
            float area = rf.width() * rf.height();
            float dist = (float) Math.hypot(rf.centerX() - cx, rf.centerY() - cy);
            float score = area / (1f + dist * 1.4f);
            if (score > bestScore) {
                bestScore = score;
                best = rf;
            }
        }
        return best;
    }

    private void tightenSelectionToImageEdges() {
        if (mScreenBitmap == null || mScreenBitmap.isRecycled()) return;
        Rect cur = computeScreenCropRect();
        if (cur == null || cur.isEmpty()) return;
        Rect tight = SmartImageDetector.refineTightBounds(mScreenBitmap, cur);
        int vw = getWidth();
        int vh = getHeight();
        if (tight != null && vw > 0 && vh > 0) {
            float sx = (float) vw / mScreenBitmap.getWidth();
            float sy = (float) vh / mScreenBitmap.getHeight();
            mSel.set(tight.left * sx, tight.top * sy, tight.right * sx, tight.bottom * sy);
            mHasSelection = true;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            mCanvasView.invalidate();
        }
    }

    void hide() {
        setVisibility(GONE);
        mScreenBitmap = null;
        mDetectedInScreen.clear();
        mDetectedInView.clear();
    }

    private void selectFullScreen() {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            mSel.set(0, 0, w, h);
            mHasSelection = true;
            mCanvasView.invalidate();
        }
    }

    private void dispatchAction(String action) {
        Rect crop = computeScreenCropRect();
        mListener.onActionSelected(action, crop);
    }

    private Rect computeScreenCropRect() {
        if (mScreenBitmap == null || mScreenBitmap.isRecycled()) return null;
        int vw = getWidth();
        int vh = getHeight();
        int bw = mScreenBitmap.getWidth();
        int bh = mScreenBitmap.getHeight();
        if (vw <= 0 || vh <= 0 || !mHasSelection || mSel.width() < dp(24) || mSel.height() < dp(24)) {
            return new Rect(0, 0, bw, bh);
        }
        float sx = (float) bw / vw;
        float sy = (float) bh / vh;
        int l = Math.max(0, Math.round(mSel.left * sx));
        int t = Math.max(0, Math.round(mSel.top * sy));
        int r = Math.min(bw, Math.round(mSel.right * sx));
        int b = Math.min(bh, Math.round(mSel.bottom * sy));
        return new Rect(l, t, Math.max(l + 1, r), Math.max(t + 1, b));
    }

    private int dp(int v) {
        return UdonTheme.dp(getContext(), v);
    }

    private final class SelectionCanvas extends View {
        private final Paint mScrimPaint = new Paint();
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCandidatePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect mSrcRect = new Rect();
        private final Rect mDstRect = new Rect();

        SelectionCanvas(Context context) {
            super(context);
            mScrimPaint.setColor(Color.parseColor("#88000000"));
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(dp(2));
            mBorderPaint.setColor(Color.WHITE);
            mHandlePaint.setStyle(Paint.Style.STROKE);
            mHandlePaint.setStrokeWidth(dp(4));
            mHandlePaint.setStrokeCap(Paint.Cap.ROUND);
            mHandlePaint.setColor(mTheme.accent);
            mCandidatePaint.setStyle(Paint.Style.STROKE);
            mCandidatePaint.setStrokeWidth(dp(1.6f));
            mCandidatePaint.setColor(Color.parseColor("#CCFFFFFF"));
            mCandidatePaint.setPathEffect(new DashPathEffect(new float[]{dp(6), dp(5)}, 0));
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (mScreenBitmap != null && !mScreenBitmap.isRecycled()) {
                mSrcRect.set(0, 0, mScreenBitmap.getWidth(), mScreenBitmap.getHeight());
                mDstRect.set(0, 0, w, h);
                canvas.drawBitmap(mScreenBitmap, mSrcRect, mDstRect, null);
            }
            if (!mHasSelection || mSel.isEmpty()) {
                canvas.drawRect(0, 0, w, h, mScrimPaint);
            } else {
                // Dim four sides around selection without extra offscreen layer allocation
                canvas.drawRect(0, 0, w, mSel.top, mScrimPaint);
                canvas.drawRect(0, mSel.bottom, w, h, mScrimPaint);
                canvas.drawRect(0, mSel.top, mSel.left, mSel.bottom, mScrimPaint);
                canvas.drawRect(mSel.right, mSel.top, w, mSel.bottom, mScrimPaint);
            }

            // Draw subtle dashed outlines around all other detected image/sticker regions so users can tap to snap
            float rCand = dp(8);
            for (RectF cand : mDetectedInView) {
                if (mHasSelection && Math.abs(cand.left - mSel.left) < dp(6)
                        && Math.abs(cand.top - mSel.top) < dp(6)
                        && Math.abs(cand.right - mSel.right) < dp(6)
                        && Math.abs(cand.bottom - mSel.bottom) < dp(6)) {
                    continue;
                }
                canvas.drawRoundRect(cand, rCand, rCand, mCandidatePaint);
            }

            if (!mHasSelection || mSel.isEmpty()) return;

            float r = dp(10);
            canvas.drawRoundRect(mSel, r, r, mBorderPaint);

            // Accent L-shaped corner handles
            float arm = Math.min(dp(18), Math.min(mSel.width(), mSel.height()) * 0.35f);
            float l = mSel.left;
            float t = mSel.top;
            float ri = mSel.right;
            float b = mSel.bottom;
            canvas.drawLine(l, t, l + arm, t, mHandlePaint);
            canvas.drawLine(l, t, l, t + arm, mHandlePaint);
            canvas.drawLine(ri, t, ri - arm, t, mHandlePaint);
            canvas.drawLine(ri, t, ri, t + arm, mHandlePaint);
            canvas.drawLine(l, b, l + arm, b, mHandlePaint);
            canvas.drawLine(l, b, l, b - arm, mHandlePaint);
            canvas.drawLine(ri, b, ri - arm, b, mHandlePaint);
            canvas.drawLine(ri, b, ri, b - arm, mHandlePaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            float x = ev.getX();
            float y = ev.getY();
            float hit = dp(28);
            int w = getWidth();
            int h = getHeight();
            float minSize = dp(44);

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = x;
                    mDownY = y;
                    mMovedSinceDown = false;
                    mStartSel.set(mSel);
                    if (mHasSelection) {
                        if (near(x, y, mSel.left, mSel.top, hit)) mDragMode = MODE_RESIZE_TL;
                        else if (near(x, y, mSel.right, mSel.top, hit)) mDragMode = MODE_RESIZE_TR;
                        else if (near(x, y, mSel.left, mSel.bottom, hit)) mDragMode = MODE_RESIZE_BL;
                        else if (near(x, y, mSel.right, mSel.bottom, hit)) mDragMode = MODE_RESIZE_BR;
                        else if (mSel.contains(x, y)) mDragMode = MODE_MOVE;
                        else mDragMode = MODE_NEW;
                    } else {
                        mDragMode = MODE_NEW;
                    }
                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    float dx = x - mDownX;
                    float dy = y - mDownY;
                    if (!mMovedSinceDown && Math.hypot(dx, dy) > dp(8)) {
                        mMovedSinceDown = true;
                        if (mDragMode == MODE_NEW) {
                            mSel.set(mDownX, mDownY, x, y);
                            mHasSelection = true;
                        }
                    }
                    if (!mMovedSinceDown) return true;
                    if (mDragMode == MODE_NEW) {
                        mSel.set(
                                clamp(Math.min(mDownX, x), 0, w),
                                clamp(Math.min(mDownY, y), 0, h),
                                clamp(Math.max(mDownX, x), 0, w),
                                clamp(Math.max(mDownY, y), 0, h));
                    } else if (mDragMode == MODE_MOVE) {
                        float nl = clamp(mStartSel.left + dx, 0, w - mStartSel.width());
                        float nt = clamp(mStartSel.top + dy, 0, h - mStartSel.height());
                        mSel.set(nl, nt, nl + mStartSel.width(), nt + mStartSel.height());
                    } else if (mDragMode == MODE_RESIZE_TL) {
                        mSel.left = clamp(mStartSel.left + dx, 0, mStartSel.right - minSize);
                        mSel.top = clamp(mStartSel.top + dy, 0, mStartSel.bottom - minSize);
                    } else if (mDragMode == MODE_RESIZE_TR) {
                        mSel.right = clamp(mStartSel.right + dx, mStartSel.left + minSize, w);
                        mSel.top = clamp(mStartSel.top + dy, 0, mStartSel.bottom - minSize);
                    } else if (mDragMode == MODE_RESIZE_BL) {
                        mSel.left = clamp(mStartSel.left + dx, 0, mStartSel.right - minSize);
                        mSel.bottom = clamp(mStartSel.bottom + dy, mStartSel.top + minSize, h);
                    } else if (mDragMode == MODE_RESIZE_BR) {
                        mSel.right = clamp(mStartSel.right + dx, mStartSel.left + minSize, w);
                        mSel.bottom = clamp(mStartSel.bottom + dy, mStartSel.top + minSize, h);
                    }
                    invalidate();
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!mMovedSinceDown) {
                        // Single tap: snap cleanly onto whichever detected image/sticker was tapped!
                        RectF tapped = findCandidateAt(x, y);
                        if (tapped != null) {
                            mSel.set(tapped);
                            mHasSelection = true;
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        }
                    } else if (mSel.width() < minSize || mSel.height() < minSize) {
                        float halfW = Math.min(w * 0.35f, dp(140));
                        float halfH = Math.min(h * 0.16f, dp(100));
                        float cx = clamp(x, halfW, w - halfW);
                        float cy = clamp(y, halfH, h - halfH);
                        mSel.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
                    }
                    mDragMode = MODE_NONE;
                    invalidate();
                    return true;
                default:
                    return false;
            }
        }

        private RectF findCandidateAt(float x, float y) {
            RectF best = null;
            float bestArea = Float.MAX_VALUE;
            float slop = dp(10);
            for (RectF rf : mDetectedInView) {
                if (x >= rf.left - slop && x <= rf.right + slop
                        && y >= rf.top - slop && y <= rf.bottom + slop) {
                    float area = rf.width() * rf.height();
                    if (area < bestArea) {
                        bestArea = area;
                        best = rf;
                    }
                }
            }
            return best;
        }

        private boolean near(float x, float y, float tx, float ty, float r) {
            return Math.abs(x - tx) <= r && Math.abs(y - ty) <= r;
        }

        private float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }
    }
}
