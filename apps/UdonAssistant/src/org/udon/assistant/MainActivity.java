package org.udon.assistant;

import android.Manifest;
import android.app.Activity;
import android.companion.virtual.VirtualDeviceManager;
import android.companion.virtual.computercontrol.ComputerControlSession;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.provider.Settings;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Editorial Stone (Light) & Matte Obsidian (Dark) conversational AI assistant UI.
 * Zero neon clutter, generous breathing room, unified bottom composer card, borderless
 * editorial response flow, embedded ComputerControl InteractiveMirror, and instant
 * Light / Dark / System theme switching.
 */
public final class MainActivity extends Activity implements AssistantService.StateListener {
    static final String EXTRA_OPEN_RECORD_ID = "open_record_id";
    private static final String[] LANG_CODES = {"zh-CN", "en", "ja", "ko"};
    private static final String[] LANG_LABELS = {"简体中文", "英文", "日文", "韩文"};
    private static final Typeface FONT_MEDIUM = UdonTheme.FONT_MEDIUM;
    private static final Typeface FONT_REGULAR = UdonTheme.FONT_REGULAR;

    // Resolved palette for current theme (Light Warm Porcelain vs Dark Matte Obsidian)
    private boolean mIsDark;
    private int cBg;
    private int cSurface;
    private int cSurfaceAlt;
    private int cHairline;
    private int cDrawerBg;
    private int cTextPrimary;
    private int cTextSecondary;
    private int cTextMuted;
    private int cAccent;
    private int cSendBg;
    private int cSendFg;
    private int cGreen;
    private int cAmber;
    private int cRed;

    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
    private final ExecutorService mCheckExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong mCheckGen = new AtomicLong();
    private volatile ModelClient mProbeClient;

    private boolean mTaskMode = true; // true = 后台代办, false = 对话
    private boolean mPreviewExpanded = false;
    private boolean mShowWelcome = true;
    private boolean mDrawerOpen = false;
    private int mDrawerTab = 0; // 0 = 历史, 1 = 收藏
    private boolean mSettingsOpen = false;
    private TaskStore.TaskRecord mViewingRecord = null;
    private String mLastObservedTaskId = "";
    private String mRenderedTurnsSignature = "";

    // Layout refs
    private LinearLayout mTopBar;
    private TextView mModelHeaderText;
    private LinearLayout mWelcomeView;
    private TextView mWelcomeCaption;

    // Editorial conversation stream
    private ScrollView mChatScroll;
    private LinearLayout mHistoryTurnsContainer;
    private TextView mUserPromptText;
    private ImageView mAssistMark;
    private View mAssistStatusDot;
    private TextView mAssistStatusTitle;
    private TextView mDisplayTag;
    private TextView mAssistActionSubtitle;
    private LinearLayout mStepRailWrap;
    private LinearLayout mStepRailLines;
    private TextView mResultBodyText;
    private TextView mUnfinishedNotice;
    private LinearLayout mActionRow1;
    private LinearLayout mActionRow2;
    private TextView mChipPreview;
    private TextView mChipPause;
    private TextView mChipResume;
    private TextView mChipHandoff;
    private TextView mChipDiscard;
    private TextView mChipCopy;
    private LinearLayout mMirrorWrap;
    private TextView mMirrorCaption;
    private SessionMirrorView mMirrorView;

    // Unified floating bottom composer
    private LinearLayout mComposerDock;
    private EditText mPromptInput;
    private TextView mSegTask;
    private TextView mSegChat;
    private ImageView mSendButton;

    // Side drawer
    private View mDrawerScrim;
    private LinearLayout mDrawerPanel;
    private TextView mDrawerTabHistory;
    private TextView mDrawerTabFav;
    private View mDrawerUnderlineHistory;
    private View mDrawerUnderlineFav;
    private LinearLayout mDrawerListContainer;
    private TextView mDrawerSettingsSub;

    // Settings overlay
    private LinearLayout mSettingsOverlay;
    private final TextView[] mThemeButtons = new TextView[3];
    private final TextView[] mLangButtons = new TextView[4];
    private final TextView[] mOrbLabelButtons = new TextView[2];
    private EditText mEndpointInput;
    private EditText mModelInput;
    private EditText mApiKeyInput;
    private TextView mCheckStatusText;
    private TextView mWakeDiagText;
    private TextView mDiagText;

    private int mInsetTop = 0;
    private int mInsetBottom = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        resolvePalette();

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(cBg);

