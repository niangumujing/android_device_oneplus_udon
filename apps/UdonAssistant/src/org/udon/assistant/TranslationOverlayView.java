package org.udon.assistant;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * In-place screen translation overlay.
 * Renders translated text patches directly over source bounding boxes, with a compact
 * floating control pill supporting:
 * - Target language cycling (中 / EN / 日 / 한)
 * - Press-and-hold original reveal
 * - Pass-through lock (touch passes straight through to foreground app for scrolling/reading)
 * - Side-by-side comparison sheet toggle
 * - One-tap re-capture & re-translate after scrolling
 */
final class TranslationOverlayView extends FrameLayout {
    interface Listener {
        void onTargetLangChanged(String newLang);
        void onSwitchToCompareSheet();
        void onRetranslate();
        void onAskAboutBlock(ModelClient.TranslationBlock block);
        void onClose();
        void onTouchableAreaChanged();
    }

    private static final String[] LANG_CODES = {"zh-CN", "en", "ja", "ko"};
    private static final String[] LANG_SHORT = {"译→中", "译→EN", "译→日", "译→한"};

    private final UdonTheme mTheme;
    private final Listener mListener;
    private final FrameLayout mBlocksLayer;
    private final LinearLayout mControlBar;
    private final TextView mLangChip;
    private final TextView mPassThroughChip;
    private final TextView mCompareOriginalChip;
    private final LinearLayout mBlockPopup;
    private final TextView mPopupSrc;
    private final TextView mPopupDst;
    private final TextView mPopupCopy;
    private final TextView mPopupAsk;

    private final List<View> mBlockViews = new ArrayList<>();
    private ModelClient.TranslationBlock mSelectedBlock;
    private String mTargetLang = "zh-CN";
    private boolean mPassThroughLocked = false;
    private boolean mShowingOriginal = false;

