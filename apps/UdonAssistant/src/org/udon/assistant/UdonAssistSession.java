package org.udon.assistant;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Non-intrusive system-level overlay session hosted inside Android's TYPE_VOICE_INTERACTION
 * window. Never pauses the foreground activity, defaults to FLAG_NOT_FOCUSABLE, and exposes
 * precise touchable regions via onComputeInsets(TOUCHABLE_INSETS_REGION) so all uncovered
 * areas pass touch events directly through to the foreground app.
 */
final class UdonAssistSession extends VoiceInteractionSession
        implements AssistantService.StateListener {
    private static final String TAG = "UdonAssistSession";
    static final String EXTRA_INITIAL_MODE = "initial_mode";

    private enum UiMode {
        DOCK,
        SELECTING,
        TRANSLATE_OVERLAY,
        RESULT_SHEET,
        PILL
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mWork = Executors.newSingleThreadExecutor();
    private final ModelClient mModel = new ModelClient();
    private final AtomicLong mReqGen = new AtomicLong();

    private UdonTheme mTheme;
    private FrameLayout mRoot;
    private LinearLayout mDockWrap;
    private EditText mDockInput;
    private TextView mDockModeChip;
    private TextView mDockBgStatus;
    private FrameLayout mPillWrap;
    private View mPillStatusDot;

    private RegionSelectOverlayView mRegionView;
    private TranslationOverlayView mTranslationView;
    private AssistResultSheet mResultSheet;

    private UiMode mMode = UiMode.DOCK;
    private boolean mDockTaskMode = false; // false = 问紫霄, true = 后台代办
    private boolean mWindowFocusable = false;
    private int mInsetTop = 0;
    private int mInsetBottom = 0;

    // Captured foreground state for the active session
    private Bitmap mCapturedScreen;
    private AssistContextExtractor.ScreenContext mScreenContext = AssistContextExtractor.empty();
    private Rect mActiveCropRect;
    private String mActiveImageB64 = "";
    private Bitmap mActiveThumb;
    private ModelClient.TranslationResult mLastTranslation;
    private String mLastVisionMode = "explain";
    private String mLastVisionTitle = "截图识图";
    private final List<String[]> mVisionTurns = new ArrayList<>();
    private final JSONArray mVisionHistoryJson = new JSONArray();
    private String mLastRecordId = "";

    private float mPillDownRawX;
    private float mPillDownRawY;
    private float mPillStartX;
    private float mPillStartY;
    private boolean mPillDragged;

    UdonAssistSession(Context context) {
        super(context);
    }

    @Override
    public View onCreateContentView() {
        mTheme = UdonTheme.resolve(getContext());
        configureOverlayWindow();

        mRoot = new FrameLayout(getContext());
        mRoot.setBackgroundColor(Color.TRANSPARENT);
        mRoot.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            android.graphics.Insets cutout = insets.getInsets(WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            mInsetTop = Math.max(Math.max(sys.top, cutout.top), fallbackStatusBarHeight());
            mInsetBottom = Math.max(sys.bottom, ime.bottom);
            applyInsetsToChildren();
            if (ime.bottom == 0 && mWindowFocusable) {
                // Soft keyboard dismissed: immediately give focus back to foreground app
                setOverlayFocusable(false);
            }
            return insets;
        });
        mInsetTop = fallbackStatusBarHeight();

        // Layer 1: In-place translation overlay
        mTranslationView = new TranslationOverlayView(getContext(), mTheme,
                new TranslationOverlayView.Listener() {
                    @Override
                    public void onTargetLangChanged(String newLang) {
                        TaskStore.setTranslateTargetLang(getContext(), newLang);
                        runTranslationOnCurrentBitmap(newLang, false);
                    }

                    @Override
                    public void onSwitchToCompareSheet() {
                        if (mLastTranslation != null) {
                            setUiMode(UiMode.RESULT_SHEET);
                            mResultSheet.showTranslationCompare(
                                    mLastTranslation, mActiveThumb, true);
                        }
                    }

                    @Override
                    public void onRetranslate() {
                        recaptureAndRun(() -> runTranslationOnCurrentBitmap(
                                TaskStore.getTranslateTargetLang(getContext()), true));
                    }

                    @Override
                    public void onAskAboutBlock(ModelClient.TranslationBlock block) {
                        String q = "请详细解释这段内容：\n原文：" + block.src + "\n译文：" + block.dst;
                        startVisionAnalysis("custom", q, mActiveCropRect);
                    }

                    @Override
                    public void onClose() {
                        closeSessionGracefully();
                    }

                    @Override
                    public void onTouchableAreaChanged() {
                        requestInsetsRefresh();
                    }
                });
        mRoot.addView(mTranslationView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2: Full-screen region selection overlay
        mRegionView = new RegionSelectOverlayView(getContext(), mTheme,
                new RegionSelectOverlayView.Listener() {
                    @Override
                    public void onActionSelected(String action, Rect cropRect) {
                        mRegionView.hide();
                        if ("translate".equals(action)) {
                            mActiveCropRect = cropRect;
                            runTranslationOnCurrentBitmap(
                                    TaskStore.getTranslateTargetLang(getContext()), false);
                        } else if ("custom".equals(action)) {
                            mActiveCropRect = cropRect;
                            prepareActiveImage(cropRect, 1280, 78);
                            mLastVisionMode = "custom";
                            mLastVisionTitle = "框选提问";
                            mVisionTurns.clear();
                            clearJsonArray(mVisionHistoryJson);
                            setUiMode(UiMode.RESULT_SHEET);
                            mResultSheet.showConversationTurns(
                                    "框选提问", "已截取选定区域，请输入你想问的问题",
                                    mActiveThumb, "已框选区域", mVisionTurns, false);
                        } else {
                            startVisionAnalysis(action, null, cropRect);
                        }
                    }

                    @Override
                    public void onCancelled() {
                        mRegionView.hide();
                        setUiMode(UiMode.DOCK);
                    }
                });
        mRoot.addView(mRegionView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 3: Half-height comparison / vision / summary result sheet
        mResultSheet = new AssistResultSheet(getContext(), mTheme,
                new AssistResultSheet.Listener() {
                    @Override
                    public void onFollowUpSubmitted(String question) {
                        setOverlayFocusable(false);
                        submitVisionFollowUp(question);
                    }

                    @Override
                    public void onSwitchToInPlaceTranslate() {
                        if (mLastTranslation != null) {
                            showInPlaceTranslation(mLastTranslation);
                        }
                    }

                    @Override
                    public void onReselectRegion() {
                        openRegionSelector(false);
                    }

                    @Override
                    public void onSendToBackgroundTask(String customIntent) {
                        dispatchBackgroundTask(customIntent, mResultSheet.getCopyableText());
                    }

                    @Override
                    public void onOpenInMainApp() {
                        openMainApp();
                    }

                    @Override
                    public void onInputFocusRequested(EditText input) {
                        focusInputField(input);
                    }

                    @Override
                    public void onClose() {
                        closeSessionGracefully();
                    }

                    @Override
                    public void onTouchableAreaChanged() {
                        requestInsetsRefresh();
                    }
                });
        mRoot.addView(mResultSheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4: Minimalist bottom dock (default summon view)
        mDockWrap = buildDockView();
        FrameLayout.LayoutParams dockLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        dockLp.leftMargin = dp(12);
        dockLp.rightMargin = dp(12);
        dockLp.bottomMargin = dp(14);
        mRoot.addView(mDockWrap, dockLp);

        // Layer 5: Draggable minimized floating pill
        mPillWrap = buildFloatingPill();
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                dp(52), dp(52), Gravity.END | Gravity.CENTER_VERTICAL);
        pillLp.rightMargin = dp(12);
        mRoot.addView(mPillWrap, pillLp);

        return mRoot;
    }

    private void configureOverlayWindow() {
        if (getWindow() == null || getWindow().getWindow() == null) return;
        Window w = getWindow().getWindow();
        w.setBackgroundDrawableResource(android.R.color.transparent);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
        lp.dimAmount = 0f;
        lp.flags = (lp.flags & ~WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        w.setAttributes(lp);
        mWindowFocusable = false;
    }

    private void setOverlayFocusable(boolean focusable) {
        if (mWindowFocusable == focusable) return;
        if (getWindow() == null || getWindow().getWindow() == null) return;
        Window w = getWindow().getWindow();
        if (focusable) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        } else {
            hideSoftKeyboard();
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
        mWindowFocusable = focusable;
        requestInsetsRefresh();
    }

    private void focusInputField(EditText editText) {
        setOverlayFocusable(true);
        editText.requestFocus();
        editText.post(() -> {
            InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void hideSoftKeyboard() {
        if (mRoot == null) return;
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(mRoot.getWindowToken(), 0);
        }
    }

    @Override
    public void onShow(Bundle args, int showFlags) {
        super.onShow(args, showFlags);
        KeyguardManager km = getContext().getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) {
            Log.i(TAG, "Ignoring assist summon while keyguard is locked");
            finish();
            return;
        }
        mReqGen.incrementAndGet();
        mModel.cancel();
        mScreenContext = AssistContextExtractor.empty();
        mActiveCropRect = null;
        mLastTranslation = null;
        mVisionTurns.clear();
        clearJsonArray(mVisionHistoryJson);
        recycleCapturedScreen();

        AssistantService.setListener(this);
        setOverlayFocusable(false);

        String initMode = args != null ? args.getString(EXTRA_INITIAL_MODE, "") : "";
        setUiMode(UiMode.DOCK);

        if ("translate".equals(initMode)) {
            mMain.postDelayed(() -> ensureScreenAndRun(() -> runTranslationOnCurrentBitmap(
                    TaskStore.getTranslateTargetLang(getContext()), false)), 120);
        } else if ("select".equals(initMode)) {
            mMain.postDelayed(() -> openRegionSelector(false), 120);
        }
    }

    @Override
    public void onHide() {
        super.onHide();
        mReqGen.incrementAndGet();
        mModel.cancel();
        setOverlayFocusable(false);
        AssistantService.setListener(null);
    }

    @Override
    public void onDestroy() {
        mReqGen.incrementAndGet();
        mModel.cancel();
        AssistantService.setListener(null);
        recycleCapturedScreen();
        mWork.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onHandleScreenshot(Bitmap screenshot) {
        if (screenshot != null && !screenshot.isRecycled()) {
            Bitmap soft = ScreenCapturer.toSoftwareBitmap(screenshot);
            if (soft != null) {
                recycleCapturedScreen();
                mCapturedScreen = soft;
                Log.i(TAG, "Received system assist screenshot "
                        + soft.getWidth() + "x" + soft.getHeight());
            }
        }
    }

    @Override
    public void onHandleAssist(AssistState state) {
        AssistContextExtractor.ScreenContext ctx = AssistContextExtractor.extract(state);
        if (!ctx.isEmpty()) {
            mScreenContext = ctx;
            Log.i(TAG, "Extracted AssistContext pkg=" + ctx.packageName
                    + " nodes=" + ctx.textNodes.size());
        }
    }

    @Override
    public void onBackPressed() {
        if (mWindowFocusable) {
            setOverlayFocusable(false);
            return;
        }
        if (mMode == UiMode.SELECTING || mMode == UiMode.RESULT_SHEET
                || mMode == UiMode.TRANSLATE_OVERLAY) {
            setUiMode(UiMode.DOCK);
            return;
        }
        closeSessionGracefully();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        requestInsetsRefresh();
    }

    @Override
    public void onComputeInsets(VoiceInteractionSession.Insets outInsets) {
        outInsets.contentInsets.setEmpty();
        outInsets.touchableRegion.setEmpty();
        if (mMode == UiMode.SELECTING) {
            outInsets.touchableInsets = VoiceInteractionSession.Insets.TOUCHABLE_INSETS_FRAME;
            return;
        }

        outInsets.touchableInsets = VoiceInteractionSession.Insets.TOUCHABLE_INSETS_REGION;
        Region region = new Region();
        List<Rect> rects = new ArrayList<>();

        if (mMode == UiMode.DOCK) {
            addViewRect(mDockWrap, rects);
        } else if (mMode == UiMode.PILL) {
            addViewRect(mPillWrap, rects);
        } else if (mMode == UiMode.TRANSLATE_OVERLAY) {
            mTranslationView.collectTouchableRects(rects);
        } else if (mMode == UiMode.RESULT_SHEET) {
            mResultSheet.collectTouchableRects(rects);
        }

        for (Rect r : rects) {
            region.union(r);
        }
        outInsets.touchableRegion.set(region);
    }

    @Override
    public void onStateChanged(AssistantService.StateSnapshot snapshot) {
        if (mDockBgStatus == null || mPillStatusDot == null) return;
        boolean running = "running".equals(snapshot.state);
        boolean active = running || snapshot.hasSession;
        if (active) {
            String label = running
                    ? "后台代办中 · " + (snapshot.currentApp.isEmpty() ? "执行中" : snapshot.currentApp)
                            + (snapshot.steps > 0 ? "（" + snapshot.steps + " 步）" : "")
                    : "后台工作区就绪 · 点此查看或接管";
            mDockBgStatus.setText(label);
            mDockBgStatus.setVisibility(View.VISIBLE);
            mPillStatusDot.setVisibility(View.VISIBLE);
            mPillStatusDot.setBackground(UdonTheme.circle(
                    running ? mTheme.green : mTheme.amber));
        } else {
            mDockBgStatus.setVisibility(View.GONE);
            mPillStatusDot.setVisibility(View.GONE);
        }
        requestInsetsRefresh();
    }

    private LinearLayout buildDockView() {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UdonTheme.roundRect(
                mTheme.surfaceElevated, mTheme.hairline, dp(1), dp(24)));
        card.setElevation(dp(12));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setClickable(true);

        // Optional live ComputerControl background status strip
        mDockBgStatus = new TextView(getContext());
        mDockBgStatus.setTextColor(mTheme.accent);
        mDockBgStatus.setTextSize(12);
        mDockBgStatus.setTypeface(UdonTheme.FONT_MEDIUM);
        mDockBgStatus.setPadding(dp(10), dp(5), dp(10), dp(5));
        mDockBgStatus.setBackground(UdonTheme.roundRect(
                mTheme.accentSoft, Color.TRANSPARENT, 0, dp(12)));
        mDockBgStatus.setVisibility(View.GONE);
        mDockBgStatus.setOnClickListener(v -> openMainApp());
        LinearLayout.LayoutParams bgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bgLp.bottomMargin = dp(8);
        card.addView(mDockBgStatus, bgLp);

        // Row 1: Quick screen AI actions
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(getContext());
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);

        chips.addView(dockActionChip("截屏翻译", true, () -> ensureScreenAndRun(() ->
                runTranslationOnCurrentBitmap(
                        TaskStore.getTranslateTargetLang(getContext()), false))));
        chips.addView(dockActionChip("框选识图", false, () -> openRegionSelector(false)));
        chips.addView(dockActionChip("全屏识图", false, () ->
                ensureScreenAndRun(() -> startVisionAnalysis("explain", null, null))));
        chips.addView(dockActionChip("提取文字", false, () ->
                ensureScreenAndRun(() -> startVisionAnalysis("ocr", null, null))));
        chips.addView(dockActionChip("屏幕总结", false, () ->
                ensureScreenAndRun(() -> startVisionAnalysis("summarize", null, null))));
        chips.addView(dockActionChip("主界面", false, this::openMainApp));

        scroll.addView(chips);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.bottomMargin = dp(8);
        card.addView(scroll, sLp);

        // Row 2: Compact composer bar
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(UdonTheme.roundRect(mTheme.surface, mTheme.hairline, dp(1), dp(20)));
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));

        // Cute mini Zixiao avatar (tap to minimize into floating pill)
        ImageView avatar = new ImageView(getContext());
        avatar.setImageResource(R.drawable.udon_chibi_mini);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setClipToOutline(true);
        avatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        avatar.setContentDescription("最小化为悬浮胶囊");
        avatar.setOnClickListener(v -> setUiMode(UiMode.PILL));
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        avLp.rightMargin = dp(6);
        bar.addView(avatar, avLp);

        mDockInput = new EditText(getContext());
        mDockInput.setBackground(null);
        mDockInput.setHint("问紫霄或后台代办…");
        mDockInput.setHintTextColor(mTheme.textMuted);
        mDockInput.setTextColor(mTheme.textPrimary);
        mDockInput.setTextSize(13.5f);
        mDockInput.setMaxLines(2);
        mDockInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mDockInput.setOnClickListener(v -> focusInputField(mDockInput));
        mDockInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) focusInputField(mDockInput);
        });
        mDockInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitDockPrompt();
                return true;
            }
            return false;
        });
        bar.addView(mDockInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mDockModeChip = new TextView(getContext());
        mDockModeChip.setText("识屏问");
        mDockModeChip.setTextSize(11.5f);
        mDockModeChip.setTypeface(UdonTheme.FONT_MEDIUM);
        mDockModeChip.setTextColor(mTheme.textSecondary);
        mDockModeChip.setPadding(dp(8), dp(6), dp(8), dp(6));
        mDockModeChip.setBackground(UdonTheme.roundRect(
                mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(12)));
        mDockModeChip.setOnClickListener(v -> {
            mDockTaskMode = !mDockTaskMode;
            updateDockModeChip();
        });
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mcLp.rightMargin = dp(5);
        bar.addView(mDockModeChip, mcLp);

        ImageView send = new ImageView(getContext());
        send.setImageResource(R.drawable.ic_send);
        send.setColorFilter(mTheme.sendFg);
        send.setBackground(UdonTheme.circle(mTheme.sendBg));
        send.setPadding(dp(8), dp(8), dp(8), dp(8));
        send.setOnClickListener(v -> submitDockPrompt());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        sendLp.rightMargin = dp(4);
        bar.addView(send, sendLp);

        TextView close = new TextView(getContext());
        close.setText("×");
        close.setTextColor(mTheme.textSecondary);
        close.setTextSize(18);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> closeSessionGracefully());
        bar.addView(close, new LinearLayout.LayoutParams(dp(28), dp(34)));

        card.addView(bar);
        return card;
    }

    private FrameLayout buildFloatingPill() {
        FrameLayout pill = new FrameLayout(getContext());
        pill.setBackground(UdonTheme.circle(mTheme.surfaceElevated));
        pill.setElevation(dp(10));
        pill.setPadding(dp(3), dp(3), dp(3), dp(3));
        pill.setVisibility(View.GONE);

        ImageView avatar = new ImageView(getContext());
        avatar.setImageResource(R.drawable.udon_chibi_mini);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setClipToOutline(true);
        avatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        pill.addView(avatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mPillStatusDot = new View(getContext());
        mPillStatusDot.setBackground(UdonTheme.circle(mTheme.green));
        mPillStatusDot.setVisibility(View.GONE);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(11), dp(11),
                Gravity.TOP | Gravity.END);
        dotLp.topMargin = dp(2);
        dotLp.rightMargin = dp(2);
        pill.addView(mPillStatusDot, dotLp);

        pill.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mPillDownRawX = ev.getRawX();
                    mPillDownRawY = ev.getRawY();
                    mPillStartX = v.getX();
                    mPillStartY = v.getY();
                    mPillDragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - mPillDownRawX;
                    float dy = ev.getRawY() - mPillDownRawY;
                    if (Math.hypot(dx, dy) > dp(6)) {
                        mPillDragged = true;
                    }
                    if (mPillDragged) {
                        int maxX = Math.max(0, mRoot.getWidth() - v.getWidth());
                        int maxY = Math.max(0, mRoot.getHeight() - v.getHeight());
                        v.setX(Math.max(0, Math.min(maxX, mPillStartX + dx)));
                        v.setY(Math.max(mInsetTop, Math.min(maxY - mInsetBottom, mPillStartY + dy)));
                        requestInsetsRefresh();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!mPillDragged) {
                        setUiMode(UiMode.DOCK);
                    } else {
                        // Snap horizontally to nearest screen edge
                        int mid = mRoot.getWidth() / 2;
                        float targetX = (v.getX() + v.getWidth() / 2f < mid)
                                ? dp(10) : Math.max(dp(10), mRoot.getWidth() - v.getWidth() - dp(10));
                        v.animate().x(targetX).setDuration(150)
                                .withEndAction(this::requestInsetsRefresh).start();
                    }
                    return true;
                default:
                    return false;
            }
        });
        return pill;
    }

    private TextView dockActionChip(String label, boolean accent, Runnable onClick) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setTypeface(UdonTheme.FONT_MEDIUM);
        tv.setTextColor(accent ? Color.WHITE : mTheme.textPrimary);
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        tv.setBackground(UdonTheme.roundRect(
                accent ? mTheme.accent : mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(16)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void updateDockModeChip() {
        mDockModeChip.setText(mDockTaskMode ? "后台代办" : "识屏问");
        mDockModeChip.setTextColor(mDockTaskMode ? Color.WHITE : mTheme.textSecondary);
        mDockModeChip.setBackground(UdonTheme.roundRect(
                mDockTaskMode ? mTheme.accent : mTheme.surfaceAlt,
                Color.TRANSPARENT, 0, dp(12)));
        mDockInput.setHint(mDockTaskMode
                ? "结合当前屏幕，输入后台代办任务…"
                : "问紫霄或后台代办…");
    }

    private void submitDockPrompt() {
        String text = mDockInput.getText().toString().trim();
        if (text.isEmpty()) return;
        mDockInput.setText("");
        setOverlayFocusable(false);
        if (mDockTaskMode) {
            dispatchBackgroundTask(text, "");
        } else {
            ensureScreenAndRun(() -> startVisionAnalysis("custom", text, null));
        }
    }

    private void ensureScreenAndRun(Runnable action) {
        if (mCapturedScreen != null && !mCapturedScreen.isRecycled()) {
            action.run();
        } else {
            recaptureAndRun(action);
        }
    }

    private void recaptureAndRun(Runnable action) {
        ScreenCapturer.captureMainDisplayExcluding(getContext(), mRoot, outcome -> {
            if (outcome.bitmap != null) {
                recycleCapturedScreen();
                mCapturedScreen = outcome.bitmap;
                action.run();
            } else if (outcome.secureBlocked) {
                setUiMode(UiMode.RESULT_SHEET);
                mResultSheet.showError("隐私保护页面",
                        "当前应用设置了隐私防截屏保护（FLAG_SECURE），无法抓取画面。您仍可通过下方输入框直接向紫霄提问。");
            } else {
                Toast.makeText(getContext(), outcome.error, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void openRegionSelector(boolean forceRecapture) {
        Runnable show = () -> {
            setUiMode(UiMode.SELECTING);
            mRegionView.show(mCapturedScreen, mInsetTop, mInsetBottom);
        };
        if (forceRecapture) {
            recaptureAndRun(show);
        } else {
            ensureScreenAndRun(show);
        }
    }

    private void runTranslationOnCurrentBitmap(String targetLang, boolean forceFullScreen) {
        if (!ensureModelConfigured()) return;
        if (mCapturedScreen == null || mCapturedScreen.isRecycled()) {
            recaptureAndRun(() -> runTranslationOnCurrentBitmap(targetLang, forceFullScreen));
            return;
        }
        if (forceFullScreen) {
            mActiveCropRect = null;
        }
        final Rect crop = mActiveCropRect;
        prepareActiveImage(crop, 1440, 82);

        long gen = mReqGen.incrementAndGet();
        mModel.cancel();
        setUiMode(UiMode.RESULT_SHEET);
        mResultSheet.showLoading("截屏翻译",
                "正在识别并翻译为" + ModelClient.langDisplayName(targetLang) + "…",
                mActiveThumb, crop == null ? "全屏翻译" : "框选区域翻译");

        final String jpegB64 = mActiveImageB64;
        final String hints = mScreenContext.toNormalizedHints(
                crop, mCapturedScreen.getWidth(), mCapturedScreen.getHeight());
        mWork.submit(() -> {
            try {
                String endpoint = TaskStore.getEndpoint(getContext());
                String model = TaskStore.getModel(getContext());
                String key = Credentials.load(getContext());
                ModelClient.TranslationResult result = mModel.translateScreen(
                        endpoint, model, key, jpegB64, targetLang, hints);
                if (mReqGen.get() != gen) return;
                mLastTranslation = result;
                saveOverlayHistory("translate",
                        "截屏翻译（" + ModelClient.langDisplayName(targetLang) + "）",
                        result.toPlainText());
                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    if (result.blocks.isEmpty()) {
                        setUiMode(UiMode.RESULT_SHEET);
                        mResultSheet.showTranslationCompare(result, mActiveThumb, false);
                    } else {
                        showInPlaceTranslation(result);
                    }
                });
            } catch (Exception e) {
                if (mReqGen.get() != gen) return;
                String err = AssistantService.explainError(e.getMessage());
                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    setUiMode(UiMode.RESULT_SHEET);
                    mResultSheet.showError("截屏翻译失败", err);
                });
            }
        });
    }

    private void showInPlaceTranslation(ModelClient.TranslationResult result) {
        Rect originInView = mapScreenCropToViewRect(mActiveCropRect);
        setUiMode(UiMode.TRANSLATE_OVERLAY);
        mTranslationView.show(result, originInView,
                TaskStore.getTranslateTargetLang(getContext()), mInsetTop, mInsetBottom);
    }

    private void startVisionAnalysis(String mode, String question, Rect cropRect) {
        if (!ensureModelConfigured()) return;
        mActiveCropRect = cropRect;
        if (mCapturedScreen != null && !mCapturedScreen.isRecycled()) {
            prepareActiveImage(cropRect, 1280, 78);
        } else {
            mActiveImageB64 = "";
            mActiveThumb = null;
        }

        mLastVisionMode = mode;
        mLastVisionTitle = titleForVisionMode(mode);
        mVisionTurns.clear();
        clearJsonArray(mVisionHistoryJson);

        String displayQuestion = (question != null && !question.trim().isEmpty())
                ? question.trim() : defaultLabelForVisionMode(mode);
        mVisionTurns.add(new String[]{"user", displayQuestion});

        long gen = mReqGen.incrementAndGet();
        mModel.cancel();
        setUiMode(UiMode.RESULT_SHEET);
        mResultSheet.showConversationTurns(mLastVisionTitle, "正在分析…",
                mActiveThumb, cropRect == null ? "全屏截图" : "框选区域",
                mVisionTurns, true);

        final String jpegB64 = mActiveImageB64;
        final String ctxSummary = mScreenContext.toPromptSummary();
        mWork.submit(() -> {
            try {
                String endpoint = TaskStore.getEndpoint(getContext());
                String model = TaskStore.getModel(getContext());
                String key = Credentials.load(getContext());
                String reply = mModel.analyzeImage(endpoint, model, key,
                        jpegB64, mode, question, ctxSummary, null);
                if (mReqGen.get() != gen) return;

                String firstUserText = displayQuestion + (ctxSummary.isEmpty()
                        ? "" : "\n\n【前台页面参考上下文】\n" + ctxSummary);
                mVisionHistoryJson.put(ActionPolicy.obj("role", "user", "text", firstUserText));
                mVisionHistoryJson.put(ActionPolicy.obj("role", "assistant", "text", reply));
                mVisionTurns.add(new String[]{"assistant", reply});

                String histMode = "summarize".equals(mode) ? "summary" : "vision";
                saveOverlayHistory(histMode, mLastVisionTitle + "：" + displayQuestion, reply);

                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    mResultSheet.showConversationTurns(mLastVisionTitle, "分析完成 · 可继续追问",
                            mActiveThumb, cropRect == null ? "全屏截图" : "框选区域",
                            mVisionTurns, false);
                });
            } catch (Exception e) {
                if (mReqGen.get() != gen) return;
                String err = AssistantService.explainError(e.getMessage());
                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    mResultSheet.showError(mLastVisionTitle + "失败", err);
                });
            }
        });
    }

    private void submitVisionFollowUp(String question) {
        if (!ensureModelConfigured()) return;
        mVisionTurns.add(new String[]{"user", question});
        long gen = mReqGen.incrementAndGet();
        mModel.cancel();

        mResultSheet.showConversationTurns(mLastVisionTitle, "正在回答追问…",
                mActiveThumb, mActiveCropRect == null ? "全屏截图" : "框选区域",
                mVisionTurns, true);

        final String jpegB64 = mActiveImageB64;
        final String ctxSummary = mScreenContext.toPromptSummary();
        final JSONArray historySnapshot;
        try {
            historySnapshot = new JSONArray(mVisionHistoryJson.toString());
        } catch (Exception e) {
            return;
        }
        mWork.submit(() -> {
            try {
                String endpoint = TaskStore.getEndpoint(getContext());
                String model = TaskStore.getModel(getContext());
                String key = Credentials.load(getContext());
                String reply = mModel.analyzeImage(endpoint, model, key,
                        jpegB64, "custom", question, ctxSummary, historySnapshot);
                if (mReqGen.get() != gen) return;

                mVisionHistoryJson.put(ActionPolicy.obj("role", "user", "text", question));
                mVisionHistoryJson.put(ActionPolicy.obj("role", "assistant", "text", reply));
                mVisionTurns.add(new String[]{"assistant", reply});
                saveOverlayHistory("vision", mLastVisionTitle + "：" + question, reply);

                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    mResultSheet.showConversationTurns(mLastVisionTitle, "回答完成 · 可继续追问",
                            mActiveThumb, mActiveCropRect == null ? "全屏截图" : "框选区域",
                            mVisionTurns, false);
                });
            } catch (Exception e) {
                if (mReqGen.get() != gen) return;
                String err = AssistantService.explainError(e.getMessage());
                mMain.post(() -> {
                    if (mReqGen.get() != gen) return;
                    mResultSheet.showError("追问失败", err);
                });
            }
        });
    }

    private void dispatchBackgroundTask(String userIntent, String lastVisionResult) {
        if (!ensureModelConfigured()) return;
        String prompt = ModelClient.buildTaskPromptWithContext(
                userIntent, mScreenContext.toPromptSummary(), lastVisionResult);
        AssistantService.startTask(getContext(), prompt);
        setUiMode(UiMode.PILL);
        Toast.makeText(getContext(), "已派发至独立隐藏屏后台代办，主屏不受打扰",
                Toast.LENGTH_SHORT).show();
    }

    private boolean ensureModelConfigured() {
        String ep = TaskStore.getEndpoint(getContext());
        String model = TaskStore.getModel(getContext());
        if (ep.isEmpty() || model.isEmpty()) {
            setUiMode(UiMode.RESULT_SHEET);
            mResultSheet.showError("请先配置模型接口",
                    "尚未配置大模型接口或模型名称。请点击「主界面打开」进入设置完成配置后再使用截屏翻译与识图。");
            return false;
        }
        return true;
    }

    private void prepareActiveImage(Rect cropRect, int maxEdge, int quality) {
        if (mCapturedScreen == null || mCapturedScreen.isRecycled()) return;
        ScreenCapturer.EncodedImage enc = ScreenCapturer.cropAndEncodeJpeg(
                mCapturedScreen, cropRect, maxEdge, quality);
        mActiveImageB64 = enc.jpegBase64;

        // Lightweight thumbnail for result sheet preview
        if (mActiveThumb != null && !mActiveThumb.isRecycled() && mActiveThumb != mCapturedScreen) {
            mActiveThumb.recycle();
        }
        Bitmap region = (cropRect == null || cropRect.isEmpty())
                ? mCapturedScreen
                : Bitmap.createBitmap(mCapturedScreen, enc.cropLeft, enc.cropTop,
                        enc.cropWidth, enc.cropHeight);
        int longest = Math.max(region.getWidth(), region.getHeight());
        float s = Math.min(1f, 240f / Math.max(1, longest));
        mActiveThumb = Bitmap.createScaledBitmap(region,
                Math.max(1, Math.round(region.getWidth() * s)),
                Math.max(1, Math.round(region.getHeight() * s)), true);
        if (region != mCapturedScreen) {
            region.recycle();
        }
    }

    private Rect mapScreenCropToViewRect(Rect cropInBitmap) {
        int vw = mRoot != null && mRoot.getWidth() > 0
                ? mRoot.getWidth() : getContext().getResources().getDisplayMetrics().widthPixels;
        int vh = mRoot != null && mRoot.getHeight() > 0
                ? mRoot.getHeight() : getContext().getResources().getDisplayMetrics().heightPixels;
        if (cropInBitmap == null || cropInBitmap.isEmpty()
                || mCapturedScreen == null || mCapturedScreen.isRecycled()) {
            return new Rect(0, 0, vw, vh);
        }
        float sx = (float) vw / mCapturedScreen.getWidth();
        float sy = (float) vh / mCapturedScreen.getHeight();
        return new Rect(
                Math.round(cropInBitmap.left * sx),
                Math.round(cropInBitmap.top * sy),
                Math.round(cropInBitmap.right * sx),
                Math.round(cropInBitmap.bottom * sy));
    }

    private void saveOverlayHistory(String mode, String prompt, String result) {
        mLastRecordId = UUID.randomUUID().toString();
        String appName = mScreenContext.packageName.isEmpty()
                ? "" : AppScope.labelFor(getContext(), mScreenContext.packageName);
        TaskStore.upsertHistory(getContext(), new TaskStore.TaskRecord(
                mLastRecordId, mode, prompt, "completed", appName,
                result, "", 0, System.currentTimeMillis()));
    }

    private void openMainApp() {
        Intent i = new Intent(getContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!mLastRecordId.isEmpty()) {
            i.putExtra(MainActivity.EXTRA_OPEN_RECORD_ID, mLastRecordId);
        }
        getContext().startActivity(i);
        closeSessionGracefully();
    }

    private void setUiMode(UiMode mode) {
        mMode = mode;
        if (mode != UiMode.DOCK && mode != UiMode.RESULT_SHEET) {
            setOverlayFocusable(false);
        }
        mDockWrap.setVisibility(mode == UiMode.DOCK ? View.VISIBLE : View.GONE);
        mPillWrap.setVisibility(mode == UiMode.PILL ? View.VISIBLE : View.GONE);
        if (mode != UiMode.SELECTING) mRegionView.hide();
        if (mode != UiMode.TRANSLATE_OVERLAY) mTranslationView.hide();
        if (mode != UiMode.RESULT_SHEET) mResultSheet.hide();
        requestInsetsRefresh();
    }

    private void applyInsetsToChildren() {
        if (mDockWrap != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mDockWrap.getLayoutParams();
            lp.bottomMargin = mInsetBottom + dp(12);
            mDockWrap.setLayoutParams(lp);
        }
        if (mResultSheet != null) {
            mResultSheet.updateInsets(mInsetBottom);
        }
        requestInsetsRefresh();
    }

    private void requestInsetsRefresh() {
        if (mRoot != null) {
            mRoot.post(() -> {
                if (mRoot != null) {
                    mRoot.requestLayout();
                    mRoot.invalidate();
                }
            });
        }
    }

    private void closeSessionGracefully() {
        mReqGen.incrementAndGet();
        mModel.cancel();
        setOverlayFocusable(false);
        finish();
    }

    private void addViewRect(View v, List<Rect> out) {
        if (v == null || v.getVisibility() != View.VISIBLE
                || v.getWidth() <= 0 || v.getHeight() <= 0) {
            return;
        }
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        out.add(new Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight()));
    }

    private void recycleCapturedScreen() {
        if (mActiveThumb != null && !mActiveThumb.isRecycled() && mActiveThumb != mCapturedScreen) {
            mActiveThumb.recycle();
        }
        mActiveThumb = null;
        if (mCapturedScreen != null && !mCapturedScreen.isRecycled()) {
            mCapturedScreen.recycle();
        }
        mCapturedScreen = null;
    }

    private static void clearJsonArray(JSONArray arr) {
        while (arr.length() > 0) {
            arr.remove(arr.length() - 1);
        }
    }

    private static String titleForVisionMode(String mode) {
        switch (mode == null ? "" : mode) {
            case "ocr": return "提取文字";
            case "solve": return "解题分析";
            case "summarize": return "屏幕总结";
            case "custom": return "识屏问答";
            default: return "截图识图";
        }
    }

    private static String defaultLabelForVisionMode(String mode) {
        switch (mode == null ? "" : mode) {
            case "ocr": return "提取图中全部文字";
            case "solve": return "分析解答图中题目/代码";
            case "summarize": return "总结当前屏幕核心要点";
            default: return "识别并解说当前截图";
        }
    }

    private int fallbackStatusBarHeight() {
        int resId = getContext().getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        int px = resId > 0 ? getContext().getResources().getDimensionPixelSize(resId) : 0;
        return Math.max(px, dp(38));
    }

    private int dp(int v) {
        return UdonTheme.dp(getContext(), v);
    }
}