        LinearLayout mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);
        mainCol.addView(buildTopBar());
        mainCol.addView(buildMainStage(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mainCol.addView(buildComposerDock());
        root.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Side drawer & scrim
        mDrawerScrim = new View(this);
        mDrawerScrim.setBackgroundColor(mIsDark ? Color.parseColor("#99000000")
                : Color.parseColor("#55000000"));
        mDrawerScrim.setVisibility(View.GONE);
        mDrawerScrim.setAlpha(0f);
        mDrawerScrim.setOnClickListener(v -> closeDrawer());
        root.addView(mDrawerScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mDrawerPanel = buildDrawerPanel();
        mDrawerPanel.setVisibility(View.GONE);
        root.addView(mDrawerPanel, new FrameLayout.LayoutParams(
                dp(296), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));

        // Full-screen Settings overlay
        mSettingsOverlay = buildSettingsOverlay();
        mSettingsOverlay.setVisibility(View.GONE);
        root.addView(mSettingsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            mInsetTop = sys.top;
            mInsetBottom = Math.max(sys.bottom, ime.bottom);
            applyInsets();
            return insets;
        });

        setContentView(root);
        applySystemBarAppearance();
        updateModeToggle();
        refreshHeaderModel();
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String recordId = intent.getStringExtra(EXTRA_OPEN_RECORD_ID);
        if (recordId != null && !recordId.isEmpty()) {
            for (TaskStore.TaskRecord r : TaskStore.loadHistory(this)) {
                if (recordId.equals(r.id)) {
                    mViewingRecord = r;
                    mShowWelcome = false;
                    renderCurrentView(AssistantService.currentState());
                    return;
                }
            }
        }
    }

    private void resolvePalette() {
        UdonTheme t = UdonTheme.resolve(this);
        mIsDark = t.isDark;
        cBg = t.bg;
        cSurface = t.surface;
        cSurfaceAlt = t.surfaceAlt;
        cHairline = t.hairline;
        cDrawerBg = t.drawerBg;
        cTextPrimary = t.textPrimary;
        cTextSecondary = t.textSecondary;
        cTextMuted = t.textMuted;
        cAccent = t.accent;
        cSendBg = t.sendBg;
        cSendFg = t.sendFg;
        cGreen = t.green;
        cAmber = t.amber;
        cRed = t.red;
    }

    private void applySystemBarAppearance() {
        WindowInsetsController ctrl = getWindow().getInsetsController();
        if (ctrl == null) return;
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        ctrl.setSystemBarsAppearance(mIsDark ? 0 : mask, mask);
    }

    private void applyInsets() {
        if (mTopBar != null) {
            mTopBar.setPadding(dp(12), mInsetTop + dp(6), dp(12), dp(6));
        }
        if (mComposerDock != null) {
            mComposerDock.setPadding(dp(16), dp(6), dp(16), mInsetBottom + dp(12));
        }
        if (mDrawerPanel != null) {
            mDrawerPanel.setPadding(dp(18), mInsetTop + dp(16), dp(18), mInsetBottom + dp(14));
        }
        if (mSettingsOverlay != null) {
            mSettingsOverlay.setPadding(0, mInsetTop, 0, mInsetBottom);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        AssistantService.setListener(this);
        refreshHeaderModel();
        refreshDiagnostics();
    }

    @Override
    protected void onStop() {
        super.onStop();
        AssistantService.setListener(null);
        if (mMirrorView != null) {
            mMirrorView.detach();
        }
    }

    @Override
    protected void onDestroy() {
        cancelConnectionCheck();
        if (mMirrorView != null) {
            mMirrorView.release();
        }
        mCheckExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mSettingsOpen) {
            closeSettings();
        } else if (mDrawerOpen) {
            closeDrawer();
        } else {
            super.onBackPressed();
        }
    }

    private View buildTopBar() {
        mTopBar = new LinearLayout(this);
        mTopBar.setOrientation(LinearLayout.HORIZONTAL);
        mTopBar.setGravity(Gravity.CENTER_VERTICAL);
        mTopBar.setPadding(dp(12), dp(8), dp(12), dp(6));

        ImageView menuBtn = iconButton(R.drawable.ic_menu, cTextPrimary, "菜单");
        menuBtn.setOnClickListener(v -> openDrawer());
        mTopBar.addView(menuBtn);

        FrameLayout centerWrap = new FrameLayout(this);
        mModelHeaderText = new TextView(this);
        mModelHeaderText.setTextColor(cTextPrimary);
        mModelHeaderText.setTextSize(14.5f);
        mModelHeaderText.setTypeface(FONT_MEDIUM);
        mModelHeaderText.setSingleLine(true);
        mModelHeaderText.setEllipsize(TextUtils.TruncateAt.END);
        mModelHeaderText.setMaxWidth(dp(220));
        mModelHeaderText.setPadding(dp(12), dp(8), dp(12), dp(8));
        mModelHeaderText.setOnClickListener(v -> openSettings());
        centerWrap.addView(mModelHeaderText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        mTopBar.addView(centerWrap, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView newBtn = iconButton(R.drawable.ic_new_chat, cTextPrimary, "新建对话");
        newBtn.setOnClickListener(v -> resetToWelcome());
        mTopBar.addView(newBtn);
        return mTopBar;
    }

    private View buildMainStage() {
        FrameLayout stage = new FrameLayout(this);

        // 1. Minimalist Editorial Welcome Screen with big cute chibi character avatar
        mWelcomeView = new LinearLayout(this);
        mWelcomeView.setOrientation(LinearLayout.VERTICAL);
        mWelcomeView.setGravity(Gravity.CENTER);
        mWelcomeView.setPadding(dp(32), dp(12), dp(32), dp(52));

        View heroAvatar = chibiAvatar(dp(148), true, R.drawable.udon_chibi_avatar);
        LinearLayout.LayoutParams bmLp = new LinearLayout.LayoutParams(dp(148), dp(148));
        bmLp.bottomMargin = dp(22);
        mWelcomeView.addView(heroAvatar, bmLp);

        TextView heading = new TextView(this);
        heading.setText("有什么可以帮你？");
        heading.setTextColor(cTextPrimary);
        heading.setTextSize(26);
        heading.setLetterSpacing(-0.015f);
        heading.setTypeface(FONT_MEDIUM);
        heading.setGravity(Gravity.CENTER);
        mWelcomeView.addView(heading);

        mWelcomeCaption = new TextView(this);
        mWelcomeCaption.setText("后台独立运行 · 主屏零打扰");
        mWelcomeCaption.setTextColor(cTextSecondary);
        mWelcomeCaption.setTextSize(13.5f);
        mWelcomeCaption.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        capLp.topMargin = dp(10);
        mWelcomeView.addView(mWelcomeCaption, capLp);

        stage.addView(mWelcomeView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. Borderless Editorial Conversation Stream
        mChatScroll = new ScrollView(this);
        mChatScroll.setVisibility(View.GONE);
        mChatScroll.setClipToPadding(false);
        mChatScroll.setVerticalScrollBarEnabled(false);

        LinearLayout stream = new LinearLayout(this);
        stream.setOrientation(LinearLayout.VERTICAL);
        stream.setPadding(dp(20), dp(10), dp(20), dp(24));

        // Earlier turns in multi-turn conversations
        mHistoryTurnsContainer = new LinearLayout(this);
        mHistoryTurnsContainer.setOrientation(LinearLayout.VERTICAL);
        mHistoryTurnsContainer.setVisibility(View.GONE);
        stream.addView(mHistoryTurnsContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Latest user message bubble (soft matte pill, right-aligned)
        LinearLayout userWrap = new LinearLayout(this);
        userWrap.setOrientation(LinearLayout.HORIZONTAL);
        userWrap.setGravity(Gravity.END);
        LinearLayout.LayoutParams uwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uwLp.bottomMargin = dp(22);

        mUserPromptText = new TextView(this);
        mUserPromptText.setTextColor(cTextPrimary);
        mUserPromptText.setTextSize(15);
        mUserPromptText.setLineSpacing(dp(3), 1.2f);
        mUserPromptText.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(20)));
        mUserPromptText.setPadding(dp(16), dp(11), dp(16), dp(11));
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        upLp.leftMargin = dp(52);
        userWrap.addView(mUserPromptText, upLp);
        stream.addView(userWrap, uwLp);

        // Assistant response (clean borderless editorial flow directly on canvas)
        LinearLayout assistHeader = new LinearLayout(this);
        assistHeader.setOrientation(LinearLayout.HORIZONTAL);
        assistHeader.setGravity(Gravity.CENTER_VERTICAL);

        View assistAvatar = chibiAvatar(dp(28), false, R.drawable.udon_chibi_mini);
        LinearLayout.LayoutParams amLp = new LinearLayout.LayoutParams(dp(28), dp(28));
        amLp.rightMargin = dp(10);
        assistHeader.addView(assistAvatar, amLp);

        mAssistStatusDot = new View(this);
        mAssistStatusDot.setBackground(circle(cGreen));
        LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(dp(6), dp(6));
        sdLp.rightMargin = dp(7);
        assistHeader.addView(mAssistStatusDot, sdLp);

        mAssistStatusTitle = new TextView(this);
        mAssistStatusTitle.setTextColor(cTextPrimary);
        mAssistStatusTitle.setTextSize(13.5f);
        mAssistStatusTitle.setTypeface(FONT_MEDIUM);
        assistHeader.addView(mAssistStatusTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mDisplayTag = new TextView(this);
        mDisplayTag.setTextColor(cTextSecondary);
        mDisplayTag.setTextSize(11.5f);
        mDisplayTag.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(8)));
        mDisplayTag.setPadding(dp(8), dp(3), dp(8), dp(3));
        mDisplayTag.setVisibility(View.GONE);
        assistHeader.addView(mDisplayTag);
        stream.addView(assistHeader);

        mAssistActionSubtitle = new TextView(this);
        mAssistActionSubtitle.setTextColor(cTextSecondary);
        mAssistActionSubtitle.setTextSize(13);
        mAssistActionSubtitle.setPadding(dp(29), dp(4), 0, 0);
        stream.addView(mAssistActionSubtitle);

        // Subtle left-rail step log (thinking-trace style)
        mStepRailWrap = new LinearLayout(this);
        mStepRailWrap.setOrientation(LinearLayout.HORIZONTAL);
        mStepRailWrap.setVisibility(View.GONE);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(10);
        srLp.leftMargin = dp(9);

        View railBar = new View(this);
        railBar.setBackgroundColor(cHairline);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                dp(2), ViewGroup.LayoutParams.MATCH_PARENT);
        rbLp.rightMargin = dp(14);
        mStepRailWrap.addView(railBar, rbLp);

        mStepRailLines = new LinearLayout(this);
        mStepRailLines.setOrientation(LinearLayout.VERTICAL);
        mStepRailWrap.addView(mStepRailLines, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stream.addView(mStepRailWrap, srLp);

        // Editorial body text (directly on canvas, crisp typography)
        mResultBodyText = new TextView(this);
        mResultBodyText.setTextColor(cTextPrimary);
        mResultBodyText.setTextSize(15.5f);
        mResultBodyText.setLineSpacing(dp(4), 1.32f);
        mResultBodyText.setTextIsSelectable(true);
        mResultBodyText.setPadding(0, dp(14), 0, 0);
        mResultBodyText.setVisibility(View.GONE);
        stream.addView(mResultBodyText);

        // Subtle notice banner (only for pause / intervention / failure)
        mUnfinishedNotice = new TextView(this);
        mUnfinishedNotice.setTextColor(cTextPrimary);
        mUnfinishedNotice.setTextSize(13.5f);
        mUnfinishedNotice.setLineSpacing(dp(2), 1.2f);
        mUnfinishedNotice.setBackground(roundRect(cSurfaceAlt, cHairline, dp(12)));
        mUnfinishedNotice.setPadding(dp(14), dp(10), dp(14), dp(10));
        mUnfinishedNotice.setVisibility(View.GONE);
        LinearLayout.LayoutParams unLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        unLp.topMargin = dp(12);
        stream.addView(mUnfinishedNotice, unLp);

        // Clean monochrome action chips
        mActionRow1 = new LinearLayout(this);
        mActionRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1Lp.topMargin = dp(14);

        mChipPreview = actionChip("实时画面", false);
        mChipPreview.setOnClickListener(v -> {
            mPreviewExpanded = !mPreviewExpanded;
            onStateChanged(AssistantService.currentState());
        });
        mChipPause = actionChip("暂停介入", false);
        mChipPause.setOnClickListener(v -> {
            mPreviewExpanded = true;
            AssistantService.sendCommand(this, "pause");
        });
        mChipResume = actionChip("继续执行", true);
        mChipResume.setOnClickListener(v -> AssistantService.sendCommand(this, "resume"));
        mActionRow1.addView(mChipPreview, weightedLp(1f, 0, dp(8)));
        mActionRow1.addView(mChipPause, weightedLp(1f, 0, dp(8)));
        mActionRow1.addView(mChipResume, weightedLp(1f, 0, 0));
        stream.addView(mActionRow1, r1Lp);

        mActionRow2 = new LinearLayout(this);
        mActionRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(8);

        mChipHandoff = actionChip("移到主屏接管", true);
        mChipHandoff.setOnClickListener(v -> AssistantService.sendCommand(this, "handoff"));
        mChipDiscard = actionChip("结束", false);
        mChipDiscard.setOnClickListener(v -> AssistantService.sendCommand(this, "discard"));
        mChipCopy = actionChip("复制结果", false);
        mChipCopy.setPadding(dp(16), dp(9), dp(16), dp(9));
        mChipCopy.setOnClickListener(v -> copyCurrentResult());
        mActionRow2.addView(mChipHandoff, weightedLp(1.3f, 0, dp(8)));
        mActionRow2.addView(mChipDiscard, weightedLp(0.8f, 0, dp(8)));
        mActionRow2.addView(mChipCopy, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        stream.addView(mActionRow2, r2Lp);

        // Live InteractiveMirror container
        mMirrorWrap = new LinearLayout(this);
        mMirrorWrap.setOrientation(LinearLayout.VERTICAL);
        mMirrorWrap.setBackground(roundRect(cSurface, cHairline, dp(18)));
        mMirrorWrap.setPadding(dp(12), dp(12), dp(12), dp(12));
        mMirrorWrap.setVisibility(View.GONE);

        mMirrorCaption = new TextView(this);
        mMirrorCaption.setTextColor(cTextSecondary);
        mMirrorCaption.setTextSize(12.5f);
        mMirrorCaption.setPadding(dp(2), 0, dp(2), dp(8));
        mMirrorWrap.addView(mMirrorCaption);

        mMirrorView = new SessionMirrorView(this);
        mMirrorWrap.addView(mMirrorView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        LinearLayout.LayoutParams mwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mwLp.topMargin = dp(14);
        stream.addView(mMirrorWrap, mwLp);

        mChatScroll.addView(stream);
        stage.addView(mChatScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return stage;
    }

    /** Single unified floating bottom composer card (Claude / ChatGPT mobile ergonomics). */
    private View buildComposerDock() {
        mComposerDock = new LinearLayout(this);
        mComposerDock.setOrientation(LinearLayout.VERTICAL);
        mComposerDock.setPadding(dp(16), dp(6), dp(16), dp(12));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(cSurface, cHairline, dp(24)));
        card.setPadding(dp(16), dp(12), dp(12), dp(10));
        card.setElevation(mIsDark ? 0f : dp(3));

        mPromptInput = new EditText(this);
        mPromptInput.setHint("输入任务，或直接提问…");
        mPromptInput.setHintTextColor(cTextMuted);
        mPromptInput.setTextColor(cTextPrimary);
        mPromptInput.setTextSize(15.5f);
        mPromptInput.setBackground(null);
        mPromptInput.setMinLines(1);
        mPromptInput.setMaxLines(5);
        mPromptInput.setPadding(dp(2), dp(2), dp(4), dp(10));
        card.addView(mPromptInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Inline toolbar inside the same card
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        // Compact tactile segmented switch (后台代办 | 对话)
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(16)));
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));

        mSegTask = new TextView(this);
        mSegTask.setText("后台代办");
        mSegTask.setTextSize(12.5f);
        mSegTask.setPadding(dp(11), dp(5), dp(11), dp(5));
        mSegTask.setOnClickListener(v -> {
            mTaskMode = true;
            updateModeToggle();
        });

        mSegChat = new TextView(this);
        mSegChat.setText("对话");
        mSegChat.setTextSize(12.5f);
        mSegChat.setPadding(dp(11), dp(5), dp(11), dp(5));
        mSegChat.setOnClickListener(v -> {
            mTaskMode = false;
            updateModeToggle();
        });

        seg.addView(mSegTask);
        seg.addView(mSegChat);
        bar.addView(seg);

        // Subtle star icon to save draft into favorites
        ImageView favBtn = new ImageView(this);
        favBtn.setImageResource(R.drawable.ic_star);
        favBtn.setImageTintList(ColorStateList.valueOf(cTextSecondary));
        favBtn.setContentDescription("收藏草稿");
        favBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        favBtn.setDefaultFocusHighlightEnabled(false);
        favBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        favBtn.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (text.isEmpty()) {
                toast("请先输入内容");
                return;
            }
            boolean added = TaskStore.saveFavorite(this, text);
            toast(added ? "已收藏" : "已在收藏中");
        });
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        fbLp.leftMargin = dp(6);
        bar.addView(favBtn, fbLp);

        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        // High-contrast monochrome circular send button
        mSendButton = new ImageView(this);
        mSendButton.setImageResource(R.drawable.ic_send);
        mSendButton.setImageTintList(ColorStateList.valueOf(cSendFg));
        mSendButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mSendButton.setContentDescription("发送");
        mSendButton.setDefaultFocusHighlightEnabled(false);
        mSendButton.setBackground(circle(cSendBg));
        mSendButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        mSendButton.setOnClickListener(v -> submitPrompt());
        bar.addView(mSendButton, new LinearLayout.LayoutParams(dp(36), dp(36)));

        card.addView(bar);
        mComposerDock.addView(card);
        return mComposerDock;
    }

    private LinearLayout buildDrawerPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(cDrawerBg);
        panel.setClickable(true);
        panel.setPadding(dp(18), dp(20), dp(18), dp(14));

        // Top row: brand mark + title + compact New button
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        View mark = chibiAvatar(dp(34), false, R.drawable.udon_chibi_mini);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        mLp.rightMargin = dp(10);
        header.addView(mark, mLp);

        TextView title = new TextView(this);
        title.setText("助手");
        title.setTextColor(cTextPrimary);
        title.setTextSize(17);
        title.setTypeface(FONT_MEDIUM);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView newBtn = new TextView(this);
        newBtn.setText("+ 新建");
        newBtn.setTextColor(cTextPrimary);
        newBtn.setTextSize(13);
        newBtn.setTypeface(FONT_MEDIUM);
        newBtn.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(14)));
        newBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        newBtn.setOnClickListener(v -> {
            closeDrawer();
            resetToWelcome();
        });
        header.addView(newBtn);
        panel.addView(header);

        // Clean underlined tabs (历史 | 收藏)
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.topMargin = dp(18);

        LinearLayout colH = new LinearLayout(this);
        colH.setOrientation(LinearLayout.VERTICAL);
        colH.setGravity(Gravity.CENTER_HORIZONTAL);
        mDrawerTabHistory = new TextView(this);
        mDrawerTabHistory.setText("历史记录");
        mDrawerTabHistory.setSingleLine(true);
        mDrawerTabHistory.setTextSize(13.5f);
        mDrawerTabHistory.setPadding(dp(2), dp(6), dp(2), dp(8));
        mDrawerUnderlineHistory = new View(this);
        colH.addView(mDrawerTabHistory, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        colH.addView(mDrawerUnderlineHistory, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
        colH.setOnClickListener(v -> {
            mDrawerTab = 0;
            refreshDrawerContent();
        });

        LinearLayout colF = new LinearLayout(this);
        colF.setOrientation(LinearLayout.VERTICAL);
        colF.setGravity(Gravity.CENTER_HORIZONTAL);
        mDrawerTabFav = new TextView(this);
        mDrawerTabFav.setText("我的收藏");
        mDrawerTabFav.setSingleLine(true);
        mDrawerTabFav.setTextSize(13.5f);
        mDrawerTabFav.setPadding(dp(2), dp(6), dp(2), dp(8));
        mDrawerUnderlineFav = new View(this);
        colF.addView(mDrawerTabFav, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        colF.addView(mDrawerUnderlineFav, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
        colF.setOnClickListener(v -> {
            mDrawerTab = 1;
            refreshDrawerContent();
        });

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        colLp.rightMargin = dp(20);
        tabRow.addView(colH, colLp);
        tabRow.addView(colF);
        panel.addView(tabRow, trLp);
        panel.addView(hairlineView());

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        mDrawerListContainer = new LinearLayout(this);
        mDrawerListContainer.setOrientation(LinearLayout.VERTICAL);
        mDrawerListContainer.setPadding(0, dp(4), 0, dp(8));
        listScroll.addView(mDrawerListContainer);
        panel.addView(listScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        panel.addView(hairlineView());

        // Bottom clean Settings row
        LinearLayout settingsRow = new LinearLayout(this);
        settingsRow.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow.setGravity(Gravity.CENTER_VERTICAL);
        settingsRow.setPadding(dp(4), dp(14), dp(4), dp(6));
        settingsRow.setOnClickListener(v -> {
            closeDrawer();
            openSettings();
        });

        ImageView gear = new ImageView(this);
        gear.setImageResource(R.drawable.ic_settings);
        gear.setImageTintList(ColorStateList.valueOf(cTextSecondary));
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        gLp.rightMargin = dp(12);
        settingsRow.addView(gear, gLp);

        LinearLayout sCol = new LinearLayout(this);
        sCol.setOrientation(LinearLayout.VERTICAL);
        TextView sTitle = new TextView(this);
        sTitle.setText("设置");
        sTitle.setTextColor(cTextPrimary);
        sTitle.setTextSize(14.5f);
        sTitle.setTypeface(FONT_MEDIUM);
        sCol.addView(sTitle);
        mDrawerSettingsSub = new TextView(this);
        mDrawerSettingsSub.setTextColor(cTextSecondary);
        mDrawerSettingsSub.setTextSize(12);
        mDrawerSettingsSub.setSingleLine(true);
        mDrawerSettingsSub.setEllipsize(TextUtils.TruncateAt.END);
        sCol.addView(mDrawerSettingsSub);
        settingsRow.addView(sCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        panel.addView(settingsRow);
        return panel;
    }

    private LinearLayout buildSettingsOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setBackgroundColor(cBg);
        overlay.setClickable(true);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(dp(12), dp(8), dp(12), dp(8));

        ImageView back = iconButton(R.drawable.ic_back, cTextPrimary, "返回");
        back.setOnClickListener(v -> closeSettings());
        hdr.addView(back);

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextColor(cTextPrimary);
        title.setTextSize(17);
        title.setTypeface(FONT_MEDIUM);
        title.setGravity(Gravity.CENTER);
        hdr.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(new View(this), new LinearLayout.LayoutParams(dp(40), dp(40)));
        overlay.addView(hdr);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(4), dp(18), dp(32));

        // 1. Appearance (Follow System / Light Porcelain / Dark Obsidian)
        body.addView(sectionLabel("外观"));
        LinearLayout themeSeg = new LinearLayout(this);
        themeSeg.setOrientation(LinearLayout.HORIZONTAL);
        themeSeg.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(14)));
        themeSeg.setPadding(dp(4), dp(4), dp(4), dp(4));
        String[] themeLabels = {"跟随系统", "浅色", "深色"};
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            TextView tv = new TextView(this);
            tv.setText(themeLabels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(13.5f);
            tv.setPadding(0, dp(9), 0, dp(9));
            tv.setOnClickListener(v -> {
                if (TaskStore.getThemeMode(this) != mode) {
                    TaskStore.setThemeMode(this, mode);
                    recreate();
                }
            });
            mThemeButtons[i] = tv;
            themeSeg.addView(tv, weightedLp(1f, 0, 0));
        }
        body.addView(themeSeg, cardLp());

        // 2. Model & API
        body.addView(sectionLabel("模型与接口"));
        LinearLayout modelCard = groupCard();
        modelCard.addView(fieldLabel("Chat Completions 接口地址（HTTPS）"));
        mEndpointInput = settingField("https://.../v1/chat/completions",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        modelCard.addView(mEndpointInput, fieldLp());

        modelCard.addView(fieldLabel("模型名称（需支持图文）"));
        mModelInput = settingField("例如 deepseek-v4.1-flash-1214", InputType.TYPE_CLASS_TEXT);
        modelCard.addView(mModelInput, fieldLp());

        modelCard.addView(fieldLabel("API 密钥（Keystore AES-GCM 加密）"));
        mApiKeyInput = settingField("留空则保留当前已加密密钥",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        modelCard.addView(mApiKeyInput, fieldLp());

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(14), 0, 0);

        Button saveBtn = solidButton("保存配置", true);
        saveBtn.setOnClickListener(v -> {
            cancelConnectionCheck();
            try {
                TaskStore.saveModelConfig(this,
                        mEndpointInput.getText().toString(),
                        mModelInput.getText().toString(),
                        mApiKeyInput.getText().toString());
                mApiKeyInput.setText("");
                mCheckStatusText.setText("配置已保存");
                mCheckStatusText.setTextColor(cTextSecondary);
                refreshHeaderModel();
                toast("已保存");
            } catch (Exception e) {
                toast("保存失败：" + e.getMessage());
            }
        });
        Button checkBtn = solidButton("检测连接", false);
        checkBtn.setOnClickListener(v -> runConnectionCheck());
        btnRow.addView(saveBtn, weightedLp(1f, 0, dp(8)));
        btnRow.addView(checkBtn, weightedLp(1f, 0, 0));
        modelCard.addView(btnRow);

        mCheckStatusText = new TextView(this);
        mCheckStatusText.setTextColor(cTextSecondary);
        mCheckStatusText.setTextSize(13);
        mCheckStatusText.setPadding(0, dp(10), 0, 0);
        modelCard.addView(mCheckStatusText);
        body.addView(modelCard, cardLp());

        // 3. System Wake & Screen Vision
        body.addView(sectionLabel("系统唤醒与截屏能力"));
        LinearLayout wakeCard = groupCard();
        mWakeDiagText = new TextView(this);
        mWakeDiagText.setTextColor(cTextSecondary);
        mWakeDiagText.setTextSize(13.5f);
        mWakeDiagText.setLineSpacing(dp(3), 1.2f);
        wakeCard.addView(mWakeDiagText);

        wakeCard.addView(fieldLabel("截屏翻译默认目标语言"));
        LinearLayout langSeg = new LinearLayout(this);
        langSeg.setOrientation(LinearLayout.HORIZONTAL);
        langSeg.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(12)));
        langSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
        for (int i = 0; i < LANG_CODES.length; i++) {
            final String code = LANG_CODES[i];
            TextView tv = new TextView(this);
            tv.setText(LANG_LABELS[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(12.5f);
            tv.setPadding(0, dp(8), 0, dp(8));
            tv.setOnClickListener(v -> {
                TaskStore.setTranslateTargetLang(this, code);
                updateLangButtons();
            });
            mLangButtons[i] = tv;
            langSeg.addView(tv, weightedLp(1f, 0, 0));
        }
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lLp.bottomMargin = dp(10);
        wakeCard.addView(langSeg, lLp);

        wakeCard.addView(fieldLabel("悬浮球菜单样式"));
        LinearLayout orbStyleSeg = new LinearLayout(this);
        orbStyleSeg.setOrientation(LinearLayout.HORIZONTAL);
        orbStyleSeg.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(12)));
        orbStyleSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
        String[] orbStyleLabels = {"图标 + 文字", "纯图标（更小圈）"};
        for (int i = 0; i < 2; i++) {
            final boolean hide = (i == 1);
            TextView tv = new TextView(this);
            tv.setText(orbStyleLabels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(12.5f);
            tv.setPadding(0, dp(8), 0, dp(8));
            tv.setOnClickListener(v -> {
                TaskStore.setOrbHideLabels(this, hide);
                updateOrbLabelButtons();
            });
            mOrbLabelButtons[i] = tv;
            orbStyleSeg.addView(tv, weightedLp(1f, 0, 0));
        }
        LinearLayout.LayoutParams osLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        osLp.bottomMargin = dp(12);
        wakeCard.addView(orbStyleSeg, osLp);

        LinearLayout wakeBtnRow = new LinearLayout(this);
        wakeBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button defaultAssistBtn = solidButton("默认数字助手设置", false);
        defaultAssistBtn.setOnClickListener(v -> openSystemSetting(Settings.ACTION_VOICE_INPUT_SETTINGS));
        Button powerGestureBtn = solidButton("电源键手势设置", false);
        powerGestureBtn.setOnClickListener(v -> openSystemSetting("android.settings.GESTURE_SETTINGS"));
        wakeBtnRow.addView(defaultAssistBtn, weightedLp(1f, 0, dp(8)));
        wakeBtnRow.addView(powerGestureBtn, weightedLp(1f, 0, 0));
        wakeCard.addView(wakeBtnRow);

        Button testOverlayBtn = solidButton("立即体验无感覆盖层", true);
        testOverlayBtn.setOnClickListener(v -> {
            if (!UdonVoiceInteractionService.showOverlayNow(null)) {
                toast("请先在「默认数字助手设置」中选中紫霄助手");
            }
        });
        LinearLayout.LayoutParams toLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toLp.topMargin = dp(10);
        wakeCard.addView(testOverlayBtn, toLp);
        body.addView(wakeCard, cardLp());

        // 4. ComputerControl Engine
        body.addView(sectionLabel("后台控制引擎"));
        LinearLayout diagCard = groupCard();
        mDiagText = new TextView(this);
        mDiagText.setTextColor(cTextSecondary);
        mDiagText.setTextSize(13.5f);
        mDiagText.setLineSpacing(dp(3), 1.2f);
        diagCard.addView(mDiagText);

        Button previewBtn = solidButton("免密钥试开「设置」隐藏屏", false);
        previewBtn.setOnClickListener(v -> {
            mPreviewExpanded = true;
            mShowWelcome = false;
            mViewingRecord = null;
            closeSettings();
            AssistantService.openAppPreview(this, "com.android.settings");
        });
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = dp(12);
        diagCard.addView(previewBtn, pbLp);
        body.addView(diagCard, cardLp());

        TextView foot = new TextView(this);
        foot.setText("org.udon.assistant · v2.0 · Android 17 VoiceInteraction + ComputerControl");
        foot.setTextColor(cTextMuted);
        foot.setTextSize(12);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(12), 0, dp(12));
        body.addView(foot);

        scroll.addView(body);
        overlay.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return overlay;
    }

    private void submitPrompt() {
        String text = mPromptInput.getText().toString().trim();
        if (text.isEmpty()) {
            toast(mTaskMode ? "请先输入任务" : "请先输入问题");
            return;
        }
        String activeConvId = resolveActiveConversationId();
        mViewingRecord = null;
        mShowWelcome = false;
        mPromptInput.setText("");
        if (!activeConvId.isEmpty()) {
            AssistantService.continueConversation(this, activeConvId, text, mTaskMode);
        } else if (mTaskMode) {
            AssistantService.startTask(this, text);
        } else {
            AssistantService.startChat(this, text);
        }
    }

    private String resolveActiveConversationId() {
        if (mShowWelcome) return "";
        if (mViewingRecord != null) {
            return "open".equals(mViewingRecord.mode) ? "" : mViewingRecord.id;
        }
        AssistantService.StateSnapshot s = AssistantService.currentState();
        if (s.taskId.isEmpty() || "idle".equals(s.state) || "open".equals(s.mode)) {
            return "";
        }
        return s.taskId;
    }

    private void resetToWelcome() {
        AssistantService.StateSnapshot s = AssistantService.currentState();
        if ("running".equals(s.state) || s.hasSession) {
            toast("后台会话运行中，可点「结束」或「移到主屏接管」");
            return;
        }
        mViewingRecord = null;
        mShowWelcome = true;
        mRenderedTurnsSignature = "";
        renderCurrentView(s);
    }

    private void updateModeToggle() {
        mSegTask.setTextColor(mTaskMode ? cTextPrimary : cTextSecondary);
        mSegTask.setTypeface(mTaskMode ? FONT_MEDIUM : FONT_REGULAR);
        mSegTask.setBackground(mTaskMode ? roundRect(cSurface, Color.TRANSPARENT, dp(13)) : null);

        mSegChat.setTextColor(!mTaskMode ? cTextPrimary : cTextSecondary);
        mSegChat.setTypeface(!mTaskMode ? FONT_MEDIUM : FONT_REGULAR);
        mSegChat.setBackground(!mTaskMode ? roundRect(cSurface, Color.TRANSPARENT, dp(13)) : null);

        updateComposerHint(AssistantService.currentState());
    }

    private void updateComposerHint(AssistantService.StateSnapshot s) {
        if (mPromptInput == null) return;
        if (mShowWelcome) {
            mPromptInput.setHint(mTaskMode ? "输入任务，后台自动帮你办…" : "直接提问…");
            return;
        }
        boolean waitingResume = mViewingRecord == null && s != null
                && ("paused".equals(s.state) || "blocked".equals(s.state)
                        || "failed".equals(s.state))
                && s.hasSession;
        if (mTaskMode && waitingResume) {
            mPromptInput.setHint("输入补充指示，或发「继续干」继续执行…");
        } else if (mTaskMode) {
            mPromptInput.setHint("在当前对话继续下达指令…");
        } else {
            mPromptInput.setHint("在当前对话继续追问…");
        }
    }

    private void updateThemeButtons() {
        int cur = TaskStore.getThemeMode(this);
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == cur);
            mThemeButtons[i].setTextColor(sel ? cTextPrimary : cTextSecondary);
            mThemeButtons[i].setTypeface(sel ? FONT_MEDIUM : FONT_REGULAR);
            mThemeButtons[i].setBackground(sel ? roundRect(cSurface, Color.TRANSPARENT, dp(10)) : null);
        }
    }

    private void openDrawer() {
        refreshDrawerContent();
        mDrawerOpen = true;
        mDrawerScrim.setVisibility(View.VISIBLE);
        mDrawerPanel.setVisibility(View.VISIBLE);
        mDrawerPanel.setTranslationX(-dp(304));
        mDrawerScrim.animate().alpha(1f).setDuration(180).start();
        mDrawerPanel.animate().translationX(0f).setDuration(220)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    private void closeDrawer() {
        if (!mDrawerOpen) return;
        mDrawerOpen = false;
        mDrawerScrim.animate().alpha(0f).setDuration(160)
                .withEndAction(() -> mDrawerScrim.setVisibility(View.GONE)).start();
        mDrawerPanel.animate().translationX(-dp(304)).setDuration(180)
                .withEndAction(() -> mDrawerPanel.setVisibility(View.GONE)).start();
    }

    private void refreshDrawerContent() {
        boolean hist = (mDrawerTab == 0);
        mDrawerTabHistory.setTextColor(hist ? cTextPrimary : cTextSecondary);
        mDrawerTabHistory.setTypeface(hist ? FONT_MEDIUM : FONT_REGULAR);
        mDrawerUnderlineHistory.setBackgroundColor(hist ? cTextPrimary : Color.TRANSPARENT);

        mDrawerTabFav.setTextColor(!hist ? cTextPrimary : cTextSecondary);
        mDrawerTabFav.setTypeface(!hist ? FONT_MEDIUM : FONT_REGULAR);
        mDrawerUnderlineFav.setBackgroundColor(!hist ? cTextPrimary : Color.TRANSPARENT);

        String model = TaskStore.getModel(this);
        mDrawerSettingsSub.setText(model.isEmpty() ? "未配置模型" : model);

        mDrawerListContainer.removeAllViews();
        if (hist) {
            List<TaskStore.TaskRecord> records = TaskStore.loadHistory(this);
            if (records.isEmpty()) {
                mDrawerListContainer.addView(drawerEmptyView("暂无记录"));
                return;
            }
            for (int i = 0; i < records.size(); i++) {
                TaskStore.TaskRecord r = records.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(2), dp(12), dp(2), dp(12));

                TextView p = new TextView(this);
                p.setText(r.prompt);
                p.setTextColor(cTextPrimary);
                p.setTextSize(14);
                p.setMaxLines(2);
                p.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(p);

                LinearLayout foot = new LinearLayout(this);
                foot.setOrientation(LinearLayout.HORIZONTAL);
                foot.setGravity(Gravity.CENTER_VERTICAL);
                foot.setPadding(0, dp(5), 0, 0);

                TextView meta = new TextView(this);
                String modeTag = modeLabel(r.mode);
                String stepPart = r.steps > 0 ? (" · " + r.steps + " 步") : "";
                meta.setText(modeTag + " · " + stateLabel(r.state) + stepPart + " · "
                        + mDateFmt.format(new Date(r.createdAt)));
                meta.setTextColor(cTextMuted);
                meta.setTextSize(11.5f);
                foot.addView(meta, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView fill = new TextView(this);
                fill.setText("重跑");
                fill.setTextColor(cTextSecondary);
                fill.setTextSize(12);
                fill.setPadding(dp(8), dp(2), dp(8), dp(2));
                fill.setOnClickListener(v -> {
                    mPromptInput.setText(r.prompt);
                    mPromptInput.setSelection(r.prompt.length());
                    closeDrawer();
                });
                foot.addView(fill);

                TextView del = new TextView(this);
                del.setText("删除");
                del.setTextColor(cTextMuted);
                del.setTextSize(12);
                del.setPadding(dp(6), dp(2), 0, dp(2));
                del.setOnClickListener(v -> {
                    TaskStore.deleteHistory(this, r.id);
                    if (mViewingRecord != null && mViewingRecord.id.equals(r.id)) {
                        mViewingRecord = null;
                        mShowWelcome = true;
                        renderCurrentView(AssistantService.currentState());
                    }
                    refreshDrawerContent();
                });
                foot.addView(del);
                row.addView(foot);

                row.setOnClickListener(v -> {
                    mViewingRecord = r;
                    mShowWelcome = false;
                    mTaskMode = !"chat".equals(r.mode);
                    updateModeToggle();
                    closeDrawer();
                    renderCurrentView(AssistantService.currentState());
                });

                mDrawerListContainer.addView(row);
                if (i < records.size() - 1) mDrawerListContainer.addView(hairlineView());
            }
        } else {
            List<TaskStore.FavoriteRecord> favs = TaskStore.loadFavorites(this);
            if (favs.isEmpty()) {
                mDrawerListContainer.addView(drawerEmptyView("暂无收藏"));
                return;
            }
            for (int i = 0; i < favs.size(); i++) {
                TaskStore.FavoriteRecord f = favs.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(2), dp(12), dp(2), dp(12));

                TextView p = new TextView(this);
                p.setText(f.prompt);
                p.setTextColor(cTextPrimary);
                p.setTextSize(14);
                p.setMaxLines(2);
                p.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(p);

                LinearLayout foot = new LinearLayout(this);
                foot.setOrientation(LinearLayout.HORIZONTAL);
                foot.setGravity(Gravity.END);
                foot.setPadding(0, dp(5), 0, 0);

                TextView use = new TextView(this);
                use.setText("填入");
                use.setTextColor(cTextSecondary);
                use.setTextSize(12);
                use.setPadding(dp(8), dp(2), dp(8), dp(2));
                use.setOnClickListener(v -> {
                    mPromptInput.setText(f.prompt);
                    mPromptInput.setSelection(f.prompt.length());
                    closeDrawer();
                });
                foot.addView(use);

                TextView del = new TextView(this);
                del.setText("移除");
                del.setTextColor(cTextMuted);
                del.setTextSize(12);
                del.setPadding(dp(6), dp(2), 0, dp(2));
                del.setOnClickListener(v -> {
                    TaskStore.deleteFavorite(this, f.id);
                    refreshDrawerContent();
                });
                foot.addView(del);
                row.addView(foot);

                row.setOnClickListener(v -> {
                    mPromptInput.setText(f.prompt);
                    mPromptInput.setSelection(f.prompt.length());
                    closeDrawer();
                });
                mDrawerListContainer.addView(row);
                if (i < favs.size() - 1) mDrawerListContainer.addView(hairlineView());
            }
        }
    }

    private void openSettings() {
        updateThemeButtons();
        updateLangButtons();
        updateOrbLabelButtons();
        refreshSettingsFields();
        refreshDiagnostics();
        mSettingsOpen = true;
        mSettingsOverlay.setVisibility(View.VISIBLE);
        mSettingsOverlay.setAlpha(0f);
        mSettingsOverlay.animate().alpha(1f).setDuration(160).start();
    }

    private void updateOrbLabelButtons() {
        boolean hide = TaskStore.isOrbHideLabels(this);
        for (int i = 0; i < 2; i++) {
            if (mOrbLabelButtons[i] == null) continue;
            boolean sel = (i == (hide ? 1 : 0));
            mOrbLabelButtons[i].setTextColor(sel ? cTextPrimary : cTextSecondary);
            mOrbLabelButtons[i].setTypeface(sel ? FONT_MEDIUM : FONT_REGULAR);
            mOrbLabelButtons[i].setBackground(sel
                    ? roundRect(cSurface, Color.TRANSPARENT, dp(9)) : null);
        }
    }

    private void updateLangButtons() {
        String cur = TaskStore.getTranslateTargetLang(this);
        for (int i = 0; i < LANG_CODES.length; i++) {
            boolean sel = LANG_CODES[i].equals(cur);
            if (mLangButtons[i] == null) continue;
            mLangButtons[i].setTextColor(sel ? cTextPrimary : cTextSecondary);
            mLangButtons[i].setTypeface(sel ? FONT_MEDIUM : FONT_REGULAR);
            mLangButtons[i].setBackground(sel ? roundRect(cSurface, Color.TRANSPARENT, dp(9)) : null);
        }
    }

    private void openSystemSetting(String action) {
        try {
            startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored2) {
            }
        }
    }

    private void closeSettings() {
        if (!mSettingsOpen) return;
        mSettingsOpen = false;
        refreshHeaderModel();
        mSettingsOverlay.animate().alpha(0f).setDuration(140)
                .withEndAction(() -> mSettingsOverlay.setVisibility(View.GONE)).start();
    }

    private void refreshHeaderModel() {
        String model = TaskStore.getModel(this);
        if (mModelHeaderText != null) {
            mModelHeaderText.setText(model.isEmpty() ? "配置模型 ▾" : model + " ▾");
        }
    }

    private void refreshSettingsFields() {
        mEndpointInput.setText(TaskStore.getEndpoint(this));
        mModelInput.setText(TaskStore.getModel(this));
        mApiKeyInput.setHint(Credentials.hasKey(this)
                ? "已加密保存，留空不修改"
                : "输入 API 密钥");
    }

    private void refreshDiagnostics() {
        boolean avail = ComputerControlDriver.isAvailable(this);
        if (mWakeDiagText != null) {
            boolean visReady = UdonVoiceInteractionService.isServiceReady();
            String curAssist = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.VOICE_INTERACTION_SERVICE);
            boolean isDefaultAssist = visReady
                    || (curAssist != null && curAssist.contains("org.udon.assistant"));
            int powerLong = Settings.Global.getInt(
                    getContentResolver(), Settings.Global.POWER_BUTTON_LONG_PRESS, 5);
            boolean canCapture = checkSelfPermission("android.permission.READ_FRAME_BUFFER")
                    == PackageManager.PERMISSION_GRANTED;
            mWakeDiagText.setText(
                    "默认数字助手：" + (isDefaultAssist ? "已绑定紫霄助手" : "未设为默认（点击下方设置）")
                    + "\n长按电源键：" + (powerLong == 5 ? "唤起紫霄助手（电源+音量上为关机菜单）" : "当前非助手模式")
                    + "\n无感截屏权限：" + (canCapture ? "已授权（READ_FRAME_BUFFER）" : "未授权"));
        }
        if (mDiagText != null) {
            mDiagText.setText("协议版本：ComputerControl v"
                    + VirtualDeviceManager.COMPUTER_CONTROL_VERSION
                    + "\n底座状态：" + (avail ? "已就绪（系统平台签名直通）" : "不可用"));
        }
        if (mWelcomeCaption != null) {
            mWelcomeCaption.setText(avail
                    ? "长按电源键无感唤起 · 后台独立运行"
                    : "后台控制底座未就绪");
            mWelcomeCaption.setTextColor(avail ? cTextSecondary : cRed);
        }
    }

    private void runConnectionCheck() {
        cancelConnectionCheck();
        long gen = mCheckGen.incrementAndGet();
        ModelClient probe = new ModelClient();
        mProbeClient = probe;
        String endpoint = mEndpointInput.getText().toString().trim();
        String model = mModelInput.getText().toString().trim();
        String typedKey = mApiKeyInput.getText().toString().trim();

        mCheckStatusText.setText("正在检测连接与图文 JSON 输出…");
        mCheckStatusText.setTextColor(cAmber);

        mCheckExecutor.submit(() -> {
            String key = typedKey;
            if (key.isEmpty()) {
                try {
                    key = Credentials.load(this);
                } catch (Exception ignored) {
                }
            }
            String result = ModelClient.checkConnection(endpoint, model, key, probe);
            runOnUiThread(() -> {
                if (mCheckGen.get() != gen) return;
                boolean ok = result.startsWith("OK:");
                mCheckStatusText.setText(result.substring(result.indexOf(':') + 1));
                mCheckStatusText.setTextColor(ok ? cGreen : cRed);
            });
        });
    }

    private void cancelConnectionCheck() {
        mCheckGen.incrementAndGet();
        ModelClient probe = mProbeClient;
        if (probe != null) probe.cancel();
    }

    @Override
    public void onStateChanged(AssistantService.StateSnapshot s) {
        if (!s.taskId.isEmpty() && !s.taskId.equals(mLastObservedTaskId)) {
            mLastObservedTaskId = s.taskId;
            mViewingRecord = null;
            mShowWelcome = false;
        }
        if ("running".equals(s.state) || s.hasSession) {
            mViewingRecord = null;
            mShowWelcome = false;
        }
        renderCurrentView(s);
    }

    private void renderCurrentView(AssistantService.StateSnapshot s) {
        boolean showingLive = mViewingRecord == null && (!"idle".equals(s.state) || s.hasSession);
        boolean showStream = !mShowWelcome && (showingLive || mViewingRecord != null);

        mWelcomeView.setVisibility(showStream ? View.GONE : View.VISIBLE);
        mChatScroll.setVisibility(showStream ? View.VISIBLE : View.GONE);
        updateComposerHint(s);

        if (!showStream) {
            mMirrorView.detach();
            return;
        }

        if (mViewingRecord != null) {
            TaskStore.TaskRecord r = mViewingRecord;
            int lastUserIdx = -1;
            for (int i = r.turns.size() - 1; i >= 0; i--) {
                if ("user".equals(r.turns.get(i).role)) {
                    lastUserIdx = i;
                    break;
                }
            }
            if (lastUserIdx > 0) {
                renderEarlierTurns(r.id + ":hist", r.turns.subList(0, lastUserIdx));
                mUserPromptText.setText(r.turns.get(lastUserIdx).text);
            } else {
                renderEarlierTurns(r.id + ":hist", java.util.Collections.emptyList());
                mUserPromptText.setText(r.prompt);
            }
            mAssistStatusDot.setBackground(circle(stateColor(r.state)));
            mAssistStatusTitle.setText(stateLabel(r.state)
                    + (r.currentApp.isEmpty() ? "" : " · " + r.currentApp));
            mDisplayTag.setVisibility(View.GONE);
            mAssistActionSubtitle.setText(r.steps > 0
                    ? "共 " + r.steps + " 步 · " + mDateFmt.format(new Date(r.createdAt))
                    : mDateFmt.format(new Date(r.createdAt)));
            mAssistActionSubtitle.setVisibility(View.VISIBLE);

            mStepRailWrap.setVisibility(View.GONE);
            mResultBodyText.setVisibility(r.completed.isEmpty() ? View.GONE : View.VISIBLE);
            mResultBodyText.setText(MarkdownText.format(r.completed, cSurfaceAlt));
            mUnfinishedNotice.setVisibility(r.unfinished.isEmpty() ? View.GONE : View.VISIBLE);
            mUnfinishedNotice.setText(r.unfinished);

            mActionRow1.setVisibility(View.GONE);
            mChipHandoff.setVisibility(View.GONE);
            mChipDiscard.setVisibility(View.GONE);
            boolean canCopy = !r.completed.isEmpty() || !r.unfinished.isEmpty();
            mChipCopy.setVisibility(canCopy ? View.VISIBLE : View.GONE);
            mActionRow2.setVisibility(canCopy ? View.VISIBLE : View.GONE);

            mMirrorWrap.setVisibility(View.GONE);
            mMirrorView.detach();
            return;
        }

        boolean activeRunning = "running".equals(s.state);
        int lastUserIdx = -1;
        for (int i = s.turns.size() - 1; i >= 0; i--) {
            if ("user".equals(s.turns.get(i).role)) {
                lastUserIdx = i;
                break;
            }
        }
        if (lastUserIdx > 0) {
            renderEarlierTurns(s.taskId + ":live", s.turns.subList(0, lastUserIdx));
            mUserPromptText.setText(s.turns.get(lastUserIdx).text);
        } else {
            renderEarlierTurns(s.taskId + ":live", java.util.Collections.emptyList());
            String latestPrompt = lastUserIdx == 0 ? s.turns.get(0).text : s.prompt;
            mUserPromptText.setText(latestPrompt.isEmpty() ? "后台任务" : latestPrompt);
        }

        mAssistStatusDot.setBackground(circle(stateColor(s.state)));
        mAssistStatusTitle.setText(stateLabel(s.state)
                + (s.currentApp.isEmpty() ? "" : " · " + s.currentApp));

        if (s.displayId > 0 && s.hasSession) {
            mDisplayTag.setVisibility(View.VISIBLE);
            mDisplayTag.setText(s.handedOffToMain ? "主屏操作中" : "隐藏屏 #" + s.displayId);
        } else {
            mDisplayTag.setVisibility(View.GONE);
        }

        StringBuilder sub = new StringBuilder();
        if (!s.currentAction.isEmpty()) sub.append(s.currentAction);
        if (s.steps > 0) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(s.steps).append(" 步");
        }
        mAssistActionSubtitle.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);
        mAssistActionSubtitle.setText(sub.toString());

        if (s.stepLog.isEmpty()) {
            mStepRailWrap.setVisibility(View.GONE);
        } else {
            mStepRailWrap.setVisibility(View.VISIBLE);
            mStepRailLines.removeAllViews();
            int start = Math.max(0, s.stepLog.size() - 4);
            for (int i = start; i < s.stepLog.size(); i++) {
                TextView line = new TextView(this);
                line.setText(s.stepLog.get(i));
                line.setTextColor(i == s.stepLog.size() - 1 ? cTextPrimary : cTextSecondary);
                line.setTextSize(12.5f);
                line.setPadding(0, dp(2), 0, dp(2));
                mStepRailLines.addView(line);
            }
        }

        mResultBodyText.setVisibility(s.completedText.isEmpty() ? View.GONE : View.VISIBLE);
        mResultBodyText.setText(MarkdownText.format(s.completedText, cSurfaceAlt));
        mUnfinishedNotice.setVisibility(s.unfinishedText.isEmpty() ? View.GONE : View.VISIBLE);
        mUnfinishedNotice.setText(s.unfinishedText);

        boolean showPreview = s.hasSession && !s.handedOffToMain;
        boolean showPause = activeRunning && s.hasSession;
        boolean showResume = ("paused".equals(s.state) || "blocked".equals(s.state)
                || "failed".equals(s.state))
                && s.hasSession && "task".equals(s.mode);
        mChipPreview.setVisibility(showPreview ? View.VISIBLE : View.GONE);
        mChipPreview.setText(mPreviewExpanded ? "收起画面" : "实时画面");
        mChipPause.setVisibility(showPause ? View.VISIBLE : View.GONE);
        mChipResume.setVisibility(showResume ? View.VISIBLE : View.GONE);
        mChipResume.setText(s.handedOffToMain ? "拉回后台继续" : "继续执行");
        mActionRow1.setVisibility((showPreview || showPause || showResume) ? View.VISIBLE : View.GONE);

        boolean canCopy = !s.completedText.isEmpty() || !s.unfinishedText.isEmpty();
        mChipHandoff.setVisibility(s.hasSession && !s.handedOffToMain ? View.VISIBLE : View.GONE);
        mChipDiscard.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);
        mChipCopy.setVisibility(canCopy ? View.VISIBLE : View.GONE);
        mActionRow2.setVisibility((s.hasSession || canCopy) ? View.VISIBLE : View.GONE);

        ComputerControlSession session = AssistantService.activeSession();
        boolean shouldShowMirror = session != null && !s.handedOffToMain
                && (mPreviewExpanded || s.needsIntervention);
        mMirrorWrap.setVisibility(shouldShowMirror ? View.VISIBLE : View.GONE);
        if (shouldShowMirror) {
            boolean interactive = s.needsIntervention
                    || "paused".equals(s.state) || "blocked".equals(s.state);
            mMirrorCaption.setText(interactive
                    ? "原地介入 · 可直接点击或输入，完成后点「继续执行」或直接发消息继续"
                    : "后台隐藏屏预览（只读）");
            mMirrorCaption.setTextColor(interactive ? cAccent : cTextSecondary);
            mMirrorWrap.setBackground(roundRect(cSurface, interactive ? cAccent : cHairline, dp(18)));
            mMirrorView.attachSession(session, interactive);
        } else {
            mMirrorView.detach();
        }

        mChatScroll.post(() -> mChatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void renderEarlierTurns(String scopeKey, List<TaskStore.Turn> turns) {
        if (turns == null || turns.isEmpty()) {
            mRenderedTurnsSignature = "";
            mHistoryTurnsContainer.removeAllViews();
            mHistoryTurnsContainer.setVisibility(View.GONE);
            return;
        }
        StringBuilder sig = new StringBuilder(scopeKey).append('|').append(turns.size());
        for (TaskStore.Turn t : turns) {
            sig.append('|').append(t.role).append(':').append(t.timestamp)
                    .append(':').append(t.text.length());
        }
        String newSig = sig.toString();
        if (newSig.equals(mRenderedTurnsSignature)) {
            mHistoryTurnsContainer.setVisibility(View.VISIBLE);
            return;
        }
        mRenderedTurnsSignature = newSig;
        mHistoryTurnsContainer.removeAllViews();
        mHistoryTurnsContainer.setVisibility(View.VISIBLE);

        for (TaskStore.Turn turn : turns) {
            if ("user".equals(turn.role)) {
                LinearLayout userWrap = new LinearLayout(this);
                userWrap.setOrientation(LinearLayout.HORIZONTAL);
                userWrap.setGravity(Gravity.END);
                LinearLayout.LayoutParams uwLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                uwLp.bottomMargin = dp(16);

                TextView bubble = new TextView(this);
                bubble.setText(turn.text);
                bubble.setTextColor(cTextPrimary);
                bubble.setTextSize(15);
                bubble.setLineSpacing(dp(3), 1.2f);
                bubble.setBackground(roundRect(cSurfaceAlt, Color.TRANSPARENT, dp(20)));
                bubble.setPadding(dp(16), dp(11), dp(16), dp(11));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                bLp.leftMargin = dp(52);
                userWrap.addView(bubble, bLp);
                mHistoryTurnsContainer.addView(userWrap, uwLp);
            } else {
                LinearLayout block = new LinearLayout(this);
                block.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams blLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blLp.bottomMargin = dp(20);

                LinearLayout hdr = new LinearLayout(this);
                hdr.setOrientation(LinearLayout.HORIZONTAL);
                hdr.setGravity(Gravity.CENTER_VERTICAL);

                View av = chibiAvatar(dp(24), false, R.drawable.udon_chibi_mini);
                LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(24), dp(24));
                avLp.rightMargin = dp(8);
                hdr.addView(av, avLp);

                View dot = new View(this);
                dot.setBackground(circle(stateColor(turn.status)));
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(6), dp(6));
                dLp.rightMargin = dp(6);
                hdr.addView(dot, dLp);

                TextView st = new TextView(this);
                String statusStr = turn.status.isEmpty() ? "已回复" : stateLabel(turn.status);
                if (!turn.app.isEmpty()) statusStr += " · " + turn.app;
                if (turn.steps > 0) statusStr += " · " + turn.steps + " 步";
                st.setText(statusStr);
                st.setTextColor(cTextSecondary);
                st.setTextSize(12.5f);
                st.setTypeface(FONT_MEDIUM);
                hdr.addView(st);
                block.addView(hdr);

                if (!turn.text.isEmpty()) {
                    TextView body = new TextView(this);
                    body.setText(MarkdownText.format(turn.text, cSurfaceAlt));
                    body.setTextColor(cTextPrimary);
                    body.setTextSize(14.5f);
                    body.setLineSpacing(dp(3), 1.28f);
                    body.setTextIsSelectable(true);
                    body.setPadding(dp(32), dp(6), 0, 0);
                    block.addView(body);
                }
                mHistoryTurnsContainer.addView(block, blLp);
            }
        }
    }

    private void copyCurrentResult() {
        StringBuilder sb = new StringBuilder();
        if (mResultBodyText.getVisibility() == View.VISIBLE) sb.append(mResultBodyText.getText());
        if (mUnfinishedNotice.getVisibility() == View.VISIBLE) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(mUnfinishedNotice.getText());
        }
        if (sb.length() > 0) {
            getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("UdonAssistant", sb.toString()));
            toast("已复制");
        }
    }

    private static String modeLabel(String mode) {
        switch (mode == null ? "" : mode) {
            case "translate": return "截屏翻译";
            case "vision": return "截图识图";
            case "summary": return "屏幕总结";
            case "chat": return "对话";
            case "open": return "试开应用";
            default: return "后台代办";
        }
    }

    private static String stateLabel(String state) {
        switch (state) {
            case "running": return "执行中";
            case "paused": return "已暂停";
            case "blocked": return "等待本人介入";
            case "completed": return "已完成";
            case "handed_off": return "已移至主屏";
            case "discarded": return "已结束";
            case "failed": return "执行停止";
            default: return "就绪";
        }
    }

    private int stateColor(String state) {
        switch (state) {
            case "running": return cAccent;
            case "completed":
            case "handed_off": return cGreen;
            case "paused":
            case "blocked": return cAmber;
            case "failed": return cRed;
            default: return cTextSecondary;
        }
    }

    // ---- Clean Swiss-Minimalist UI primitives ----

    /** Clean circular chibi character avatar with whisper-thin neutral frame (no neon glow). */
    private View chibiAvatar(int sizePx, boolean elevated, int drawableRes) {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(roundRect(cSurface, cHairline, sizePx / 2));
        int pad = elevated ? dp(3) : dp(1);
        frame.setPadding(pad, pad, pad, pad);
        if (elevated) {
            frame.setElevation(mIsDark ? dp(4) : dp(8));
        }

        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setClipToOutline(true);
        iv.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        frame.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return frame;
    }

    private ImageView iconButton(int resId, int tint, String desc) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setContentDescription(desc);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setDefaultFocusHighlightEnabled(false);
        iv.setPadding(dp(9), dp(9), dp(9), dp(9));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        return iv;
    }

    private TextView actionChip(String label, boolean primary) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(13);
        tv.setTextColor(primary ? cSendFg : cTextPrimary);
        tv.setTypeface(primary ? FONT_MEDIUM : FONT_REGULAR);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setBackground(roundRect(primary ? cSendBg : cSurfaceAlt, Color.TRANSPARENT, dp(12)));
        return tv;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(cTextSecondary);
        tv.setTextSize(12.5f);
        tv.setTypeface(FONT_MEDIUM);
        tv.setPadding(dp(4), dp(12), dp(4), dp(8));
        return tv;
    }

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(cTextSecondary);
        tv.setTextSize(12);
        tv.setPadding(dp(2), dp(8), dp(2), dp(4));
        return tv;
    }

    private LinearLayout groupCard() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(roundRect(cSurface, cHairline, dp(16)));
        l.setPadding(dp(16), dp(14), dp(16), dp(16));
        return l;
    }

    private EditText settingField(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(cTextMuted);
        et.setTextColor(cTextPrimary);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setBackground(roundRect(cBg, cHairline, dp(12)));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private Button solidButton(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextColor(primary ? cSendFg : cTextPrimary);
        b.setTextSize(14);
        b.setTypeface(primary ? FONT_MEDIUM : FONT_REGULAR);
        b.setBackground(roundRect(primary ? cSendBg : cSurfaceAlt, Color.TRANSPARENT, dp(12)));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private TextView drawerEmptyView(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(cTextMuted);
        tv.setTextSize(13);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(48), 0, 0);
        return tv;
    }

    private View hairlineView() {
        View v = new View(this);
        v.setBackgroundColor(cHairline);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        return v;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        return lp;
    }

    private LinearLayout.LayoutParams fieldLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        return lp;
    }

    private LinearLayout.LayoutParams weightedLp(float weight, int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.leftMargin = left;
        lp.rightMargin = right;
        return lp;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (stroke != Color.TRANSPARENT) {
            d.setStroke(Math.max(1, dp(1) / 2), stroke);
        }
        return d;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