    TranslationOverlayView(Context context, UdonTheme theme, Listener listener) {
        super(context);
        mTheme = theme;
        mListener = listener;
        setVisibility(GONE);

        mBlocksLayer = new FrameLayout(context);
        addView(mBlocksLayer, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating top control pill
        mControlBar = new LinearLayout(context);
        mControlBar.setOrientation(LinearLayout.HORIZONTAL);
        mControlBar.setGravity(Gravity.CENTER_VERTICAL);
        mControlBar.setBackground(UdonTheme.roundRect(
                theme.surfaceElevated, theme.hairline, dp(1), dp(22)));
        mControlBar.setElevation(dp(8));
        mControlBar.setPadding(dp(8), dp(5), dp(8), dp(5));

        mLangChip = barChip("译→中", false);
        mLangChip.setOnClickListener(v -> cycleLang());
        mControlBar.addView(mLangChip);

        mCompareOriginalChip = barChip("原文", false);
        mCompareOriginalChip.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                setShowingOriginal(true);
                return true;
            } else if (ev.getActionMasked() == MotionEvent.ACTION_UP
                    || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                setShowingOriginal(false);
                return true;
            }
            return false;
        });
        mControlBar.addView(mCompareOriginalChip);

        mPassThroughChip = barChip("穿透", false);
        mPassThroughChip.setOnClickListener(v -> {
            mPassThroughLocked = !mPassThroughLocked;
            updatePassThroughChip();
            hideBlockPopup();
            mListener.onTouchableAreaChanged();
            Toast.makeText(getContext(),
                    mPassThroughLocked ? "已开启触摸穿透，可直接滑动前台页面" : "已恢复点击译文查看原文",
                    Toast.LENGTH_SHORT).show();
        });
        mControlBar.addView(mPassThroughChip);

        TextView sheetChip = barChip("对照", false);
        sheetChip.setOnClickListener(v -> {
            hideBlockPopup();
            mListener.onSwitchToCompareSheet();
        });
        mControlBar.addView(sheetChip);

        TextView reChip = barChip("再译", true);
        reChip.setOnClickListener(v -> {
            hideBlockPopup();
            mListener.onRetranslate();
        });
        mControlBar.addView(reChip);

        TextView closeChip = barChip("×", false);
        closeChip.setOnClickListener(v -> mListener.onClose());
        mControlBar.addView(closeChip);

        LayoutParams barLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(48);
        addView(mControlBar, barLp);

        // Lightweight bottom popup for inspecting/copying a tapped translation block
        mBlockPopup = new LinearLayout(context);
        mBlockPopup.setOrientation(LinearLayout.VERTICAL);
        mBlockPopup.setBackground(UdonTheme.roundRect(
                theme.surfaceElevated, theme.hairline, dp(1), dp(18)));
        mBlockPopup.setElevation(dp(10));
        mBlockPopup.setPadding(dp(14), dp(12), dp(14), dp(12));
        mBlockPopup.setVisibility(GONE);

        mPopupSrc = new TextView(context);
        mPopupSrc.setTextColor(theme.textSecondary);
        mPopupSrc.setTextSize(12);
        mPopupSrc.setMaxLines(3);
        mPopupSrc.setEllipsize(TextUtils.TruncateAt.END);
        mBlockPopup.addView(mPopupSrc);

        mPopupDst = new TextView(context);
        mPopupDst.setTextColor(theme.textPrimary);
        mPopupDst.setTextSize(14);
        mPopupDst.setTypeface(UdonTheme.FONT_MEDIUM);
        mPopupDst.setPadding(0, dp(4), 0, dp(8));
        mBlockPopup.addView(mPopupDst);

        LinearLayout popRow = new LinearLayout(context);
        popRow.setOrientation(LinearLayout.HORIZONTAL);
        popRow.setGravity(Gravity.END);

        mPopupCopy = barChip("复制译文", false);
        mPopupCopy.setOnClickListener(v -> {
            if (mSelectedBlock != null) {
                ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("紫霄译文", mSelectedBlock.dst));
                }
                Toast.makeText(getContext(), "已复制译文", Toast.LENGTH_SHORT).show();
            }
            hideBlockPopup();
        });
        mPopupAsk = barChip("追问紫霄", true);
        mPopupAsk.setOnClickListener(v -> {
            ModelClient.TranslationBlock blk = mSelectedBlock;
            hideBlockPopup();
            if (blk != null) mListener.onAskAboutBlock(blk);
        });
        TextView popDismiss = barChip("收起", false);
        popDismiss.setOnClickListener(v -> hideBlockPopup());

        popRow.addView(mPopupCopy);
        popRow.addView(mPopupAsk);
        popRow.addView(popDismiss);
        mBlockPopup.addView(popRow);

        LayoutParams popLp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        popLp.leftMargin = dp(16);
        popLp.rightMargin = dp(16);
        popLp.bottomMargin = dp(32);
        addView(mBlockPopup, popLp);
    }

    private TextView barChip(String label, boolean accent) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setTypeface(UdonTheme.FONT_MEDIUM);
        tv.setTextColor(accent ? Color.WHITE : mTheme.textPrimary);
        tv.setPadding(dp(9), dp(6), dp(9), dp(6));
        tv.setBackground(UdonTheme.roundRect(
                accent ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(14)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        tv.setLayoutParams(lp);
        return tv;
    }

    void show(ModelClient.TranslationResult result, Rect originInView, String targetLang,
            int insetTop, int insetBottom) {
        mTargetLang = targetLang;
        updateLangChip();
        updatePassThroughChip();
        setShowingOriginal(false);
        hideBlockPopup();

        LayoutParams barLp = (LayoutParams) mControlBar.getLayoutParams();
        barLp.topMargin = insetTop + dp(10);
        mControlBar.setLayoutParams(barLp);

        LayoutParams popLp = (LayoutParams) mBlockPopup.getLayoutParams();
        popLp.bottomMargin = insetBottom + dp(20);
        mBlockPopup.setLayoutParams(popLp);

        renderBlocks(result, originInView);
        setVisibility(VISIBLE);
        post(mListener::onTouchableAreaChanged);
    }

    void hide() {
        hideBlockPopup();
        mBlocksLayer.removeAllViews();
        mBlockViews.clear();
        setVisibility(GONE);
    }

    void collectTouchableRects(List<Rect> out) {
        if (getVisibility() != VISIBLE) return;
        addViewRect(mControlBar, out);
        if (mBlockPopup.getVisibility() == VISIBLE) {
            addViewRect(mBlockPopup, out);
        }
        if (!mPassThroughLocked && !mShowingOriginal) {
            for (View bv : mBlockViews) {
                addViewRect(bv, out);
            }
        }
    }

    private void addViewRect(View v, List<Rect> out) {
        if (v == null || v.getVisibility() != VISIBLE || v.getWidth() <= 0 || v.getHeight() <= 0) {
            return;
        }
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        out.add(new Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight()));
    }

    private void renderBlocks(ModelClient.TranslationResult result, Rect origin) {
        mBlocksLayer.removeAllViews();
        mBlockViews.clear();
        if (result == null || result.blocks.isEmpty()) return;

        int vw = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        int vh = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
        Rect base = (origin != null && !origin.isEmpty()) ? origin : new Rect(0, 0, vw, vh);

        List<ModelClient.TranslationBlock> sorted = new ArrayList<>(result.blocks);
        Collections.sort(sorted, Comparator.comparingInt(b -> b.y1));

        List<Rect> placed = new ArrayList<>();
        int padH = dp(6);
        int padV = dp(3);

        for (ModelClient.TranslationBlock b : sorted) {
            int l = base.left + Math.round(b.x1 * base.width() / 1000f);
            int t = base.top + Math.round(b.y1 * base.height() / 1000f);
            int r = base.left + Math.round(b.x2 * base.width() / 1000f);
            int bt = base.top + Math.round(b.y2 * base.height() / 1000f);

            int minW = dp(48);
            int minH = dp(24);
            if (r - l < minW) r = Math.min(vw - dp(6), l + minW);
            if (bt - t < minH) bt = Math.min(vh - dp(6), t + minH);
            l = Math.max(dp(4), Math.min(vw - minW, l));
            t = Math.max(dp(4), Math.min(vh - minH, t));

            Rect box = new Rect(l, t, Math.min(vw - dp(4), r), Math.min(vh - dp(4), bt));
            // Light vertical de-overlap against previously placed blocks
            for (Rect prev : placed) {
                if (horizOverlap(box, prev) && box.top < prev.bottom && box.bottom > prev.top) {
                    int shift = prev.bottom - box.top + dp(2);
                    if (box.bottom + shift <= vh - dp(8)) {
                        box.offset(0, shift);
                    }
                }
            }
            placed.add(box);

            TextView patch = new TextView(getContext());
            patch.setText(b.dst);
            patch.setTypeface(UdonTheme.FONT_REGULAR);
            patch.setPadding(padH, padV, padH, padV);
            patch.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            patch.setLineSpacing(0f, 1.08f);

            int fill = b.darkBg ? Color.parseColor("#E817171C") : Color.parseColor("#EEFAF9F5");
            int stroke = b.darkBg ? Color.parseColor("#44FFFFFF") : Color.parseColor("#33161618");
            int fg = b.darkBg ? Color.parseColor("#F4F4F6") : Color.parseColor("#161618");
            patch.setTextColor(fg);
            patch.setBackground(UdonTheme.roundRect(fill, stroke, dp(1), dp(8)));
            patch.setElevation(dp(2));

            // Estimate readable text size based on area vs character length
            float area = Math.max(1f, (box.width() - padH * 2f) * (box.height() - padV * 2f));
            float chars = Math.max(1f, b.dst.length());
            float density = getResources().getDisplayMetrics().density;
            float estSp = (float) Math.sqrt(area / (chars * 1.15f)) / density;
            float sp = Math.max(10.5f, Math.min(15f, estSp));
            patch.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);

            patch.setOnClickListener(v -> {
                if (!mPassThroughLocked) {
                    showBlockPopup(b);
                }
            });

            LayoutParams lp = new LayoutParams(box.width(), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = box.left;
            lp.topMargin = box.top;
            patch.setMinHeight(box.height());
            mBlocksLayer.addView(patch, lp);
            mBlockViews.add(patch);
        }
    }

    private boolean horizOverlap(Rect a, Rect b) {
        int overlap = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        int minW = Math.min(a.width(), b.width());
        return overlap > minW * 0.25f;
    }

    private void showBlockPopup(ModelClient.TranslationBlock block) {
        mSelectedBlock = block;
        mPopupSrc.setText(block.src.isEmpty() ? "原文" : block.src);
        mPopupDst.setText(block.dst);
        mBlockPopup.setVisibility(VISIBLE);
        post(mListener::onTouchableAreaChanged);
    }

    private void hideBlockPopup() {
        if (mBlockPopup.getVisibility() == VISIBLE) {
            mBlockPopup.setVisibility(GONE);
            mSelectedBlock = null;
            post(mListener::onTouchableAreaChanged);
        }
    }

    private void setShowingOriginal(boolean showOriginal) {
        mShowingOriginal = showOriginal;
        mBlocksLayer.setAlpha(showOriginal ? 0.08f : 1f);
        mCompareOriginalChip.setTextColor(showOriginal ? Color.WHITE : mTheme.textPrimary);
        mCompareOriginalChip.setBackground(UdonTheme.roundRect(
                showOriginal ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(14)));
    }

    private void cycleLang() {
        int idx = 0;
        for (int i = 0; i < LANG_CODES.length; i++) {
            if (LANG_CODES[i].equals(mTargetLang)) {
                idx = (i + 1) % LANG_CODES.length;
                break;
            }
        }
        mTargetLang = LANG_CODES[idx];
        updateLangChip();
        mListener.onTargetLangChanged(mTargetLang);
    }

    private void updateLangChip() {
        for (int i = 0; i < LANG_CODES.length; i++) {
            if (LANG_CODES[i].equals(mTargetLang)) {
                mLangChip.setText(LANG_SHORT[i]);
                return;
            }
        }
        mLangChip.setText("译→中");
    }

    private void updatePassThroughChip() {
        mPassThroughChip.setText(mPassThroughLocked ? "穿透中" : "穿透");
        mPassThroughChip.setTextColor(mPassThroughLocked ? Color.WHITE : mTheme.textPrimary);
        mPassThroughChip.setBackground(UdonTheme.roundRect(
                mPassThroughLocked ? mTheme.accent : mTheme.surfaceAlt,
                Color.TRANSPARENT, 0, dp(14)));
    }

    private int dp(int v) {
        return UdonTheme.dp(getContext(), v);
    }
}
