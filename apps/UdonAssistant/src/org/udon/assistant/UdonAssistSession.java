package org.udon.assistant;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Region;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.voice.VoiceInteractionSession;
import android.util.Log;
import android.view.Gravity;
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
 * window. Long-pressing the Power button opens a translucent frosted-glass floating orb
 * without pausing the foreground activity. Long-pressing the orb fans out 6 frosted-glass
 * icon actions (Translate, Region Vision, Full Vision, OCR, Summary, Chat/Task) that trigger
 * on drag-and-release while keeping uncovered screen areas 100% touch-through.
 */
final class UdonAssistSession extends VoiceInteractionSession
        implements AssistantService.StateListener {
    private static final String TAG = "UdonAssistSession";
    static final String EXTRA_INITIAL_MODE = "initial_mode";

    private enum UiMode {
        ORB,
        CHAT_BAR,
        SELECTING,
        LIVE_STICKER,
        TRANSLATE_OVERLAY,
        RESULT_SHEET
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mWork = Executors.newSingleThreadExecutor();
    private final ModelClient mModel = new ModelClient();
    private final AtomicLong mReqGen = new AtomicLong();

    private UdonTheme mTheme;
    private FrameLayout mRoot;
    private FloatingOrbMenuView mOrbView;
    private LinearLayout mChatBarWrap;
    private EditText mChatInput;
    private TextView mChatModeChip;
    private TextView mChatBgStatus;

    private RegionSelectOverlayView mRegionView;
    private LiveStickerOverlayView mLiveStickerView;
    private TranslationOverlayView mTranslationView;
    private AssistResultSheet mResultSheet;
    private volatile boolean mGifRecording = false;
    private final AtomicLong mGifRecGen = new AtomicLong();

    private UiMode mMode = UiMode.ORB;
    private boolean mChatTaskMode = false; // false = 识屏对话, true = 后台代办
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
                        setUiMode(UiMode.ORB);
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
                        if ("save_img".equals(action)) {
                            saveCroppedStaticSticker(cropRect);
                        } else if ("record_gif".equals(action)) {
                            startLiveGifRecording(cropRect);
                        } else if ("translate".equals(action)) {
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
                        setUiMode(UiMode.ORB);
                    }
                });
        mRoot.addView(mRegionView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2.5: Touch-through Live Photo GIF recorder & Gallery save confirmation pill
        mLiveStickerView = new LiveStickerOverlayView(getContext(), mTheme,
                new LiveStickerOverlayView.Listener() {
                    @Override
                    public void onStopRecording() {
                        mGifRecording = false;
                    }

                    @Override
                    public void onCancelRecording() {
                        mGifRecGen.incrementAndGet();
                        mGifRecording = false;
                        setUiMode(UiMode.ORB);
                    }

                    @Override
                    public void onShareSaved(Uri uri, String mimeType) {
                        setUiMode(UiMode.ORB);
                        StickerMediaSaver.shareSticker(getContext(), uri, mimeType);
                    }

                    @Override
                    public void onReselect() {
                        openRegionSelector(hasSilentCapturePerm());
                    }

                    @Override
                    public void onDoneToOrb() {
                        setUiMode(UiMode.ORB);
                    }

                    @Override
                    public void onTouchableAreaChanged() {
                        requestInsetsRefresh();
                    }
                });
        mRoot.addView(mLiveStickerView, new FrameLayout.LayoutParams(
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
                        setUiMode(UiMode.ORB);
                    }

                    @Override
                    public void onTouchableAreaChanged() {
                        requestInsetsRefresh();
                    }
                });
        mRoot.addView(mResultSheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4: Liquid-glass compact Chat / Background Task composer bar (opened from "对话" orb icon)
        mChatBarWrap = buildGlassChatBar();
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        barLp.leftMargin = dp(12);
        barLp.rightMargin = dp(12);
        barLp.bottomMargin = dp(14);
        mRoot.addView(mChatBarWrap, barLp);

        // Layer 5: Liquid-glass Floating Orb + Long-Press Radial Arc Icon Menu (default Power-key state)
        mOrbView = new FloatingOrbMenuView(getContext(), mTheme,
                new FloatingOrbMenuView.Listener() {
                    @Override
                    public void onActionTriggered(String actionId) {
                        handleOrbAction(actionId);
                    }

                    @Override
                    public void onCloseRequested() {
                        closeSessionGracefully();
                    }

                    @Override
                    public void onTouchableAreaChanged() {
                        requestInsetsRefresh();
                    }
                });
        mRoot.addView(mOrbView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        return mRoot;
    }

    private void handleOrbAction(String actionId) {
        switch (actionId) {
            case "translate":
                ensureFreshScreenAndRun(() -> runTranslationOnCurrentBitmap(
                        TaskStore.getTranslateTargetLang(getContext()), true));
                break;
            case "crop":
                openRegionSelector(hasSilentCapturePerm());
                break;
            case "vision":
                ensureFreshScreenAndRun(() -> startVisionAnalysis("explain", null, null));
                break;
            case "ocr":
                ensureFreshScreenAndRun(() -> startVisionAnalysis("ocr", null, null));
                break;
            case "summary":
                ensureFreshScreenAndRun(() -> startVisionAnalysis("summarize", null, null));
                break;
            case "chat":
                setUiMode(UiMode.CHAT_BAR);
                mMain.post(() -> focusInputField(mChatInput));
                break;
            default:
                break;
        }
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

        // Long-pressing Power opens the translucent floating orb directly!
        setUiMode(UiMode.ORB);
        if (mOrbView != null) {
            mOrbView.resetToOrb();
        }

        String initMode = args != null ? args.getString(EXTRA_INITIAL_MODE, "") : "";
        if ("translate".equals(initMode)) {
            mMain.postDelayed(() -> ensureScreenAndRun(() -> runTranslationOnCurrentBitmap(
                    TaskStore.getTranslateTargetLang(getContext()), false)), 120);
        } else if ("select".equals(initMode)) {
            mMain.postDelayed(() -> openRegionSelector(false), 120);
        } else if ("chat".equals(initMode)) {
            setUiMode(UiMode.CHAT_BAR);
        }
    }

    @Override
    public void onHide() {
        super.onHide();
        mReqGen.incrementAndGet();
        mGifRecGen.incrementAndGet();
        mGifRecording = false;
        mModel.cancel();
        setOverlayFocusable(false);
        AssistantService.setListener(null);
    }

    @Override
    public void onDestroy() {
        mReqGen.incrementAndGet();
        mGifRecGen.incrementAndGet();
        mGifRecording = false;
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
        if (mMode == UiMode.ORB && mOrbView != null && mOrbView.isMenuExpanded()) {
            mOrbView.collapseMenu();
            return;
        }
        if (mMode != UiMode.ORB) {
            setUiMode(UiMode.ORB);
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

        if (mMode == UiMode.ORB) {
            mOrbView.collectTouchableRects(rects);
        } else if (mMode == UiMode.CHAT_BAR) {
            addViewRect(mChatBarWrap, rects);
        } else if (mMode == UiMode.LIVE_STICKER) {
            mLiveStickerView.collectTouchableRects(rects);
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
        boolean running = "running".equals(snapshot.state);
        boolean active = running || snapshot.hasSession;
        if (mOrbView != null) {
            mOrbView.setBackgroundTaskStatus(active, running);
        }
        if (mChatBgStatus != null) {
            if (active) {
                String label = running
                        ? "后台代办中 · " + (snapshot.currentApp.isEmpty() ? "执行中" : snapshot.currentApp)
                                + (snapshot.steps > 0 ? "（" + snapshot.steps + " 步）" : "")
                        : "后台工作区就绪 · 点此查看或接管";
                mChatBgStatus.setText(label);
                mChatBgStatus.setVisibility(View.VISIBLE);
            } else {
                mChatBgStatus.setVisibility(View.GONE);
            }
            requestInsetsRefresh();
        }
    }

    private LinearLayout buildGlassChatBar() {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UdonTheme.roundRect(
                mTheme.surfaceElevated, mTheme.hairline, dp(1), dp(24)));
        card.setElevation(dp(12));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setClickable(true);
        card.setVisibility(View.GONE);

        mChatBgStatus = new TextView(getContext());
        mChatBgStatus.setTextColor(mTheme.accent);
        mChatBgStatus.setTextSize(12);
        mChatBgStatus.setTypeface(UdonTheme.FONT_MEDIUM);
        mChatBgStatus.setPadding(dp(10), dp(5), dp(10), dp(5));
        mChatBgStatus.setBackground(UdonTheme.roundRect(
                mTheme.accentSoft, Color.TRANSPARENT, 0, dp(12)));
        mChatBgStatus.setVisibility(View.GONE);
        mChatBgStatus.setOnClickListener(v -> openMainApp());
        LinearLayout.LayoutParams bgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bgLp.bottomMargin = dp(8);
        card.addView(mChatBgStatus, bgLp);

        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(UdonTheme.roundRect(
                mTheme.isDark ? Color.parseColor("#9914141A") : Color.parseColor("#CCFFFFFF"),
                mTheme.hairline, dp(1), dp(20)));
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));

        // Tap avatar to collapse right back into floating orb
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
        avatar.setContentDescription("收起为悬浮球");
        avatar.setOnClickListener(v -> setUiMode(UiMode.ORB));
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        avLp.rightMargin = dp(6);
        bar.addView(avatar, avLp);

        mChatInput = new EditText(getContext());
        mChatInput.setBackground(null);
        mChatInput.setHint("问紫霄或后台代办…");
        mChatInput.setHintTextColor(mTheme.textMuted);
        mChatInput.setTextColor(mTheme.textPrimary);
        mChatInput.setTextSize(13.5f);
        mChatInput.setMaxLines(2);
        mChatInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mChatInput.setOnClickListener(v -> focusInputField(mChatInput));
        mChatInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) focusInputField(mChatInput);
        });
        mChatInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitChatBarPrompt();
                return true;
            }
            return false;
        });
        bar.addView(mChatInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mChatModeChip = new TextView(getContext());
        mChatModeChip.setText("识屏问");
        mChatModeChip.setTextSize(11.5f);
        mChatModeChip.setTypeface(UdonTheme.FONT_MEDIUM);
        mChatModeChip.setTextColor(mTheme.textSecondary);
        mChatModeChip.setPadding(dp(8), dp(6), dp(8), dp(6));
        mChatModeChip.setBackground(UdonTheme.roundRect(
                mTheme.surfaceAlt, Color.TRANSPARENT, 0, dp(12)));
        mChatModeChip.setOnClickListener(v -> {
            mChatTaskMode = !mChatTaskMode;
            updateChatModeChip();
        });
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mcLp.rightMargin = dp(5);
        bar.addView(mChatModeChip, mcLp);

        ImageView send = new ImageView(getContext());
        send.setImageResource(R.drawable.ic_send);
        send.setColorFilter(mTheme.sendFg);
        send.setBackground(UdonTheme.circle(mTheme.sendBg));
        send.setPadding(dp(8), dp(8), dp(8), dp(8));
        send.setOnClickListener(v -> submitChatBarPrompt());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        sendLp.rightMargin = dp(4);
        bar.addView(send, sendLp);

        TextView mainBtn = new TextView(getContext());
        mainBtn.setText("全屏");
        mainBtn.setTextColor(mTheme.textSecondary);
        mainBtn.setTextSize(11.5f);
        mainBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        mainBtn.setOnClickListener(v -> openMainApp());
        bar.addView(mainBtn);

        TextView backOrb = new TextView(getContext());
        backOrb.setText("×");
        backOrb.setTextColor(mTheme.textSecondary);
        backOrb.setTextSize(18);
        backOrb.setGravity(Gravity.CENTER);
        backOrb.setOnClickListener(v -> setUiMode(UiMode.ORB));
        bar.addView(backOrb, new LinearLayout.LayoutParams(dp(26), dp(34)));

        card.addView(bar);
        return card;
    }

    private void updateChatModeChip() {
        mChatModeChip.setText(mChatTaskMode ? "后台代办" : "识屏问");
        mChatModeChip.setTextColor(mChatTaskMode ? Color.WHITE : mTheme.textSecondary);
        mChatModeChip.setBackground(UdonTheme.roundRect(
                mChatTaskMode ? mTheme.accent : mTheme.surfaceAlt,
                Color.TRANSPARENT, 0, dp(12)));
        mChatInput.setHint(mChatTaskMode
                ? "结合当前屏幕，输入后台代办任务…"
                : "问紫霄或后台代办…");
    }

    private void submitChatBarPrompt() {
        String text = mChatInput.getText().toString().trim();
        if (text.isEmpty()) return;
        mChatInput.setText("");
        setOverlayFocusable(false);
        if (mChatTaskMode) {
            dispatchBackgroundTask(text, "");
        } else {
            ensureFreshScreenAndRun(() -> startVisionAnalysis("custom", text, null));
        }
    }

    private boolean hasSilentCapturePerm() {
        return getContext().checkSelfPermission("android.permission.READ_FRAME_BUFFER")
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * When READ_FRAME_BUFFER is available, always captures the live screen at the exact moment
     * the user triggers a radial orb action (so scrolling after summoning works seamlessly).
     * Otherwise falls back cleanly to the system assist screenshot delivered on summon.
     */
    private void ensureFreshScreenAndRun(Runnable action) {
        if (hasSilentCapturePerm()) {
            recaptureAndRun(action);
        } else {
            ensureScreenAndRun(action);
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
            mRegionView.show(mCapturedScreen, mScreenContext.imageBounds, mInsetTop, mInsetBottom);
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
        setUiMode(UiMode.ORB);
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

    private void saveCroppedStaticSticker(Rect cropRect) {
        if (mCapturedScreen == null || mCapturedScreen.isRecycled()) {
            Toast.makeText(getContext(), "当前屏幕图像已释放，请重新框选", Toast.LENGTH_SHORT).show();
            setUiMode(UiMode.ORB);
            return;
        }
        final Bitmap snapshot = mCapturedScreen.copy(Bitmap.Config.ARGB_8888, false);
        final Rect crop = cropRect != null ? new Rect(cropRect) : null;
        mWork.submit(() -> {
            try {
                StickerMediaSaver.SaveResult res =
                        StickerMediaSaver.saveStaticSticker(getContext(), snapshot, crop);
                mMain.post(() -> {
                    setUiMode(UiMode.LIVE_STICKER);
                    mLiveStickerView.showSavedResult(res, mInsetTop);
                });
            } catch (Exception e) {
                Log.e(TAG, "saveCroppedStaticSticker failed", e);
                mMain.post(() -> {
                    Toast.makeText(getContext(), "保存失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                    setUiMode(UiMode.ORB);
                });
            } finally {
                if (snapshot != null && !snapshot.isRecycled()) {
                    snapshot.recycle();
                }
            }
        });
    }

    private void startLiveGifRecording(Rect cropRect) {
        if (cropRect == null || cropRect.isEmpty()) {
            setUiMode(UiMode.ORB);
            return;
        }
        if (!hasSilentCapturePerm()) {
            Toast.makeText(getContext(),
                    "录制实况动图需要系统无感截屏权限（READ_FRAME_BUFFER），请刷入完整系统镜像；静态「存图」可直接用",
                    Toast.LENGTH_LONG).show();
            setUiMode(UiMode.ORB);
            return;
        }

        final long gen = mGifRecGen.incrementAndGet();
        mGifRecording = true;
        final Rect screenCrop = new Rect(cropRect);
        final Rect viewCrop = mapScreenCropToViewRect(screenCrop);

        setUiMode(UiMode.LIVE_STICKER);
        mLiveStickerView.showRecording(viewCrop, mInsetTop, mInsetBottom);

        // Capture up to 4.0 seconds at ~10 fps (<=360px longest edge) directly via SurfaceFlinger
        final int frameIntervalMs = 100;
        final int maxFrames = 40;
        final float maxSec = 4.0f;
        final int maxEdge = 360;

        mWork.submit(() -> {
            // Wait ~160ms so the dismissed RegionSelectOverlayView has fully left the compositor
            // before frame 0 is captured.
            SystemClock.sleep(160);
            if (!mGifRecording || mGifRecGen.get() != gen) return;
            List<Bitmap> frames = new ArrayList<>(maxFrames);
            long startElapsed = SystemClock.elapsedRealtime();
            try {
                while (mGifRecording && mGifRecGen.get() == gen && frames.size() < maxFrames) {
                    long tickStart = SystemClock.elapsedRealtime();
                    Bitmap frame = ScreenCapturer.captureRegionSync(getContext(), screenCrop, maxEdge);
                    if (frame != null) {
                        frames.add(frame);
                        final int count = frames.size();
                        final float sec = Math.min(maxSec,
                                (SystemClock.elapsedRealtime() - startElapsed) / 1000f);
                        mMain.post(() -> {
                            if (mGifRecGen.get() == gen) {
                                mLiveStickerView.updateRecordingProgress(count, sec, maxSec);
                            }
                        });
                    }
                    long spent = SystemClock.elapsedRealtime() - tickStart;
                    long wait = frameIntervalMs - spent;
                    if (wait > 5 && mGifRecording && mGifRecGen.get() == gen) {
                        SystemClock.sleep(wait);
                    }
                }
                if (mGifRecGen.get() != gen) return;
                if (frames.isEmpty()) {
                    mMain.post(() -> {
                        Toast.makeText(getContext(), "未捕获到动态画面（页面可能受隐私保护）",
                                Toast.LENGTH_SHORT).show();
                        setUiMode(UiMode.ORB);
                    });
                    return;
                }
                mMain.post(() -> {
                    if (mGifRecGen.get() == gen) mLiveStickerView.showEncoding();
                });
                StickerMediaSaver.SaveResult res =
                        StickerMediaSaver.saveAnimatedGifSticker(getContext(), frames, frameIntervalMs);
                if (mGifRecGen.get() != gen) return;
                mMain.post(() -> {
                    if (mGifRecGen.get() == gen) {
                        setUiMode(UiMode.LIVE_STICKER);
                        mLiveStickerView.showSavedResult(res, mInsetTop);
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "startLiveGifRecording failed", e);
                if (mGifRecGen.get() == gen) {
                    mMain.post(() -> {
                        Toast.makeText(getContext(), "生成动图失败：" + e.getMessage(),
                                Toast.LENGTH_SHORT).show();
                        setUiMode(UiMode.ORB);
                    });
                }
            } finally {
                mGifRecording = false;
                for (Bitmap b : frames) {
                    if (b != null && !b.isRecycled()) b.recycle();
                }
            }
        });
    }

    private void setUiMode(UiMode mode) {
        mMode = mode;
        if (mode != UiMode.CHAT_BAR && mode != UiMode.RESULT_SHEET) {
            setOverlayFocusable(false);
        }
        if (mode != UiMode.LIVE_STICKER) {
            mGifRecGen.incrementAndGet();
            mGifRecording = false;
            mLiveStickerView.hide();
        }
        mOrbView.setVisibility(mode == UiMode.ORB ? View.VISIBLE : View.GONE);
        mChatBarWrap.setVisibility(mode == UiMode.CHAT_BAR ? View.VISIBLE : View.GONE);
        if (mode != UiMode.SELECTING) mRegionView.hide();
        if (mode != UiMode.TRANSLATE_OVERLAY) mTranslationView.hide();
        if (mode != UiMode.RESULT_SHEET) mResultSheet.hide();
        requestInsetsRefresh();
    }

    private void applyInsetsToChildren() {
        if (mOrbView != null) {
            mOrbView.updateInsets(mInsetTop, mInsetBottom);
        }
        if (mChatBarWrap != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mChatBarWrap.getLayoutParams();
            lp.bottomMargin = mInsetBottom + dp(12);
            mChatBarWrap.setLayoutParams(lp);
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
