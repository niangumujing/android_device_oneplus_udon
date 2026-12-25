package org.udon.assistant;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Half-height floating result sheet for side-by-side translation, vision/OCR/solve Q&A,
 * and screen summarization. Keeps the top portion of the foreground app visible and
 * touch-through while supporting follow-up questions and one-tap ComputerControl handoff.
 */
final class AssistResultSheet extends FrameLayout {
    interface Listener {
        void onFollowUpSubmitted(String question);
        void onSwitchToInPlaceTranslate();
        void onReselectRegion();
        void onSendToBackgroundTask(String customIntent);
        void onOpenInMainApp();
        void onInputFocusRequested(EditText input);
        void onClose();
        void onTouchableAreaChanged();
    }

    private final UdonTheme mTheme;
    private final Listener mListener;
    private final LinearLayout mCard;
    private final TextView mTitleView;
    private final TextView mSubtitleView;
    private final TextView mInPlaceBtn;
    private final TextView mExpandBtn;
    private final LinearLayout mThumbRow;
    private final ImageView mThumbImage;
    private final TextView mThumbCaption;
    private final ScrollView mScroll;
    private final LinearLayout mBodyContainer;
    private final EditText mFollowUpInput;
    private final TextView mSendFollowUpBtn;

    private boolean mExpanded = false;
    private String mCopyableText = "";
    private int mInsetBottom = 0;

    AssistResultSheet(Context context, UdonTheme theme, Listener listener) {
        super(context);
        mTheme = theme;
        mListener = listener;
        setVisibility(GONE);

        mCard = new LinearLayout(context);
        mCard.setOrientation(LinearLayout.VERTICAL);
        // 100% opaque crisp reading surface so underlying page text never bleeds through.
        int sheetBg = theme.isDark ? Color.parseColor("#FF17171D") : Color.parseColor("#FFFAF9F5");
        int sheetBorder = theme.isDark ? Color.parseColor("#32323C") : Color.parseColor("#DFDCD4");
        mCard.setBackground(UdonTheme.roundRect(sheetBg, sheetBorder, dp(1), dp(24)));
        mCard.setElevation(dp(14));
        mCard.setPadding(dp(16), dp(10), dp(16), dp(12));
        mCard.setClickable(true);

        // Handle bar
        View handle = new View(context);
        handle.setBackground(UdonTheme.roundRect(theme.hairline, Color.TRANSPARENT, 0, dp(3)));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(38), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = dp(8);
        mCard.addView(handle, hLp);

        // Header row
        LinearLayout hdr = new LinearLayout(context);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        mTitleView = new TextView(context);
        mTitleView.setTextColor(theme.textPrimary);
        mTitleView.setTextSize(15.5f);
        mTitleView.setTypeface(UdonTheme.FONT_MEDIUM);
        titleCol.addView(mTitleView);

        mSubtitleView = new TextView(context);
        mSubtitleView.setTextColor(theme.textSecondary);
        mSubtitleView.setTextSize(12);
        mSubtitleView.setMaxLines(2);
        mSubtitleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mSubtitleView);
        hdr.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mInPlaceBtn = smallPill("原位覆盖", true);
        mInPlaceBtn.setVisibility(GONE);
        mInPlaceBtn.setOnClickListener(v -> mListener.onSwitchToInPlaceTranslate());
        hdr.addView(mInPlaceBtn);

        mExpandBtn = smallPill("展开", false);
        mExpandBtn.setOnClickListener(v -> toggleExpand());
        hdr.addView(mExpandBtn);

        TextView closeBtn = smallPill("×", false);
        closeBtn.setOnClickListener(v -> mListener.onClose());
        hdr.addView(closeBtn);
        mCard.addView(hdr);

        // Optional captured image thumbnail row
        mThumbRow = new LinearLayout(context);
        mThumbRow.setOrientation(LinearLayout.HORIZONTAL);
        mThumbRow.setGravity(Gravity.CENTER_VERTICAL);
        mThumbRow.setPadding(dp(8), dp(6), dp(8), dp(6));
        mThumbRow.setBackground(UdonTheme.roundRect(theme.surfaceAlt, Color.TRANSPARENT, 0, dp(12)));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.topMargin = dp(8);
        mThumbRow.setVisibility(GONE);

