package org.udon.assistant;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.companion.virtual.VirtualDeviceManager;
import android.companion.virtual.computercontrol.ComputerControlSession;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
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
 * Unified Violet-Moonlit conversational AI assistant UI (org.udon.assistant).
 * Pure native Android UI styled after UDON_VISUAL_STYLE.md:
 * - Full-bleed Violet Moonlit crescent & aurora silk ambient canvas
 * - Luminous double-ring character hero & conversational bubble stream
 * - Floating bottom glass capsule composer with mode toggle (后台办事 / 直接对话)
 * - Embedded live ComputerControl InteractiveMirror & zero-restart main-display handoff
 * - Slide-in frosted glass drawer (history, favorites, settings)
 */
public final class MainActivity extends Activity implements AssistantService.StateListener {
    // Violet Moonlit Design Tokens (UDON_VISUAL_STYLE.md)
    private static final int BG_NIGHT_0 = Color.parseColor("#060914");
    private static final int BG_NIGHT_1 = Color.parseColor("#0E1326");
    private static final int GLASS_FILL = Color.parseColor("#CC14172C");
    private static final int GLASS_FILL_STRONG = Color.parseColor("#E813162B");
    private static final int GLASS_PILL = Color.parseColor("#B8181B36");
    private static final int GLASS_STROKE = Color.parseColor("#33CDC6FF");
    private static final int GLASS_STROKE_ACTIVE = Color.parseColor("#999E7BFF");
    private static final int DRAWER_BG = Color.parseColor("#F50B0E1E");
    private static final int ACCENT_VIOLET = Color.parseColor("#9E7BFF");
    private static final int ACCENT_DEEP = Color.parseColor("#6B4EFF");
    private static final int ACCENT_CYAN = Color.parseColor("#5CE1FF");
    private static final int ACCENT_MOON = Color.parseColor("#EEF4FF");
    private static final int TEXT_PRIMARY = Color.parseColor("#F4F6FF");
    private static final int TEXT_SECONDARY = Color.parseColor("#9FAAC6");
    private static final int TEXT_MUTED = Color.parseColor("#6E7896");
    private static final int GREEN = Color.parseColor("#4ADE80");
    private static final int AMBER = Color.parseColor("#FBBF24");
    private static final int RED = Color.parseColor("#F87171");

    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
    private final ExecutorService mCheckExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong mCheckGen = new AtomicLong();
    private volatile ModelClient mProbeClient;

    private boolean mTaskMode = true; // true = 后台办事, false = 直接对话
    private boolean mPreviewExpanded = false;
    private boolean mShowWelcome = true;
    private boolean mDrawerOpen = false;
    private int mDrawerTab = 0; // 0 = 历史, 1 = 收藏
    private boolean mSettingsOpen = false;
    private TaskStore.TaskRecord mViewingRecord = null;
    private String mLastObservedTaskId = "";

    // Root layers
    private View mDimOverlay;
    private LinearLayout mMainColumn;
    private LinearLayout mTopBar;
    private View mStatusDot;
    private TextView mModelPillText;
    private LinearLayout mWelcomeView;
    private AvatarRingView mHeroAvatar;
    private TextView mHeroStatusText;
    private View mHeroStatusDot;

    // Conversation stream
    private ScrollView mChatScroll;
    private LinearLayout mUserBubbleWrap;
    private TextView mUserModeTag;
    private TextView mUserPromptText;
    private LinearLayout mAssistantCard;
    private AvatarRingView mMiniAvatar;
    private View mAssistStatusDot;
    private TextView mAssistStatusTitle;
    private TextView mDisplayBadge;
    private TextView mAssistActionSubtitle;
    private LinearLayout mStepTimelineBox;
    private TextView mResultBodyText;
    private TextView mUnfinishedBanner;
    private LinearLayout mActionChipsRow1;
    private LinearLayout mActionChipsRow2;
    private TextView mChipPreview;
    private TextView mChipPause;
    private TextView mChipResume;
    private TextView mChipHandoff;
    private TextView mChipDiscard;
    private TextView mChipCopy;
    private LinearLayout mMirrorCard;
    private TextView mMirrorHint;
    private SessionMirrorView mMirrorView;

    // Floating bottom composer
    private LinearLayout mComposerDock;
    private TextView mModeTaskPill;
    private TextView mModeChatPill;
    private TextView mDraftFavPill;
    private EditText mPromptInput;
    private ImageView mSendButton;

    // Slide-in glass drawer
    private View mDrawerScrim;
    private LinearLayout mDrawerPanel;
    private TextView mDrawerTabHistory;
    private TextView mDrawerTabFav;
    private LinearLayout mDrawerListContainer;
    private TextView mDrawerSettingsSub;

    // Settings overlay
    private LinearLayout mSettingsOverlay;
    private EditText mEndpointInput;
    private EditText mModelInput;
    private EditText mApiKeyInput;
    private TextView mCheckStatusText;
    private TextView mDiagText;

