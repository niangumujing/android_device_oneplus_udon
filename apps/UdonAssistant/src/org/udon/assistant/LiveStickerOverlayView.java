package org.udon.assistant;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Touch-through viewfinder and floating glass bar for:
 * 1. Recording Live Photos / animated stickers as looping GIFs — the recording frame is drawn
 *    strictly OUTSIDE the crop rect and leaves the interior 100% touch-through so the user can
 *    long-press or tap the Live Photo right inside the box to play it!
 * 2. Showing a clean frosted-glass confirmation pill after saving a static PNG or animated GIF
 *    to Pictures/紫霄表情包 with one-tap Share (WeChat/QQ/etc.).
 */
final class LiveStickerOverlayView extends FrameLayout {
    interface Listener {
        void onStopRecording();
        void onCancelRecording();
        void onShareSaved(Uri uri, String mimeType);
        void onReselect();
        void onDoneToOrb();
        void onTouchableAreaChanged();
    }

    private final UdonTheme mTheme;
    private final Listener mListener;
    private final OuterFrameView mFrameView;
    private final LinearLayout mBar;
    private final View mRecDot;
    private final TextView mStatusText;
    private final TextView mPrimaryBtn;
    private final TextView mSecondaryBtn;
    private final TextView mCloseBtn;

    private final RectF mCropInView = new RectF();
    private boolean mShowFrame = false;
    private boolean mRecording = false;
    private Uri mSavedUri;
    private String mSavedMime;