        mThumbImage = new ImageView(context);
        mThumbImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mThumbImage.setClipToOutline(true);
        mThumbImage.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(8));
            }
        });
        LinearLayout.LayoutParams tiLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        tiLp.rightMargin = dp(10);
        mThumbRow.addView(mThumbImage, tiLp);

        mThumbCaption = new TextView(context);
        mThumbCaption.setTextColor(theme.textSecondary);
        mThumbCaption.setTextSize(12.5f);
        mThumbCaption.setMaxLines(2);
        mThumbCaption.setEllipsize(TextUtils.TruncateAt.END);
        mThumbRow.addView(mThumbCaption, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView reselect = smallPill("重新框选", false);
        reselect.setOnClickListener(v -> mListener.onReselectRegion());
        mThumbRow.addView(reselect);
        mCard.addView(mThumbRow, trLp);

        // Scrollable content body
        mScroll = new ScrollView(context);
        mScroll.setVerticalScrollBarEnabled(true);
        mBodyContainer = new LinearLayout(context);
        mBodyContainer.setOrientation(LinearLayout.VERTICAL);
        mBodyContainer.setPadding(0, dp(10), 0, dp(10));
        mScroll.addView(mBodyContainer);
        mCard.addView(mScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Quick action strip
        HorizontalScrollView actScroll = new HorizontalScrollView(context);
        actScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout actRow = new LinearLayout(context);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        actRow.setPadding(0, dp(6), 0, dp(8));

        TextView copyAll = smallPill("复制全部", false);
        copyAll.setOnClickListener(v -> copyAll());
        actRow.addView(copyAll);

        TextView bgTask = smallPill("交由后台代办", true);
        actRow.addView(bgTask);

        TextView openMain = smallPill("主界面打开", false);
        openMain.setOnClickListener(v -> mListener.onOpenInMainApp());
        actRow.addView(openMain);

        actScroll.addView(actRow);
        mCard.addView(actScroll);

        // Follow-up input bar
        LinearLayout composer = new LinearLayout(context);
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setBackground(UdonTheme.roundRect(theme.surface, theme.hairline, dp(1), dp(18)));
        composer.setPadding(dp(12), dp(4), dp(6), dp(4));

        mFollowUpInput = new EditText(context);
        bgTask.setOnClickListener(v -> {
            String typed = mFollowUpInput.getText().toString().trim();
            mFollowUpInput.setText("");
            mListener.onSendToBackgroundTask(typed);
        });
        mFollowUpInput.setBackground(null);
        mFollowUpInput.setHint("针对当前内容继续追问，或输入后台代办指令…");
        mFollowUpInput.setHintTextColor(theme.textMuted);
        mFollowUpInput.setTextColor(theme.textPrimary);
        mFollowUpInput.setTextSize(13.5f);
        mFollowUpInput.setMaxLines(3);
        mFollowUpInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mFollowUpInput.setOnClickListener(v -> mListener.onInputFocusRequested(mFollowUpInput));
        mFollowUpInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) mListener.onInputFocusRequested(mFollowUpInput);
        });
        mFollowUpInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitFollowUp();
                return true;
            }
            return false;
        });
        composer.addView(mFollowUpInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mSendFollowUpBtn = new TextView(context);
        mSendFollowUpBtn.setText("发送");
        mSendFollowUpBtn.setTextColor(theme.sendFg);
        mSendFollowUpBtn.setTextSize(12.5f);
        mSendFollowUpBtn.setTypeface(UdonTheme.FONT_MEDIUM);
        mSendFollowUpBtn.setPadding(dp(12), dp(7), dp(12), dp(7));
        mSendFollowUpBtn.setBackground(UdonTheme.roundRect(
                theme.sendBg, Color.TRANSPARENT, 0, dp(14)));
        mSendFollowUpBtn.setOnClickListener(v -> submitFollowUp());
        composer.addView(mSendFollowUpBtn);
        mCard.addView(composer);

        LayoutParams cardLp = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420), Gravity.BOTTOM);
        cardLp.leftMargin = dp(10);
        cardLp.rightMargin = dp(10);
        cardLp.bottomMargin = dp(12);
        addView(mCard, cardLp);
    }

    private TextView smallPill(String text, boolean accent) {
        TextView tv = new TextView(getContext());
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(UdonTheme.FONT_MEDIUM);
        tv.setTextColor(accent ? Color.WHITE : mTheme.textPrimary);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setBackground(UdonTheme.roundRect(
                accent ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(13)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(5);
        tv.setLayoutParams(lp);
        return tv;
    }

    void updateInsets(int insetBottom) {
        mInsetBottom = insetBottom;
        applyHeight();
    }

    void showLoading(String title, String subtitle, Bitmap thumb, String thumbCaption) {
        mTitleView.setText(title);
        mSubtitleView.setText(subtitle);
        mInPlaceBtn.setVisibility(GONE);
        bindThumb(thumb, thumbCaption);
        mCopyableText = "";
        mBodyContainer.removeAllViews();

        TextView loading = new TextView(getContext());
        loading.setText("紫霄正在分析当前画面，请稍候…");
        loading.setTextColor(mTheme.textSecondary);
        loading.setTextSize(14);
        loading.setPadding(dp(2), dp(16), dp(2), dp(16));
        mBodyContainer.addView(loading);

        applyHeight();
        setVisibility(VISIBLE);
        post(mListener::onTouchableAreaChanged);
    }

    void showTranslationCompare(ModelClient.TranslationResult result, Bitmap thumb,
            boolean canSwitchInPlace) {
        mTitleView.setText("对照译文");
        String langInfo = (result.sourceLang.isEmpty() ? "自动识别" : result.sourceLang)
                + " → " + ModelClient.langDisplayName(result.targetLang);
        mSubtitleView.setText(result.summary.isEmpty() ? langInfo : langInfo + " · " + result.summary);
        mInPlaceBtn.setVisibility(canSwitchInPlace ? VISIBLE : GONE);
        bindThumb(thumb, "基于当前屏幕翻译（共 " + result.blocks.size() + " 处文本）");

        mCopyableText = result.toPlainText();
        mBodyContainer.removeAllViews();

        if (result.blocks.isEmpty()) {
            addPlainParagraph(result.summary.isEmpty() ? "未识别到需要翻译的外文内容。" : result.summary);
        } else {
            for (int i = 0; i < result.blocks.size(); i++) {
                ModelClient.TranslationBlock b = result.blocks.get(i);
                LinearLayout row = new LinearLayout(getContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setBackground(UdonTheme.roundRect(
                        mTheme.surface, mTheme.hairline, dp(1), dp(14)));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = dp(8);

                if (!b.src.isEmpty()) {
                    TextView src = new TextView(getContext());
                    src.setText(b.src);
                    src.setTextColor(mTheme.textSecondary);
                    src.setTextSize(12.5f);
                    row.addView(src);
                }

                TextView dst = new TextView(getContext());
                dst.setText(b.dst);
                dst.setTextColor(mTheme.textPrimary);
                dst.setTextSize(14.5f);
                dst.setTextIsSelectable(true);
                dst.setPadding(0, b.src.isEmpty() ? 0 : dp(4), 0, 0);
                row.addView(dst);

                row.setOnClickListener(v -> {
                    ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("紫霄译文", b.dst));
                    }
                    Toast.makeText(getContext(), "已复制该段译文", Toast.LENGTH_SHORT).show();
                });
                mBodyContainer.addView(row, rlp);
            }
        }
        applyHeight();
        setVisibility(VISIBLE);
        post(mListener::onTouchableAreaChanged);
    }

    void showConversationTurns(String title, String subtitle, Bitmap thumb, String thumbCaption,
            List<String[]> turns, boolean pendingReply) {
        mTitleView.setText(title);
        mSubtitleView.setText(subtitle);
        mInPlaceBtn.setVisibility(GONE);
        bindThumb(thumb, thumbCaption);

        mBodyContainer.removeAllViews();
        StringBuilder lastAssistant = new StringBuilder();
        for (String[] pair : turns) {
            String role = pair[0];
            String text = pair[1];
            if ("user".equals(role)) {
                TextView u = new TextView(getContext());
                u.setText(text);
                u.setTextColor(mTheme.textPrimary);
                u.setTextSize(13.5f);
                u.setTypeface(UdonTheme.FONT_MEDIUM);
                u.setPadding(dp(12), dp(8), dp(12), dp(8));
                u.setBackground(UdonTheme.roundRect(mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(14)));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.END;
                lp.bottomMargin = dp(8);
                mBodyContainer.addView(u, lp);
            } else {
                lastAssistant.setLength(0);
                lastAssistant.append(text);
                addPlainParagraph(text);
            }
        }
        if (pendingReply) {
            TextView wait = new TextView(getContext());
            wait.setText("正在思考…");
            wait.setTextColor(mTheme.textSecondary);
            wait.setTextSize(13.5f);
            wait.setPadding(dp(2), dp(4), dp(2), dp(8));
            mBodyContainer.addView(wait);
        }
        mCopyableText = lastAssistant.toString();

        applyHeight();
        setVisibility(VISIBLE);
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
        post(mListener::onTouchableAreaChanged);
    }

    void showError(String title, String message) {
        mTitleView.setText(title);
        mSubtitleView.setText("执行受阻");
        mInPlaceBtn.setVisibility(GONE);
        mCopyableText = message == null ? "" : message;
        mBodyContainer.removeAllViews();

        TextView err = new TextView(getContext());
        err.setText(message);
        err.setTextColor(mTheme.red);
        err.setTextSize(14);
        err.setPadding(dp(2), dp(10), dp(2), dp(10));
        mBodyContainer.addView(err);

        applyHeight();
        setVisibility(VISIBLE);
        post(mListener::onTouchableAreaChanged);
    }

    void hide() {
        mFollowUpInput.clearFocus();
        setVisibility(GONE);
    }

    void collectTouchableRects(List<Rect> out) {
        if (getVisibility() != VISIBLE || mCard.getWidth() <= 0 || mCard.getHeight() <= 0) return;
        int[] loc = new int[2];
        mCard.getLocationInWindow(loc);
        out.add(new Rect(loc[0], loc[1], loc[0] + mCard.getWidth(), loc[1] + mCard.getHeight()));
    }

    String getCopyableText() {
        return mCopyableText;
    }

    private void addPlainParagraph(String text) {
        TextView tv = new TextView(getContext());
        tv.setText(MarkdownText.format(text, mTheme.surfaceAlt));
        tv.setTextColor(mTheme.textPrimary);
        tv.setTextSize(14.5f);
        tv.setLineSpacing(dp(4), 1.22f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(2), dp(4), dp(2), dp(10));
        mBodyContainer.addView(tv);
    }

    private void bindThumb(Bitmap thumb, String caption) {
        if (thumb != null && !thumb.isRecycled()) {
            mThumbImage.setImageBitmap(thumb);
            mThumbCaption.setText(caption == null ? "当前屏幕截图" : caption);
            mThumbRow.setVisibility(VISIBLE);
        } else {
            mThumbRow.setVisibility(GONE);
        }
    }

    private void toggleExpand() {
        mExpanded = !mExpanded;
        mExpandBtn.setText(mExpanded ? "半屏" : "展开");
        applyHeight();
        post(mListener::onTouchableAreaChanged);
    }

    private void applyHeight() {
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int targetH = Math.round(screenH * (mExpanded ? 0.78f : 0.52f));
        LayoutParams lp = (LayoutParams) mCard.getLayoutParams();
        lp.height = Math.max(dp(280), targetH);
        lp.bottomMargin = mInsetBottom + dp(10);
        mCard.setLayoutParams(lp);
    }

    private void submitFollowUp() {
        String q = mFollowUpInput.getText().toString().trim();
        if (q.isEmpty()) return;
        mFollowUpInput.setText("");
        mListener.onFollowUpSubmitted(q);
    }

    private void copyAll() {
        if (mCopyableText.isEmpty()) {
            Toast.makeText(getContext(), "暂无可复制内容", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("紫霄助手", mCopyableText));
        }
        Toast.makeText(getContext(), "已复制到剪贴板", Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return UdonTheme.dp(getContext(), v);
    }
}