    private int mInsetTop = 0;
    private int mInsetBottom = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG_NIGHT_0);

        // Layer 1: Bespoke Violet-Moonlit crescent & aurora silk ambient backdrop
        ImageView backdrop = new ImageView(this);
        backdrop.setImageResource(R.drawable.bg_violet_moonlit);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(backdrop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2: Dynamic dark readability veil (subtle on welcome hero, deeper during chat)
        mDimOverlay = new View(this);
        mDimOverlay.setBackgroundColor(Color.parseColor("#060914"));
        mDimOverlay.setAlpha(0.10f);
        root.addView(mDimOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 3: Main conversational column
        mMainColumn = new LinearLayout(this);
        mMainColumn.setOrientation(LinearLayout.VERTICAL);
        mMainColumn.addView(buildTopBar());
        mMainColumn.addView(buildMainStage(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mMainColumn.addView(buildComposerDock());
        root.addView(mMainColumn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4: Slide-in glass drawer & scrim
        mDrawerScrim = new View(this);
        mDrawerScrim.setBackgroundColor(Color.parseColor("#9904060E"));
        mDrawerScrim.setVisibility(View.GONE);
        mDrawerScrim.setAlpha(0f);
        mDrawerScrim.setOnClickListener(v -> closeDrawer());
        root.addView(mDrawerScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mDrawerPanel = buildDrawerPanel();
        mDrawerPanel.setVisibility(View.GONE);
        root.addView(mDrawerPanel, new FrameLayout.LayoutParams(
                dp(304), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));

        // Layer 5: Full-screen Settings overlay
        mSettingsOverlay = buildSettingsOverlay();
        mSettingsOverlay.setVisibility(View.GONE);
        root.addView(mSettingsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Handle edge-to-edge status bar, gesture bar, and IME insets gracefully
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            mInsetTop = sys.top;
            mInsetBottom = Math.max(sys.bottom, ime.bottom);
            applyInsets();
            return insets;
        });

        setContentView(root);
        updateModePills();
        refreshHeaderModelPill();
    }

    private void applyInsets() {
        if (mTopBar != null) {
            mTopBar.setPadding(dp(16), mInsetTop + dp(10), dp(16), dp(8));
        }
        if (mComposerDock != null) {
            mComposerDock.setPadding(dp(16), dp(6), dp(16), mInsetBottom + dp(12));
        }
        if (mDrawerPanel != null) {
            mDrawerPanel.setPadding(dp(16), mInsetTop + dp(16), dp(16), mInsetBottom + dp(16));
        }
        if (mSettingsOverlay != null) {
            mSettingsOverlay.setPadding(0, mInsetTop, 0, mInsetBottom);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        AssistantService.setListener(this);
        refreshHeaderModelPill();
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
        mTopBar.setPadding(dp(16), dp(12), dp(16), dp(8));

        ImageView menuBtn = iconButton(R.drawable.ic_menu, "菜单");
        menuBtn.setOnClickListener(v -> openDrawer());
        mTopBar.addView(menuBtn);

        FrameLayout centerWrap = new FrameLayout(this);
        LinearLayout modelPill = new LinearLayout(this);
        modelPill.setOrientation(LinearLayout.HORIZONTAL);
        modelPill.setGravity(Gravity.CENTER_VERTICAL);
        modelPill.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(20)));
        modelPill.setPadding(dp(14), dp(8), dp(14), dp(8));
        modelPill.setOnClickListener(v -> openSettings());

        mStatusDot = new View(this);
        mStatusDot.setBackground(circle(ACCENT_CYAN));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.rightMargin = dp(8);
        modelPill.addView(mStatusDot, dotLp);

        mModelPillText = new TextView(this);
        mModelPillText.setTextColor(ACCENT_MOON);
        mModelPillText.setTextSize(13.5f);
        mModelPillText.setSingleLine(true);
        mModelPillText.setEllipsize(TextUtils.TruncateAt.END);
        mModelPillText.setMaxWidth(dp(200));
        modelPill.addView(mModelPillText);

        centerWrap.addView(modelPill, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        mTopBar.addView(centerWrap, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView newChatBtn = iconButton(R.drawable.ic_new_chat, "新对话");
        newChatBtn.setOnClickListener(v -> resetToWelcome());
        mTopBar.addView(newChatBtn);
        return mTopBar;
    }

    private View buildMainStage() {
        FrameLayout stage = new FrameLayout(this);

        // 1. Serene Violet-Moonlit Welcome Hero
        mWelcomeView = new LinearLayout(this);
        mWelcomeView.setOrientation(LinearLayout.VERTICAL);
        mWelcomeView.setGravity(Gravity.CENTER);
        mWelcomeView.setPadding(dp(28), dp(24), dp(28), dp(48));

        mHeroAvatar = new AvatarRingView(this, true);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(116), dp(116));
        avLp.bottomMargin = dp(18);
        mWelcomeView.addView(mHeroAvatar, avLp);

        TextView greeting = new TextView(this);
        greeting.setText("你好，我是紫霄");
        greeting.setTextColor(ACCENT_MOON);
        greeting.setTextSize(26);
        greeting.setLetterSpacing(0.03f);
        greeting.setTypeface(Typeface.DEFAULT_BOLD);
        greeting.setGravity(Gravity.CENTER);
        mWelcomeView.addView(greeting);

        TextView subtitlePill = new TextView(this);
        subtitlePill.setText("后台隐身执行 · Android 17 系统级 AI 助手");
        subtitlePill.setTextColor(Color.parseColor("#C7C2E8"));
        subtitlePill.setTextSize(12.5f);
        subtitlePill.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(16)));
        subtitlePill.setPadding(dp(16), dp(7), dp(16), dp(7));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(14);
        mWelcomeView.addView(subtitlePill, subLp);

        LinearLayout readyRow = new LinearLayout(this);
        readyRow.setOrientation(LinearLayout.HORIZONTAL);
        readyRow.setGravity(Gravity.CENTER_VERTICAL);
        mHeroStatusDot = new View(this);
        mHeroStatusDot.setBackground(circle(ACCENT_CYAN));
        LinearLayout.LayoutParams hdLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        hdLp.rightMargin = dp(7);
        readyRow.addView(mHeroStatusDot, hdLp);

        mHeroStatusText = new TextView(this);
        mHeroStatusText.setText("ComputerControl 底座已就绪");
        mHeroStatusText.setTextColor(Color.parseColor("#8FE8FF"));
        mHeroStatusText.setTextSize(12.5f);
        readyRow.addView(mHeroStatusText);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrLp.topMargin = dp(12);
        mWelcomeView.addView(readyRow, rrLp);

        stage.addView(mWelcomeView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. Conversational Execution Stream
        mChatScroll = new ScrollView(this);
        mChatScroll.setVisibility(View.GONE);
        mChatScroll.setClipToPadding(false);
        mChatScroll.setVerticalScrollBarEnabled(false);

        LinearLayout stream = new LinearLayout(this);
        stream.setOrientation(LinearLayout.VERTICAL);
        stream.setPadding(dp(16), dp(8), dp(16), dp(20));

        // User message bubble (right-aligned gradient violet glass)
        mUserBubbleWrap = new LinearLayout(this);
        mUserBubbleWrap.setOrientation(LinearLayout.VERTICAL);
        mUserBubbleWrap.setGravity(Gravity.END);
        LinearLayout.LayoutParams uwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uwLp.bottomMargin = dp(14);

        LinearLayout userBubble = new LinearLayout(this);
        userBubble.setOrientation(LinearLayout.VERTICAL);
        userBubble.setBackground(gradientRoundRect(
                Color.parseColor("#4D369E"), Color.parseColor("#2A1D5E"),
                Color.parseColor("#66B9A6FF"), dp(20)));
        userBubble.setPadding(dp(16), dp(12), dp(16), dp(12));

        mUserModeTag = new TextView(this);
        mUserModeTag.setTextColor(Color.parseColor("#C7B8FF"));
        mUserModeTag.setTextSize(11);
        mUserModeTag.setTypeface(Typeface.DEFAULT_BOLD);
        userBubble.addView(mUserModeTag);

        mUserPromptText = new TextView(this);
        mUserPromptText.setTextColor(TEXT_PRIMARY);
        mUserPromptText.setTextSize(15);
        mUserPromptText.setLineSpacing(dp(2), 1.15f);
        mUserPromptText.setPadding(0, dp(3), 0, 0);
        userBubble.addView(mUserPromptText);

        LinearLayout.LayoutParams ubLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ubLp.leftMargin = dp(44);
        mUserBubbleWrap.addView(userBubble, ubLp);
        stream.addView(mUserBubbleWrap, uwLp);

        // Assistant response + live execution card (left-aligned with mini avatar)
        LinearLayout assistRow = new LinearLayout(this);
        assistRow.setOrientation(LinearLayout.HORIZONTAL);
        assistRow.setGravity(Gravity.TOP);

        mMiniAvatar = new AvatarRingView(this, false);
        LinearLayout.LayoutParams maLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        maLp.rightMargin = dp(10);
        maLp.topMargin = dp(2);
        assistRow.addView(mMiniAvatar, maLp);

        mAssistantCard = new LinearLayout(this);
        mAssistantCard.setOrientation(LinearLayout.VERTICAL);
        mAssistantCard.setBackground(roundRect(GLASS_FILL, GLASS_STROKE, dp(20)));
        mAssistantCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        // Status header row
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        mAssistStatusDot = new View(this);
        mAssistStatusDot.setBackground(circle(ACCENT_VIOLET));
        LinearLayout.LayoutParams adLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        adLp.rightMargin = dp(8);
        statusRow.addView(mAssistStatusDot, adLp);

        mAssistStatusTitle = new TextView(this);
        mAssistStatusTitle.setTextColor(ACCENT_MOON);
        mAssistStatusTitle.setTextSize(14.5f);
        mAssistStatusTitle.setTypeface(Typeface.DEFAULT_BOLD);
        statusRow.addView(mAssistStatusTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mDisplayBadge = new TextView(this);
        mDisplayBadge.setTextColor(ACCENT_CYAN);
        mDisplayBadge.setTextSize(11);
        mDisplayBadge.setBackground(roundRect(Color.parseColor("#245CE1FF"),
                Color.parseColor("#555CE1FF"), dp(10)));
        mDisplayBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        mDisplayBadge.setVisibility(View.GONE);
        statusRow.addView(mDisplayBadge);
        mAssistantCard.addView(statusRow);

        mAssistActionSubtitle = new TextView(this);
        mAssistActionSubtitle.setTextColor(TEXT_SECONDARY);
        mAssistActionSubtitle.setTextSize(12.5f);
        mAssistActionSubtitle.setPadding(0, dp(5), 0, 0);
        mAssistantCard.addView(mAssistActionSubtitle);

        // Result text body
        mResultBodyText = new TextView(this);
        mResultBodyText.setTextColor(TEXT_PRIMARY);
        mResultBodyText.setTextSize(15);
        mResultBodyText.setLineSpacing(dp(3), 1.25f);
        mResultBodyText.setTextIsSelectable(true);
        mResultBodyText.setPadding(0, dp(10), 0, 0);
        mResultBodyText.setVisibility(View.GONE);
        mAssistantCard.addView(mResultBodyText);

        // Unfinished / intervention callout banner
        mUnfinishedBanner = new TextView(this);
        mUnfinishedBanner.setTextColor(AMBER);
        mUnfinishedBanner.setTextSize(13);
        mUnfinishedBanner.setLineSpacing(dp(2), 1.15f);
        mUnfinishedBanner.setBackground(roundRect(Color.parseColor("#22FBBF24"),
                Color.parseColor("#55FBBF24"), dp(12)));
        mUnfinishedBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        mUnfinishedBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams ubBannerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ubBannerLp.topMargin = dp(10);
        mAssistantCard.addView(mUnfinishedBanner, ubBannerLp);

        // Step timeline box
        mStepTimelineBox = new LinearLayout(this);
        mStepTimelineBox.setOrientation(LinearLayout.VERTICAL);
        mStepTimelineBox.setBackground(roundRect(Color.parseColor("#880A0D1C"),
                Color.parseColor("#22CDC6FF"), dp(12)));
        mStepTimelineBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        mStepTimelineBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams tlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlLp.topMargin = dp(10);
        mAssistantCard.addView(mStepTimelineBox, tlLp);

        // Action chips row 1 (live session controls)
        mActionChipsRow1 = new LinearLayout(this);
        mActionChipsRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r1Lp.topMargin = dp(12);
        mChipPreview = glassChip("实时画面", false);
        mChipPreview.setOnClickListener(v -> {
            mPreviewExpanded = !mPreviewExpanded;
            onStateChanged(AssistantService.currentState());
        });
        mChipPause = glassChip("暂停介入", false);
        mChipPause.setOnClickListener(v -> {
            mPreviewExpanded = true;
            AssistantService.sendCommand(this, "pause");
        });
        mChipResume = glassChip("继续执行", true);
        mChipResume.setOnClickListener(v -> AssistantService.sendCommand(this, "resume"));
        mActionChipsRow1.addView(mChipPreview, weightedLp(1f, 0, dp(6)));
        mActionChipsRow1.addView(mChipPause, weightedLp(1f, 0, dp(6)));
        mActionChipsRow1.addView(mChipResume, weightedLp(1f, 0, 0));
        mAssistantCard.addView(mActionChipsRow1, r1Lp);

        // Action chips row 2 (handoff, discard, copy)
        mActionChipsRow2 = new LinearLayout(this);
        mActionChipsRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(8);
        mChipHandoff = cyanChip("移到主屏接管");
        mChipHandoff.setOnClickListener(v -> AssistantService.sendCommand(this, "handoff"));
        mChipDiscard = glassChip("丢弃结束", false);
        mChipDiscard.setOnClickListener(v -> AssistantService.sendCommand(this, "discard"));
        mChipCopy = glassChip("复制结果", false);
        mChipCopy.setOnClickListener(v -> copyCurrentResult());
        mActionChipsRow2.addView(mChipHandoff, weightedLp(1.25f, 0, dp(6)));
        mActionChipsRow2.addView(mChipDiscard, weightedLp(0.95f, 0, dp(6)));
        mActionChipsRow2.addView(mChipCopy, weightedLp(0.9f, 0, 0));
        mAssistantCard.addView(mActionChipsRow2, r2Lp);

        assistRow.addView(mAssistantCard, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stream.addView(assistRow);

        // Live InteractiveMirror Card (inside stream, below response card)
        mMirrorCard = new LinearLayout(this);
        mMirrorCard.setOrientation(LinearLayout.VERTICAL);
        mMirrorCard.setBackground(roundRect(GLASS_FILL_STRONG, GLASS_STROKE_ACTIVE, dp(20)));
        mMirrorCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        mMirrorCard.setVisibility(View.GONE);

        mMirrorHint = new TextView(this);
        mMirrorHint.setTextColor(ACCENT_CYAN);
        mMirrorHint.setTextSize(12.5f);
        mMirrorHint.setPadding(dp(4), 0, dp(4), dp(8));
        mMirrorCard.addView(mMirrorHint);

        mMirrorView = new SessionMirrorView(this);
        mMirrorCard.addView(mMirrorView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mcLp.topMargin = dp(12);
        stream.addView(mMirrorCard, mcLp);

        mChatScroll.addView(stream);
        stage.addView(mChatScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return stage;
    }

    private View buildComposerDock() {
        mComposerDock = new LinearLayout(this);
        mComposerDock.setOrientation(LinearLayout.VERTICAL);
        mComposerDock.setPadding(dp(16), dp(6), dp(16), dp(14));

        // Compact floating mode selector row above the glass capsule
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrLp.bottomMargin = dp(8);

        mModeTaskPill = new TextView(this);
        mModeTaskPill.setText("✦ 后台办事");
        mModeTaskPill.setTextSize(12.5f);
        mModeTaskPill.setPadding(dp(13), dp(6), dp(13), dp(6));
        mModeTaskPill.setOnClickListener(v -> {
            mTaskMode = true;
            updateModePills();
        });
        LinearLayout.LayoutParams mtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtLp.rightMargin = dp(8);
        modeRow.addView(mModeTaskPill, mtLp);

        mModeChatPill = new TextView(this);
        mModeChatPill.setText("直接对话");
        mModeChatPill.setTextSize(12.5f);
        mModeChatPill.setPadding(dp(13), dp(6), dp(13), dp(6));
        mModeChatPill.setOnClickListener(v -> {
            mTaskMode = false;
            updateModePills();
        });
        modeRow.addView(mModeChatPill);

        View spacer = new View(this);
        modeRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        mDraftFavPill = new TextView(this);
        mDraftFavPill.setText("☆ 收藏");
        mDraftFavPill.setTextColor(TEXT_SECONDARY);
        mDraftFavPill.setTextSize(12);
        mDraftFavPill.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(14)));
        mDraftFavPill.setPadding(dp(11), dp(6), dp(11), dp(6));
        mDraftFavPill.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (text.isEmpty()) {
                toast("请先输入任务内容");
                return;
            }
            boolean added = TaskStore.saveFavorite(this, text);
            toast(added ? "已加入收藏" : "已在收藏中");
        });
        modeRow.addView(mDraftFavPill);
        mComposerDock.addView(modeRow, mrLp);

        // Floating glass capsule input bar
        LinearLayout capsule = new LinearLayout(this);
        capsule.setOrientation(LinearLayout.HORIZONTAL);
        capsule.setGravity(Gravity.BOTTOM);
        capsule.setBackground(roundRect(GLASS_FILL_STRONG,
                Color.parseColor("#44CDC6FF"), dp(28)));
        capsule.setPadding(dp(16), dp(8), dp(8), dp(8));
        capsule.setElevation(dp(8));

        mPromptInput = new EditText(this);
        mPromptInput.setHint("交给紫霄后台代办，或直接提问…");
        mPromptInput.setHintTextColor(TEXT_MUTED);
        mPromptInput.setTextColor(TEXT_PRIMARY);
        mPromptInput.setTextSize(15);
        mPromptInput.setBackground(null);
        mPromptInput.setMinLines(1);
        mPromptInput.setMaxLines(5);
        mPromptInput.setPadding(0, dp(8), dp(10), dp(8));
        capsule.addView(mPromptInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mSendButton = new ImageView(this);
        mSendButton.setImageResource(R.drawable.ic_send);
        mSendButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mSendButton.setContentDescription("发送");
        mSendButton.setBackground(gradientCircle(ACCENT_VIOLET, ACCENT_DEEP));
        mSendButton.setPadding(dp(10), dp(10), dp(10), dp(10));
        mSendButton.setElevation(dp(4));
        mSendButton.setOnClickListener(v -> submitPrompt());
        capsule.addView(mSendButton, new LinearLayout.LayoutParams(dp(42), dp(42)));

        mComposerDock.addView(capsule);
        return mComposerDock;
    }

    private LinearLayout buildDrawerPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(drawerBackground());
        panel.setClickable(true);
        panel.setPadding(dp(16), dp(24), dp(16), dp(16));

        // Brand header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        AvatarRingView av = new AvatarRingView(this, false);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        avLp.rightMargin = dp(12);
        header.addView(av, avLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText("紫霄助手");
        name.setTextColor(ACCENT_MOON);
        name.setTextSize(17);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(name);
        TextView sub = new TextView(this);
        sub.setText("紫霄月华 · Android 17");
        sub.setTextColor(TEXT_SECONDARY);
        sub.setTextSize(11.5f);
        titles.addView(sub);
        header.addView(titles);
        panel.addView(header);

        // New session pill button
        TextView newBtn = new TextView(this);
        newBtn.setText("+  新建任务 / 对话");
        newBtn.setTextColor(ACCENT_MOON);
        newBtn.setTextSize(13.5f);
        newBtn.setTypeface(Typeface.DEFAULT_BOLD);
        newBtn.setGravity(Gravity.CENTER);
        newBtn.setBackground(gradientRoundRect(
                Color.parseColor("#449E7BFF"), Color.parseColor("#335CE1FF"),
                GLASS_STROKE_ACTIVE, dp(16)));
        newBtn.setPadding(dp(14), dp(11), dp(14), dp(11));
        newBtn.setOnClickListener(v -> {
            closeDrawer();
            resetToWelcome();
        });
        LinearLayout.LayoutParams nbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nbLp.topMargin = dp(16);
        nbLp.bottomMargin = dp(14);
        panel.addView(newBtn, nbLp);

        // Drawer segmented switch: 历史记录 / 我的收藏
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(roundRect(Color.parseColor("#AA080B18"), GLASS_STROKE, dp(14)));
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));

        mDrawerTabHistory = new TextView(this);
        mDrawerTabHistory.setText("历史记录");
        mDrawerTabHistory.setGravity(Gravity.CENTER);
        mDrawerTabHistory.setTextSize(13);
        mDrawerTabHistory.setPadding(0, dp(8), 0, dp(8));
        mDrawerTabHistory.setOnClickListener(v -> {
            mDrawerTab = 0;
            refreshDrawerContent();
        });

        mDrawerTabFav = new TextView(this);
        mDrawerTabFav.setText("我的收藏");
        mDrawerTabFav.setGravity(Gravity.CENTER);
        mDrawerTabFav.setTextSize(13);
        mDrawerTabFav.setPadding(0, dp(8), 0, dp(8));
        mDrawerTabFav.setOnClickListener(v -> {
            mDrawerTab = 1;
            refreshDrawerContent();
        });

        seg.addView(mDrawerTabHistory, weightedLp(1f, 0, dp(2)));
        seg.addView(mDrawerTabFav, weightedLp(1f, dp(2), 0));
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segLp.bottomMargin = dp(10);
        panel.addView(seg, segLp);

        // Scrollable list
        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        mDrawerListContainer = new LinearLayout(this);
        mDrawerListContainer.setOrientation(LinearLayout.VERTICAL);
        listScroll.addView(mDrawerListContainer);
        panel.addView(listScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom settings entry
        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#24CDC6FF"));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(10);
        divLp.bottomMargin = dp(10);
        panel.addView(divider, divLp);

        LinearLayout settingsRow = new LinearLayout(this);
        settingsRow.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow.setGravity(Gravity.CENTER_VERTICAL);
        settingsRow.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(16)));
        settingsRow.setPadding(dp(14), dp(12), dp(14), dp(12));
        settingsRow.setOnClickListener(v -> {
            closeDrawer();
            openSettings();
        });

        ImageView gear = new ImageView(this);
        gear.setImageResource(R.drawable.ic_settings);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        gLp.rightMargin = dp(10);
        settingsRow.addView(gear, gLp);

        LinearLayout sTexts = new LinearLayout(this);
        sTexts.setOrientation(LinearLayout.VERTICAL);
        TextView sTitle = new TextView(this);
        sTitle.setText("模型与底座设置");
        sTitle.setTextColor(ACCENT_MOON);
        sTitle.setTextSize(14);
        sTitle.setTypeface(Typeface.DEFAULT_BOLD);
        sTexts.addView(sTitle);
        mDrawerSettingsSub = new TextView(this);
        mDrawerSettingsSub.setTextColor(TEXT_SECONDARY);
        mDrawerSettingsSub.setTextSize(11.5f);
        mDrawerSettingsSub.setSingleLine(true);
        mDrawerSettingsSub.setEllipsize(TextUtils.TruncateAt.END);
        sTexts.addView(mDrawerSettingsSub);
        settingsRow.addView(sTexts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        panel.addView(settingsRow);
        return panel;
    }

    private LinearLayout buildSettingsOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable settingsBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#FF140F2D"), Color.parseColor("#FF080B18"), BG_NIGHT_0});
        overlay.setBackground(settingsBg);
        overlay.setClickable(true);

        // Settings header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(dp(12), dp(10), dp(16), dp(10));

        ImageView back = iconButton(R.drawable.ic_back, "返回");
        back.setOnClickListener(v -> closeSettings());
        hdr.addView(back);

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextColor(ACCENT_MOON);
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        hdr.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View balance = new View(this);
        hdr.addView(balance, new LinearLayout.LayoutParams(dp(42), dp(42)));
        overlay.addView(hdr);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(8), dp(18), dp(32));

        // Section 1: 模型与 API
        body.addView(sectionLabel("模型与 API"));
        LinearLayout modelCard = settingsCard();

        modelCard.addView(fieldLabel("Chat Completions 接口地址（HTTPS）"));
        mEndpointInput = settingField("https://.../v1/chat/completions",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        modelCard.addView(mEndpointInput, fieldLp());

        modelCard.addView(fieldLabel("模型名称（需支持图文）"));
        mModelInput = settingField("例如 deepseek-v4.1-flash-1214", InputType.TYPE_CLASS_TEXT);
        modelCard.addView(mModelInput, fieldLp());

        modelCard.addView(fieldLabel("API 密钥（Android Keystore AES-GCM 加密）"));
        mApiKeyInput = settingField("留空则保留已保存的加密密钥",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        modelCard.addView(mApiKeyInput, fieldLp());

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(16), 0, 0);

        Button saveBtn = primaryButton("保存配置");
        saveBtn.setOnClickListener(v -> {
            cancelConnectionCheck();
            try {
                TaskStore.saveModelConfig(this,
                        mEndpointInput.getText().toString(),
                        mModelInput.getText().toString(),
                        mApiKeyInput.getText().toString());
                mApiKeyInput.setText("");
                mCheckStatusText.setText("配置已加密保存（未检测）");
                mCheckStatusText.setTextColor(TEXT_SECONDARY);
                refreshHeaderModelPill();
                toast("配置已安全保存");
            } catch (Exception e) {
                toast("保存失败：" + e.getMessage());
            }
        });

        Button checkBtn = secondaryButton("检测连接");
        checkBtn.setOnClickListener(v -> runConnectionCheck());

        btnRow.addView(saveBtn, weightedLp(1f, 0, dp(8)));
        btnRow.addView(checkBtn, weightedLp(1f, 0, 0));
        modelCard.addView(btnRow);

        mCheckStatusText = new TextView(this);
        mCheckStatusText.setTextColor(TEXT_SECONDARY);
        mCheckStatusText.setTextSize(13);
        mCheckStatusText.setPadding(0, dp(10), 0, 0);
        modelCard.addView(mCheckStatusText);
        body.addView(modelCard, cardLp());

        // Section 2: Android 17 ComputerControl 底座
        body.addView(sectionLabel("Android 17 后台隐藏屏底座"));
        LinearLayout diagCard = settingsCard();

        mDiagText = new TextView(this);
        mDiagText.setTextColor(TEXT_SECONDARY);
        mDiagText.setTextSize(13.5f);
        mDiagText.setLineSpacing(dp(3), 1.15f);
        diagCard.addView(mDiagText);

        Button testOpenBtn = secondaryButton("免密钥试开「设置」隐藏屏（体验原地介入）");
        testOpenBtn.setOnClickListener(v -> {
            mPreviewExpanded = true;
            mShowWelcome = false;
            mViewingRecord = null;
            closeSettings();
            AssistantService.openAppPreview(this, "com.android.settings");
        });
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbLp.topMargin = dp(12);
        diagCard.addView(testOpenBtn, tbLp);
        body.addView(diagCard, cardLp());

        // Section 3: 关于
        body.addView(sectionLabel("关于"));
        LinearLayout aboutCard = settingsCard();
        TextView aboutTitle = new TextView(this);
        aboutTitle.setText("紫霄助手 · 紫霄月华 v1.2");
        aboutTitle.setTextColor(ACCENT_MOON);
        aboutTitle.setTextSize(14.5f);
        aboutTitle.setTypeface(Typeface.DEFAULT_BOLD);
        aboutCard.addView(aboutTitle);
        TextView aboutDesc = new TextView(this);
        aboutDesc.setText("包名：org.udon.assistant\n纯原生 Android 17 系统级特权助手，直连 ComputerControl 虚拟显示、无障碍隔离与 InteractiveMirror 原地介入。");
        aboutDesc.setTextColor(TEXT_SECONDARY);
        aboutDesc.setTextSize(12.5f);
        aboutDesc.setLineSpacing(dp(2), 1.15f);
        aboutDesc.setPadding(0, dp(6), 0, 0);
        aboutCard.addView(aboutDesc);
        body.addView(aboutCard, cardLp());

        scroll.addView(body);
        overlay.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return overlay;
    }

    private void submitPrompt() {
        String text = mPromptInput.getText().toString().trim();
        if (text.isEmpty()) {
            toast(mTaskMode ? "请先输入要后台代办的任务" : "请先输入问题");
            return;
        }
        mViewingRecord = null;
        mShowWelcome = false;
        mPromptInput.setText("");
        if (mTaskMode) {
            AssistantService.startTask(this, text);
        } else {
            AssistantService.startChat(this, text);
        }
    }

    private void resetToWelcome() {
        AssistantService.StateSnapshot s = AssistantService.currentState();
        if ("running".equals(s.state) || s.hasSession) {
            toast("当前仍有后台会话，可点「丢弃结束」或「移到主屏接管」");
            return;
        }
        mViewingRecord = null;
        mShowWelcome = true;
        renderCurrentView(s);
    }

    private void updateModePills() {
        if (mTaskMode) {
            mModeTaskPill.setTextColor(ACCENT_MOON);
            mModeTaskPill.setTypeface(Typeface.DEFAULT_BOLD);
            mModeTaskPill.setBackground(gradientRoundRect(
                    Color.parseColor("#559E7BFF"), Color.parseColor("#335CE1FF"),
                    ACCENT_VIOLET, dp(16)));

            mModeChatPill.setTextColor(TEXT_SECONDARY);
            mModeChatPill.setTypeface(Typeface.DEFAULT);
            mModeChatPill.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(16)));
            mPromptInput.setHint("交给紫霄后台代办（主屏零打扰）…");
        } else {
            mModeChatPill.setTextColor(ACCENT_MOON);
            mModeChatPill.setTypeface(Typeface.DEFAULT_BOLD);
            mModeChatPill.setBackground(gradientRoundRect(
                    Color.parseColor("#559E7BFF"), Color.parseColor("#335CE1FF"),
                    ACCENT_VIOLET, dp(16)));

            mModeTaskPill.setTextColor(TEXT_SECONDARY);
            mModeTaskPill.setTypeface(Typeface.DEFAULT);
            mModeTaskPill.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(16)));
            mPromptInput.setHint("给紫霄发消息直接对话…");
        }
    }

    private void openDrawer() {
        refreshDrawerContent();
        mDrawerOpen = true;
        mDrawerScrim.setVisibility(View.VISIBLE);
        mDrawerPanel.setVisibility(View.VISIBLE);
        mDrawerPanel.setTranslationX(-dp(310));
        mDrawerScrim.animate().alpha(1f).setDuration(200).start();
        mDrawerPanel.animate().translationX(0f).setDuration(230)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    private void closeDrawer() {
        if (!mDrawerOpen) return;
        mDrawerOpen = false;
        mDrawerScrim.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> mDrawerScrim.setVisibility(View.GONE)).start();
        mDrawerPanel.animate().translationX(-dp(310)).setDuration(200)
                .withEndAction(() -> mDrawerPanel.setVisibility(View.GONE)).start();
    }

    private void refreshDrawerContent() {
        boolean hist = (mDrawerTab == 0);
        mDrawerTabHistory.setTextColor(hist ? ACCENT_MOON : TEXT_SECONDARY);
        mDrawerTabHistory.setTypeface(hist ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        mDrawerTabHistory.setBackground(hist
                ? roundRect(Color.parseColor("#449E7BFF"), Color.TRANSPARENT, dp(11)) : null);

        mDrawerTabFav.setTextColor(!hist ? ACCENT_MOON : TEXT_SECONDARY);
        mDrawerTabFav.setTypeface(!hist ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        mDrawerTabFav.setBackground(!hist
                ? roundRect(Color.parseColor("#449E7BFF"), Color.TRANSPARENT, dp(11)) : null);

        String model = TaskStore.getModel(this);
        mDrawerSettingsSub.setText(model.isEmpty() ? "未配置视觉模型" : model);

        mDrawerListContainer.removeAllViews();
        if (hist) {
            List<TaskStore.TaskRecord> records = TaskStore.loadHistory(this);
            if (records.isEmpty()) {
                mDrawerListContainer.addView(drawerEmptyView("暂无历史记录"));
                return;
            }
            for (TaskStore.TaskRecord r : records) {
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setBackground(roundRect(Color.parseColor("#80151830"),
                        Color.parseColor("#20CDC6FF"), dp(14)));
                item.setPadding(dp(12), dp(10), dp(12), dp(10));

                TextView p = new TextView(this);
                p.setText(r.prompt);
                p.setTextColor(TEXT_PRIMARY);
                p.setTextSize(13.5f);
                p.setMaxLines(2);
                p.setEllipsize(TextUtils.TruncateAt.END);
                item.addView(p);

                LinearLayout foot = new LinearLayout(this);
                foot.setOrientation(LinearLayout.HORIZONTAL);
                foot.setGravity(Gravity.CENTER_VERTICAL);
                foot.setPadding(0, dp(6), 0, 0);

                TextView meta = new TextView(this);
                meta.setText(stateLabel(r.state) + " · " + r.steps + " 步 · "
                        + mDateFmt.format(new Date(r.createdAt)));
                meta.setTextColor(TEXT_MUTED);
                meta.setTextSize(11);
                foot.addView(meta, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView fill = new TextView(this);
                fill.setText("重跑");
                fill.setTextColor(ACCENT_CYAN);
                fill.setTextSize(11.5f);
                fill.setPadding(dp(8), dp(2), dp(8), dp(2));
                fill.setOnClickListener(v -> {
                    mPromptInput.setText(r.prompt);
                    mPromptInput.setSelection(r.prompt.length());
                    closeDrawer();
                });
                foot.addView(fill);

                TextView del = new TextView(this);
                del.setText("删除");
                del.setTextColor(TEXT_MUTED);
                del.setTextSize(11.5f);
                del.setPadding(dp(6), dp(2), dp(2), dp(2));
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
                item.addView(foot);

                item.setOnClickListener(v -> {
                    mViewingRecord = r;
                    mShowWelcome = false;
                    closeDrawer();
                    renderCurrentView(AssistantService.currentState());
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(8);
                mDrawerListContainer.addView(item, lp);
            }
        } else {
            List<TaskStore.FavoriteRecord> favs = TaskStore.loadFavorites(this);
            if (favs.isEmpty()) {
                mDrawerListContainer.addView(drawerEmptyView("暂无收藏任务"));
                return;
            }
            for (TaskStore.FavoriteRecord f : favs) {
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setBackground(roundRect(Color.parseColor("#80151830"),
                        Color.parseColor("#20CDC6FF"), dp(14)));
                item.setPadding(dp(12), dp(10), dp(12), dp(10));

                TextView p = new TextView(this);
                p.setText(f.prompt);
                p.setTextColor(TEXT_PRIMARY);
                p.setTextSize(13.5f);
                p.setMaxLines(3);
                p.setEllipsize(TextUtils.TruncateAt.END);
                item.addView(p);

                LinearLayout foot = new LinearLayout(this);
                foot.setOrientation(LinearLayout.HORIZONTAL);
                foot.setGravity(Gravity.END);
                foot.setPadding(0, dp(6), 0, 0);

                TextView use = new TextView(this);
                use.setText("填入草稿");
                use.setTextColor(ACCENT_CYAN);
                use.setTextSize(11.5f);
                use.setPadding(dp(8), dp(2), dp(10), dp(2));
                use.setOnClickListener(v -> {
                    mPromptInput.setText(f.prompt);
                    mPromptInput.setSelection(f.prompt.length());
                    closeDrawer();
                });
                foot.addView(use);

                TextView del = new TextView(this);
                del.setText("移除");
                del.setTextColor(TEXT_MUTED);
                del.setTextSize(11.5f);
                del.setPadding(dp(6), dp(2), dp(2), dp(2));
                del.setOnClickListener(v -> {
                    TaskStore.deleteFavorite(this, f.id);
                    refreshDrawerContent();
                });
                foot.addView(del);
                item.addView(foot);

                item.setOnClickListener(v -> {
                    mPromptInput.setText(f.prompt);
                    mPromptInput.setSelection(f.prompt.length());
                    closeDrawer();
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(8);
                mDrawerListContainer.addView(item, lp);
            }
        }
    }

    private void openSettings() {
        refreshSettingsFields();
        refreshDiagnostics();
        mSettingsOpen = true;
        mSettingsOverlay.setVisibility(View.VISIBLE);
        mSettingsOverlay.setAlpha(0f);
        mSettingsOverlay.animate().alpha(1f).setDuration(180).start();
    }

    private void closeSettings() {
        if (!mSettingsOpen) return;
        mSettingsOpen = false;
        refreshHeaderModelPill();
        mSettingsOverlay.animate().alpha(0f).setDuration(150)
                .withEndAction(() -> mSettingsOverlay.setVisibility(View.GONE)).start();
    }

    private void refreshHeaderModelPill() {
        String model = TaskStore.getModel(this);
        if (mModelPillText != null) {
            mModelPillText.setText(model.isEmpty() ? "配置视觉模型 ▾" : model + " ▾");
        }
    }

    private void refreshSettingsFields() {
        mEndpointInput.setText(TaskStore.getEndpoint(this));
        mModelInput.setText(TaskStore.getModel(this));
        mApiKeyInput.setHint(Credentials.hasKey(this)
                ? "已加密保存，留空不修改"
                : "输入 API 密钥（AES-GCM 加密）");
    }

    private void refreshDiagnostics() {
        boolean avail = ComputerControlDriver.isAvailable(this);
        String msg = "ComputerControl 协议版本：v" + VirtualDeviceManager.COMPUTER_CONTROL_VERSION
                + "\n底座状态：" + (avail ? "已就绪（系统平台签名直通）" : "不可用")
                + "\n隔离能力：隐藏屏按需渲染 · 无障碍独立代理 · 静音隔离 · 原地交互镜像";
        if (mDiagText != null) {
            mDiagText.setText(msg);
        }
        if (mHeroStatusText != null) {
            mHeroStatusText.setText(avail
                    ? "ComputerControl v" + VirtualDeviceManager.COMPUTER_CONTROL_VERSION + " 底座已就绪"
                    : "ComputerControl 底座不可用");
            mHeroStatusText.setTextColor(avail ? Color.parseColor("#8FE8FF") : RED);
            mHeroStatusDot.setBackground(circle(avail ? ACCENT_CYAN : RED));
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

        mCheckStatusText.setText("正在检测接口连通性与图文 JSON 输出…");
        mCheckStatusText.setTextColor(AMBER);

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
                mCheckStatusText.setTextColor(ok ? GREEN : RED);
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
        boolean avail = ComputerControlDriver.isAvailable(this);
        boolean activeRunning = "running".equals(s.state);

        // Top pill dot reflects live state
        int dotColor = activeRunning ? ACCENT_VIOLET
                : ("blocked".equals(s.state) || "paused".equals(s.state)) ? AMBER
                : "failed".equals(s.state) ? RED
                : avail ? ACCENT_CYAN : RED;
        if (mStatusDot != null) mStatusDot.setBackground(circle(dotColor));
        if (mHeroAvatar != null) mHeroAvatar.setActive(activeRunning);
        if (mMiniAvatar != null) mMiniAvatar.setActive(activeRunning && mViewingRecord == null);

        boolean showingLive = mViewingRecord == null && (!"idle".equals(s.state) || s.hasSession);
        boolean showStream = !mShowWelcome && (showingLive || mViewingRecord != null);

        mWelcomeView.setVisibility(showStream ? View.GONE : View.VISIBLE);
        mChatScroll.setVisibility(showStream ? View.VISIBLE : View.GONE);
        mDimOverlay.animate().alpha(showStream ? 0.54f : 0.10f).setDuration(220).start();

        if (!showStream) {
            mMirrorView.detach();
            return;
        }

        if (mViewingRecord != null) {
            // Viewing a past history record inside the clean conversational canvas
            TaskStore.TaskRecord r = mViewingRecord;
            mUserModeTag.setText("chat".equals(r.mode) ? "直接对话" : "✦ 后台办事");
            mUserPromptText.setText(r.prompt);

            mAssistStatusDot.setBackground(circle(stateColor(r.state)));
            mAssistStatusTitle.setText(stateLabel(r.state)
                    + (r.currentApp.isEmpty() ? "" : " · " + r.currentApp));
            mDisplayBadge.setVisibility(View.GONE);
            mAssistActionSubtitle.setText(r.steps > 0
                    ? "共执行 " + r.steps + " 步 · " + mDateFmt.format(new Date(r.createdAt))
                    : mDateFmt.format(new Date(r.createdAt)));

            mStepTimelineBox.setVisibility(View.GONE);
            mResultBodyText.setVisibility(r.completed.isEmpty() ? View.GONE : View.VISIBLE);
            mResultBodyText.setText(r.completed);
            mUnfinishedBanner.setVisibility(r.unfinished.isEmpty() ? View.GONE : View.VISIBLE);
            mUnfinishedBanner.setText(r.unfinished);

            mActionChipsRow1.setVisibility(View.GONE);
            mChipHandoff.setVisibility(View.GONE);
            mChipDiscard.setVisibility(View.GONE);
            boolean canCopy = !r.completed.isEmpty() || !r.unfinished.isEmpty();
            mChipCopy.setVisibility(canCopy ? View.VISIBLE : View.GONE);
            mActionChipsRow2.setVisibility(canCopy ? View.VISIBLE : View.GONE);

            mMirrorCard.setVisibility(View.GONE);
            mMirrorView.detach();
            return;
        }

        // Live state rendering
        mUserModeTag.setText("chat".equals(s.mode) ? "直接对话"
                : "open".equals(s.mode) ? "隐藏屏预览" : "✦ 后台办事");
        mUserPromptText.setText(s.prompt.isEmpty() ? "后台任务" : s.prompt);

        mAssistStatusDot.setBackground(circle(stateColor(s.state)));
        mAssistStatusTitle.setText(stateLabel(s.state)
                + (s.currentApp.isEmpty() ? "" : " · " + s.currentApp));

        if (s.displayId > 0 && s.hasSession) {
            mDisplayBadge.setVisibility(View.VISIBLE);
            mDisplayBadge.setText("隐藏屏 #" + s.displayId);
        } else {
            mDisplayBadge.setVisibility(View.GONE);
        }

        StringBuilder sub = new StringBuilder();
        if (!s.currentAction.isEmpty()) sub.append(s.currentAction);
        if (s.steps > 0) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append("已执行 ").append(s.steps).append(" 步");
        }
        mAssistActionSubtitle.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);
        mAssistActionSubtitle.setText(sub.toString());

        // Result & unfinished text
        mResultBodyText.setVisibility(s.completedText.isEmpty() ? View.GONE : View.VISIBLE);
        mResultBodyText.setText(s.completedText);
        mUnfinishedBanner.setVisibility(s.unfinishedText.isEmpty() ? View.GONE : View.VISIBLE);
        mUnfinishedBanner.setText(s.unfinishedText);

        // Step timeline (latest 5 steps with cyan bullets)
        if (s.stepLog.isEmpty()) {
            mStepTimelineBox.setVisibility(View.GONE);
        } else {
            mStepTimelineBox.setVisibility(View.VISIBLE);
            mStepTimelineBox.removeAllViews();
            int start = Math.max(0, s.stepLog.size() - 5);
            for (int i = start; i < s.stepLog.size(); i++) {
                TextView line = new TextView(this);
                line.setText("•  " + s.stepLog.get(i));
                line.setTextColor(i == s.stepLog.size() - 1 ? ACCENT_MOON : TEXT_SECONDARY);
                line.setTextSize(12);
                line.setPadding(0, dp(2), 0, dp(2));
                mStepTimelineBox.addView(line);
            }
        }

        // Session control chips
        boolean showPreview = s.hasSession;
        boolean showPause = activeRunning && s.hasSession;
        boolean showResume = ("paused".equals(s.state) || "blocked".equals(s.state))
                && s.hasSession && "task".equals(s.mode);
        mChipPreview.setVisibility(showPreview ? View.VISIBLE : View.GONE);
        mChipPreview.setText(mPreviewExpanded ? "收起画面" : "实时画面");
        mChipPause.setVisibility(showPause ? View.VISIBLE : View.GONE);
        mChipResume.setVisibility(showResume ? View.VISIBLE : View.GONE);
        mActionChipsRow1.setVisibility(
                (showPreview || showPause || showResume) ? View.VISIBLE : View.GONE);

        boolean canCopy = !s.completedText.isEmpty() || !s.unfinishedText.isEmpty();
        mChipHandoff.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);
        mChipDiscard.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);
        mChipCopy.setVisibility(canCopy ? View.VISIBLE : View.GONE);
        mActionChipsRow2.setVisibility((s.hasSession || canCopy) ? View.VISIBLE : View.GONE);

        // Embedded InteractiveMirror live preview / intervention
        ComputerControlSession session = AssistantService.activeSession();
        boolean shouldShowMirror = session != null && (mPreviewExpanded || s.needsIntervention);
        mMirrorCard.setVisibility(shouldShowMirror ? View.VISIBLE : View.GONE);
        if (shouldShowMirror) {
            boolean interactive = s.needsIntervention
                    || "paused".equals(s.state) || "blocked".equals(s.state);
            mMirrorHint.setText(interactive
                    ? "原地介入模式：可直接点击/输入下方画面，完成后点「继续执行」或「移到主屏接管」"
                    : "后台实时预览（只读）：主屏照常使用，不干扰音频与输入法");
            mMirrorHint.setTextColor(interactive ? AMBER : ACCENT_CYAN);
            mMirrorCard.setBackground(roundRect(GLASS_FILL_STRONG,
                    interactive ? Color.parseColor("#88FBBF24") : GLASS_STROKE_ACTIVE, dp(20)));
            mMirrorView.attachSession(session, interactive);
        } else {
            mMirrorView.detach();
        }

        mChatScroll.post(() -> mChatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void copyCurrentResult() {
        StringBuilder sb = new StringBuilder();
        if (mResultBodyText.getVisibility() == View.VISIBLE) sb.append(mResultBodyText.getText());
        if (mUnfinishedBanner.getVisibility() == View.VISIBLE) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(mUnfinishedBanner.getText());
        }
        if (sb.length() > 0) {
            getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("UdonAssistant", sb.toString()));
            toast("已复制到剪贴板");
        }
    }

    private static String stateLabel(String state) {
        switch (state) {
            case "running": return "执行中";
            case "paused": return "已暂停";
            case "blocked": return "等待介入";
            case "completed": return "已完成";
            case "handed_off": return "已转主屏";
            case "discarded": return "已结束";
            case "failed": return "执行停止";
            default: return "就绪";
        }
    }

    private static int stateColor(String state) {
        switch (state) {
            case "running": return ACCENT_VIOLET;
            case "completed":
            case "handed_off": return GREEN;
            case "paused":
            case "blocked": return AMBER;
            case "failed": return RED;
            default: return ACCENT_CYAN;
        }
    }

    // ---- Styling helpers ----

    private ImageView iconButton(int resId, String desc) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setContentDescription(desc);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setDefaultFocusHighlightEnabled(false);
        iv.setPadding(dp(9), dp(9), dp(9), dp(9));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        return iv;
    }

    private TextView glassChip(String label, boolean emphasized) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(12.5f);
        tv.setTextColor(emphasized ? Color.WHITE : ACCENT_MOON);
        tv.setTypeface(emphasized ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setPadding(dp(10), dp(9), dp(10), dp(9));
        tv.setBackground(emphasized
                ? gradientRoundRect(ACCENT_VIOLET, ACCENT_DEEP, Color.TRANSPARENT, dp(14))
                : roundRect(Color.parseColor("#B01C203D"), GLASS_STROKE, dp(14)));
        return tv;
    }

    private TextView cyanChip(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(12.5f);
        tv.setTextColor(ACCENT_MOON);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(9), dp(10), dp(9));
        tv.setBackground(gradientRoundRect(
                Color.parseColor("#665CE1FF"), Color.parseColor("#669E7BFF"),
                Color.parseColor("#885CE1FF"), dp(14)));
        return tv;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ACCENT_VIOLET);
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(4), dp(10), dp(4), dp(8));
        return tv;
    }

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(TEXT_SECONDARY);
        tv.setTextSize(12);
        tv.setPadding(dp(2), dp(8), dp(2), dp(4));
        return tv;
    }

    private LinearLayout settingsCard() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(roundRect(Color.parseColor("#D812152A"), GLASS_STROKE, dp(20)));
        l.setPadding(dp(16), dp(14), dp(16), dp(16));
        return l;
    }

    private TextView drawerEmptyView(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(TEXT_MUTED);
        tv.setTextSize(13);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(48), 0, 0);
        return tv;
    }

    private EditText settingField(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(TEXT_MUTED);
        et.setTextColor(TEXT_PRIMARY);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setBackground(roundRect(Color.parseColor("#CC0A0D1C"), GLASS_STROKE, dp(14)));
        et.setPadding(dp(13), dp(11), dp(13), dp(11));
        return et;
    }

    private Button primaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(gradientRoundRect(ACCENT_VIOLET, ACCENT_DEEP, Color.TRANSPARENT, dp(16)));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private Button secondaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextColor(ACCENT_MOON);
        b.setTextSize(14);
        b.setBackground(roundRect(GLASS_PILL, GLASS_STROKE, dp(16)));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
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
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private GradientDrawable gradientRoundRect(int start, int end, int stroke, int radiusPx) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        d.setCornerRadius(radiusPx);
        if (stroke != Color.TRANSPARENT) {
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private GradientDrawable gradientCircle(int start, int end) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{start, end});
        d.setShape(GradientDrawable.OVAL);
        return d;
    }

    private GradientDrawable drawerBackground() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(DRAWER_BG);
        d.setStroke(dp(1), Color.parseColor("#24CDC6FF"));
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