    LiveStickerOverlayView(Context context, UdonTheme theme, Listener listener) {
        super(context);
        mTheme = theme;
        mListener = listener;
        setVisibility(GONE);

        mFrameView = new OuterFrameView(context);
        addView(mFrameView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mBar = new LinearLayout(context);
        mBar.setOrientation(LinearLayout.HORIZONTAL);
        mBar.setGravity(Gravity.CENTER_VERTICAL);
        mBar.setBackground(UdonTheme.roundRect(
                theme.surfaceElevated, theme.hairline, dp(1), dp(22)));
        mBar.setElevation(dp(10));
        mBar.setPadding(dp(12), dp(7), dp(10), dp(7));
        mBar.setClickable(true);

        mRecDot = new View(context);
        mRecDot.setBackground(UdonTheme.circle(Color.parseColor("#EF4444")));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dLp.rightMargin = dp(8);
        mBar.addView(mRecDot, dLp);

        mStatusText = new TextView(context);
        mStatusText.setTextColor(theme.textPrimary);
        mStatusText.setTextSize(12.5f);
        mStatusText.setTypeface(UdonTheme.FONT_MEDIUM);
        mStatusText.setMaxLines(1);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.rightMargin = dp(8);
        mBar.addView(mStatusText, sLp);

        mPrimaryBtn = pillBtn("完成", true);
        mSecondaryBtn = pillBtn("再选", false);
        mCloseBtn = pillBtn("×", false);
        mBar.addView(mPrimaryBtn);
        mBar.addView(mSecondaryBtn);
        mBar.addView(mCloseBtn);

        LayoutParams barLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(56);
        addView(mBar, barLp);
    }

    private TextView pillBtn(String text, boolean accent) {
        TextView tv = new TextView(getContext());
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(UdonTheme.FONT_MEDIUM);
        tv.setTextColor(accent ? Color.WHITE : mTheme.textPrimary);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setBackground(UdonTheme.roundRect(
                accent ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(14)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    void showRecording(Rect cropInView, int insetTop, int insetBottom) {
        mCropInView.set(cropInView);
        mShowFrame = true;
        mRecording = true;
        mSavedUri = null;
        mSavedMime = null;

        mRecDot.setVisibility(VISIBLE);
        mStatusText.setText("长按画面播实况 · 0.0s");
        mPrimaryBtn.setText("完成");
        mPrimaryBtn.setVisibility(VISIBLE);
        mPrimaryBtn.setOnClickListener(v -> mListener.onStopRecording());
        mSecondaryBtn.setVisibility(GONE);
        mCloseBtn.setVisibility(VISIBLE);
        mCloseBtn.setOnClickListener(v -> mListener.onCancelRecording());

        positionBarAwayFromCrop(cropInView, insetTop, insetBottom);
        setVisibility(VISIBLE);
        mFrameView.invalidate();
        post(mListener::onTouchableAreaChanged);
    }

    void updateRecordingProgress(int frames, float elapsedSec, float maxSec) {
        if (!mRecording) return;
        mStatusText.setText(String.format(Locale.US, "录实况 %.1f/%.0fs (%d帧)",
                elapsedSec, maxSec, frames));
        mRecDot.setAlpha((frames % 4) < 2 ? 1f : 0.35f);
        mFrameView.invalidate();
    }

    void showEncoding() {
        mRecording = false;
        mShowFrame = false;
        mRecDot.setVisibility(GONE);
        mStatusText.setText("正在生成循环动图表情包…");
        mPrimaryBtn.setVisibility(GONE);
        mSecondaryBtn.setVisibility(GONE);
        mCloseBtn.setVisibility(GONE);
        mFrameView.invalidate();
        post(mListener::onTouchableAreaChanged);
    }

    void showSavedResult(StickerMediaSaver.SaveResult result, int insetTop) {
        mRecording = false;
        mShowFrame = false;
        mSavedUri = result.uri;
        mSavedMime = result.mimeType;

        mRecDot.setVisibility(GONE);
        mStatusText.setText(result.summary);
        mPrimaryBtn.setText("分享");
        mPrimaryBtn.setVisibility(VISIBLE);
        mPrimaryBtn.setOnClickListener(v -> mListener.onShareSaved(mSavedUri, mSavedMime));
        mSecondaryBtn.setText("再选");
        mSecondaryBtn.setVisibility(VISIBLE);
        mSecondaryBtn.setOnClickListener(v -> mListener.onReselect());
        mCloseBtn.setVisibility(VISIBLE);
        mCloseBtn.setOnClickListener(v -> mListener.onDoneToOrb());

        LayoutParams lp = (LayoutParams) mBar.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = insetTop + dp(12);
        lp.bottomMargin = 0;
        mBar.setLayoutParams(lp);

        setVisibility(VISIBLE);
        mFrameView.invalidate();
        post(mListener::onTouchableAreaChanged);
    }

    void hide() {
        mRecording = false;
        mShowFrame = false;
        setVisibility(GONE);
    }

    void collectTouchableRects(List<Rect> out) {
        // ONLY the compact floating glass bar captures touches; the crop interior is 100% pass-through!
        if (getVisibility() != VISIBLE || mBar.getWidth() <= 0 || mBar.getHeight() <= 0) return;
        int[] loc = new int[2];
        mBar.getLocationInWindow(loc);
        out.add(new Rect(loc[0], loc[1], loc[0] + mBar.getWidth(), loc[1] + mBar.getHeight()));
    }

    private void positionBarAwayFromCrop(Rect crop, int insetTop, int insetBottom) {
        int h = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
        LayoutParams lp = (LayoutParams) mBar.getLayoutParams();
        int topSafe = insetTop + dp(12);
        int barEstH = dp(52);
        if (crop.top - topSafe >= barEstH + dp(16)) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.topMargin = Math.max(topSafe, crop.top - barEstH - dp(14));
            lp.bottomMargin = 0;
        } else if (h - insetBottom - crop.bottom >= barEstH + dp(16)) {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.topMargin = Math.min(h - insetBottom - barEstH - dp(10), crop.bottom + dp(14));
            lp.bottomMargin = 0;
        } else {
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.topMargin = topSafe;
            lp.bottomMargin = 0;
        }
        mBar.setLayoutParams(lp);
    }

    private int dp(int v) {
        return UdonTheme.dp(getContext(), v);
    }

    private final class OuterFrameView extends View {
        private final Paint mDashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mOuter = new RectF();

        OuterFrameView(Context context) {
            super(context);
            mDashPaint.setStyle(Paint.Style.STROKE);
            mDashPaint.setStrokeWidth(dp(2));
            mDashPaint.setColor(mTheme.accent);
            mDashPaint.setPathEffect(new DashPathEffect(new float[]{dp(7), dp(5)}, 0));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!mShowFrame || mCropInView.isEmpty()) return;
            // Offset strictly OUTSIDE the crop rect so the recorded GIF frames never contain our border!
            float outset = dp(4);
            mOuter.set(
                    mCropInView.left - outset,
                    mCropInView.top - outset,
                    mCropInView.right + outset,
                    mCropInView.bottom + outset);
            canvas.drawRoundRect(mOuter, dp(10), dp(10), mDashPaint);
        }
    }
}
