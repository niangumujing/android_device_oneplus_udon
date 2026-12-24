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
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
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
 * Unified system AI assistant UI (org.udon.assistant).
 * Minimal Violet-Moonlit design: no app picker clutter, no preset template wall.
 * Features background task automation, direct chat, live ComputerControl MirrorView preview
 * & in-place intervention, history, favorites, and model connectivity check.
 */
public final class MainActivity extends Activity implements AssistantService.StateListener {
    private static final int BG_ROOT = Color.parseColor("#0B0A14");
    private static final int BG_CARD = Color.parseColor("#161426");
    private static final int BG_INPUT = Color.parseColor("#1F1C34");
    private static final int ACCENT = Color.parseColor("#8B6CFF");
    private static final int ACCENT_SOFT = Color.parseColor("#2A2248");
    private static final int TEXT_PRIMARY = Color.parseColor("#F4F2FF");
    private static final int TEXT_SECONDARY = Color.parseColor("#A5A0C4");
    private static final int BORDER = Color.parseColor("#2C2747");
    private static final int GREEN = Color.parseColor("#4ADE80");
    private static final int AMBER = Color.parseColor("#FBBF24");
    private static final int RED = Color.parseColor("#F87171");

    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
    private final ExecutorService mCheckExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong mCheckGen = new AtomicLong();
    private volatile ModelClient mProbeClient;

    private int mCurrentTab = 0; // 0=助手, 1=历史, 2=收藏, 3=设置
    private boolean mPreviewExpanded = false;

    private TextView mStatusPill;
    private FrameLayout mContentHost;
    private final TextView[] mTabButtons = new TextView[4];

    // Assistant tab views
    private View mAssistantPage;
    private EditText mPromptInput;
    private TextView mProgressCard;
    private LinearLayout mActiveSection;
    private TextView mActiveTitle;
    private TextView mActiveMeta;
    private TextView mStepLogText;
    private LinearLayout mMirrorCard;
    private TextView mMirrorHint;
    private SessionMirrorView mMirrorView;
    private Button mBtnTogglePreview;
    private Button mBtnPause;
    private Button mBtnResume;
    private Button mBtnHandoff;
    private Button mBtnDiscard;
    private LinearLayout mResultCard;
    private TextView mResultText;
    private TextView mUnfinishedText;

    // History / Favorites / Settings pages
    private LinearLayout mHistoryContainer;
    private LinearLayout mFavoritesContainer;
    private View mSettingsPage;
    private EditText mEndpointInput;
    private EditText mModelInput;
    private EditText mApiKeyInput;
    private TextView mCheckStatusText;
    private TextView mDiagText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG_ROOT);
        getWindow().setNavigationBarColor(BG_CARD);

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_ROOT);
        root.setFitsSystemWindows(true);

        // Top bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(20), dp(14), dp(20), dp(10));

        TextView title = new TextView(this);
        title.setText("紫霄助手");
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(title, titleLp);

        mStatusPill = new TextView(this);
        mStatusPill.setTextSize(12);
        mStatusPill.setTextColor(TEXT_PRIMARY);
        mStatusPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        mStatusPill.setBackground(pill(ACCENT_SOFT, BORDER));
        topBar.addView(mStatusPill);
        root.addView(topBar);

        // Content host
        mContentHost = new FrameLayout(this);
        root.addView(mContentHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom nav
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(BG_CARD);
        nav.setPadding(dp(8), dp(8), dp(8), dp(10));
        String[] labels = {"助手", "历史", "收藏", "设置"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView tab = new TextView(this);
            tab.setText(labels[i]);
            tab.setGravity(Gravity.CENTER);
            tab.setTextSize(14);
            tab.setPadding(0, dp(8), 0, dp(8));
            tab.setOnClickListener(v -> switchTab(idx));
            mTabButtons[i] = tab;
            nav.addView(tab, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(nav);

        setContentView(root);

        mAssistantPage = buildAssistantPage();
        mSettingsPage = buildSettingsPage();
        switchTab(0);
    }

    @Override
    protected void onStart() {
        super.onStart();
        AssistantService.setListener(this);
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

    private void switchTab(int index) {
        mCurrentTab = index;
        for (int i = 0; i < 4; i++) {
            mTabButtons[i].setTextColor(i == index ? ACCENT : TEXT_SECONDARY);
            mTabButtons[i].setTypeface(i == index ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        mContentHost.removeAllViews();
        if (index == 0) {
            mContentHost.addView(mAssistantPage);
            onStateChanged(AssistantService.currentState());
        } else if (index == 1) {
            mContentHost.addView(buildHistoryPage());
        } else if (index == 2) {
            mContentHost.addView(buildFavoritesPage());
        } else {
            refreshSettingsFields();
            refreshDiagnostics();
            mContentHost.addView(mSettingsPage);
        }
    }

    private View buildAssistantPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));

        // Input card
        LinearLayout inputCard = card();
        mPromptInput = new EditText(this);
        mPromptInput.setHint("输入要后台代办的任务，或直接提问…");
        mPromptInput.setHintTextColor(TEXT_SECONDARY);
        mPromptInput.setTextColor(TEXT_PRIMARY);
        mPromptInput.setTextSize(15);
        mPromptInput.setMinLines(3);
        mPromptInput.setMaxLines(6);
        mPromptInput.setGravity(Gravity.TOP | Gravity.START);
        mPromptInput.setBackground(roundRect(BG_INPUT, BORDER, dp(12)));
        mPromptInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        inputCard.addView(mPromptInput);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, dp(10), 0, 0);

        Button btnRunTask = primaryButton("后台办事");
        btnRunTask.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (text.isEmpty()) {
                toast("请先输入任务");
                return;
            }
            AssistantService.startTask(this, text);
        });
        actionRow.addView(btnRunTask, weightedLp(1.4f, 0, dp(8)));

        Button btnChat = secondaryButton("直接对话");
        btnChat.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (text.isEmpty()) {
                toast("请先输入问题");
                return;
            }
            AssistantService.startChat(this, text);
        });
        actionRow.addView(btnChat, weightedLp(1f, 0, dp(8)));

        Button btnFav = secondaryButton("收藏");
        btnFav.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (text.isEmpty()) {
                toast("空内容不能收藏");
                return;
            }
            boolean added = TaskStore.saveFavorite(this, text);
            toast(added ? "已加入收藏" : "已在收藏中");
        });
        actionRow.addView(btnFav, weightedLp(0.75f, 0, 0));

        inputCard.addView(actionRow);
        body.addView(inputCard, cardLp());

        // Active status & controls section (hidden when idle)
        mActiveSection = card();
        mActiveSection.setVisibility(View.GONE);

        mActiveTitle = new TextView(this);
        mActiveTitle.setTextColor(TEXT_PRIMARY);
        mActiveTitle.setTextSize(15);
        mActiveTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mActiveSection.addView(mActiveTitle);

        mActiveMeta = new TextView(this);
        mActiveMeta.setTextColor(TEXT_SECONDARY);
        mActiveMeta.setTextSize(13);
        mActiveMeta.setPadding(0, dp(4), 0, dp(8));
        mActiveSection.addView(mActiveMeta);

        LinearLayout ctrlRow1 = new LinearLayout(this);
        ctrlRow1.setOrientation(LinearLayout.HORIZONTAL);
        mBtnTogglePreview = secondaryButton("实时画面");
        mBtnTogglePreview.setOnClickListener(v -> {
            mPreviewExpanded = !mPreviewExpanded;
            onStateChanged(AssistantService.currentState());
        });
        mBtnPause = secondaryButton("暂停介入");
        mBtnPause.setOnClickListener(v -> {
            mPreviewExpanded = true;
            AssistantService.sendCommand(this, "pause");
        });
        mBtnResume = primaryButton("继续执行");
        mBtnResume.setOnClickListener(v -> AssistantService.sendCommand(this, "resume"));

        ctrlRow1.addView(mBtnTogglePreview, weightedLp(1f, 0, dp(6)));
        ctrlRow1.addView(mBtnPause, weightedLp(1f, 0, dp(6)));
        ctrlRow1.addView(mBtnResume, weightedLp(1f, 0, 0));
        mActiveSection.addView(ctrlRow1);

        LinearLayout ctrlRow2 = new LinearLayout(this);
        ctrlRow2.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow2.setPadding(0, dp(8), 0, 0);
        mBtnHandoff = secondaryButton("移到主屏接管");
        mBtnHandoff.setOnClickListener(v -> AssistantService.sendCommand(this, "handoff"));
        mBtnDiscard = secondaryButton("丢弃结束");
        mBtnDiscard.setOnClickListener(v -> AssistantService.sendCommand(this, "discard"));
        ctrlRow2.addView(mBtnHandoff, weightedLp(1f, 0, dp(6)));
        ctrlRow2.addView(mBtnDiscard, weightedLp(1f, 0, 0));
        mActiveSection.addView(ctrlRow2);

        mStepLogText = new TextView(this);
        mStepLogText.setTextColor(TEXT_SECONDARY);
        mStepLogText.setTextSize(12);
        mStepLogText.setPadding(0, dp(10), 0, 0);
        mActiveSection.addView(mStepLogText);

        body.addView(mActiveSection, cardLp());

        // Result card (placed above MirrorView so completed/blocked summaries are visible immediately)
        mResultCard = card();
        mResultCard.setVisibility(View.GONE);
        LinearLayout resHeader = new LinearLayout(this);
        resHeader.setOrientation(LinearLayout.HORIZONTAL);
        resHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView resTitle = new TextView(this);
        resTitle.setText("结果");
        resTitle.setTextColor(TEXT_PRIMARY);
        resTitle.setTextSize(15);
        resTitle.setTypeface(Typeface.DEFAULT_BOLD);
        resHeader.addView(resTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyBtn = new TextView(this);
        copyBtn.setText("复制");
        copyBtn.setTextColor(ACCENT);
        copyBtn.setTextSize(13);
        copyBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        copyBtn.setOnClickListener(v -> {
            StringBuilder sb = new StringBuilder();
            if (mResultText.getVisibility() == View.VISIBLE) sb.append(mResultText.getText());
            if (mUnfinishedText.getVisibility() == View.VISIBLE) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(mUnfinishedText.getText());
            }
            if (sb.length() > 0) {
                getSystemService(ClipboardManager.class).setPrimaryClip(
                        ClipData.newPlainText("UdonAssistant", sb.toString()));
                toast("已复制到剪贴板");
            }
        });
        resHeader.addView(copyBtn);
        mResultCard.addView(resHeader);

        mResultText = new TextView(this);
        mResultText.setTextColor(TEXT_PRIMARY);
        mResultText.setTextSize(14);
        mResultText.setPadding(0, dp(8), 0, 0);
        mResultCard.addView(mResultText);

        mUnfinishedText = new TextView(this);
        mUnfinishedText.setTextColor(AMBER);
        mUnfinishedText.setTextSize(13);
        mUnfinishedText.setPadding(0, dp(6), 0, 0);
        mResultCard.addView(mUnfinishedText);

        body.addView(mResultCard, cardLp());

        // InteractiveMirror live preview / in-place intervention card
        mMirrorCard = card();
        mMirrorCard.setVisibility(View.GONE);
        mMirrorHint = new TextView(this);
        mMirrorHint.setTextColor(AMBER);
        mMirrorHint.setTextSize(13);
        mMirrorHint.setPadding(0, 0, 0, dp(8));
        mMirrorCard.addView(mMirrorHint);

        mMirrorView = new SessionMirrorView(this);
        mMirrorCard.addView(mMirrorView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        body.addView(mMirrorCard, cardLp());

        scroll.addView(body);
        return scroll;
    }

    private View buildHistoryPage() {
        ScrollView scroll = new ScrollView(this);
        mHistoryContainer = new LinearLayout(this);
        mHistoryContainer.setOrientation(LinearLayout.VERTICAL);
        mHistoryContainer.setPadding(dp(16), dp(8), dp(16), dp(24));

        List<TaskStore.TaskRecord> records = TaskStore.loadHistory(this);
        if (records.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无执行记录");
            empty.setTextColor(TEXT_SECONDARY);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(48), 0, 0);
            mHistoryContainer.addView(empty);
        } else {
            for (TaskStore.TaskRecord r : records) {
                LinearLayout item = card();
                TextView title = new TextView(this);
                title.setText(r.prompt);
                title.setTextColor(TEXT_PRIMARY);
                title.setTextSize(14);
                title.setTypeface(Typeface.DEFAULT_BOLD);
                item.addView(title);

                TextView meta = new TextView(this);
                meta.setText(stateLabel(r.state) + " · " + r.steps + " 步 · "
                        + mDateFmt.format(new Date(r.createdAt)));
                meta.setTextColor(TEXT_SECONDARY);
                meta.setTextSize(12);
                meta.setPadding(0, dp(4), 0, 0);
                item.addView(meta);

                String preview = !r.completed.isEmpty() ? r.completed : r.unfinished;
                if (!preview.isEmpty()) {
                    TextView sub = new TextView(this);
                    sub.setText(preview);
                    sub.setTextColor(TEXT_SECONDARY);
                    sub.setTextSize(13);
                    sub.setMaxLines(2);
                    sub.setPadding(0, dp(6), 0, 0);
                    item.addView(sub);
                }

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(8), 0, 0);
                Button rerun = secondaryButton("填入重跑");
                rerun.setOnClickListener(v -> {
                    mPromptInput.setText(r.prompt);
                    switchTab(0);
                });
                Button del = secondaryButton("删除");
                del.setOnClickListener(v -> {
                    TaskStore.deleteHistory(this, r.id);
                    switchTab(1);
                });
                row.addView(rerun, weightedLp(1f, 0, dp(8)));
                row.addView(del, weightedLp(0.6f, 0, 0));
                item.addView(row);

                item.setOnClickListener(v -> showRecordDetail(r));
                mHistoryContainer.addView(item, cardLp());
            }
        }

        scroll.addView(mHistoryContainer);
        return scroll;
    }

    private View buildFavoritesPage() {
        ScrollView scroll = new ScrollView(this);
        mFavoritesContainer = new LinearLayout(this);
        mFavoritesContainer.setOrientation(LinearLayout.VERTICAL);
        mFavoritesContainer.setPadding(dp(16), dp(8), dp(16), dp(24));

        List<TaskStore.FavoriteRecord> favs = TaskStore.loadFavorites(this);
        if (favs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无收藏任务");
            empty.setTextColor(TEXT_SECONDARY);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(48), 0, 0);
            mFavoritesContainer.addView(empty);
        } else {
            for (TaskStore.FavoriteRecord f : favs) {
                LinearLayout item = card();
                TextView title = new TextView(this);
                title.setText(f.prompt);
                title.setTextColor(TEXT_PRIMARY);
                title.setTextSize(14);
                item.addView(title);

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(8), 0, 0);
                Button use = primaryButton("使用任务");
                use.setOnClickListener(v -> {
                    mPromptInput.setText(f.prompt);
                    switchTab(0);
                });
                Button del = secondaryButton("移除");
                del.setOnClickListener(v -> {
                    TaskStore.deleteFavorite(this, f.id);
                    switchTab(2);
                });
                row.addView(use, weightedLp(1f, 0, dp(8)));
                row.addView(del, weightedLp(0.6f, 0, 0));
                item.addView(row);

                mFavoritesContainer.addView(item, cardLp());
            }
        }
        scroll.addView(mFavoritesContainer);
        return scroll;
    }

    private View buildSettingsPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));

        LinearLayout modelCard = card();
        TextView hdr = new TextView(this);
        hdr.setText("视觉模型配置");
        hdr.setTextColor(TEXT_PRIMARY);
        hdr.setTextSize(15);
        hdr.setTypeface(Typeface.DEFAULT_BOLD);
        modelCard.addView(hdr);

        mEndpointInput = settingField("Chat Completions 接口地址（HTTPS）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        modelCard.addView(mEndpointInput, fieldLp());

        mModelInput = settingField("模型名称（需支持图文）", InputType.TYPE_CLASS_TEXT);
        modelCard.addView(mModelInput, fieldLp());

        mApiKeyInput = settingField("API 密钥（AES-GCM 加密保存，留空保留原密钥）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        modelCard.addView(mApiKeyInput, fieldLp());

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(12), 0, 0);

        Button saveBtn = primaryButton("保存配置");
        saveBtn.setOnClickListener(v -> {
            cancelConnectionCheck();
            try {
                TaskStore.saveModelConfig(this,
                        mEndpointInput.getText().toString(),
                        mModelInput.getText().toString(),
                        mApiKeyInput.getText().toString());
                mApiKeyInput.setText("");
                mCheckStatusText.setText("配置已保存（未检测）");
                mCheckStatusText.setTextColor(TEXT_SECONDARY);
                toast("已安全保存");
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

        // ComputerControl Diagnostics & Offline Self-Test Card
        LinearLayout diagCard = card();
        TextView diagHdr = new TextView(this);
        diagHdr.setText("Android 17 ComputerControl 底座");
        diagHdr.setTextColor(TEXT_PRIMARY);
        diagHdr.setTextSize(15);
        diagHdr.setTypeface(Typeface.DEFAULT_BOLD);
        diagCard.addView(diagHdr);

        mDiagText = new TextView(this);
        mDiagText.setTextColor(TEXT_SECONDARY);
        mDiagText.setTextSize(13);
        mDiagText.setPadding(0, dp(6), 0, dp(10));
        diagCard.addView(mDiagText);

        Button testOpenBtn = secondaryButton("免密钥试开「设置」隐藏屏（体验实时画面）");
        testOpenBtn.setOnClickListener(v -> {
            mPreviewExpanded = true;
            switchTab(0);
            AssistantService.openAppPreview(this, "com.android.settings");
        });
        diagCard.addView(testOpenBtn);
        body.addView(diagCard, cardLp());

        scroll.addView(body);
        return scroll;
    }

    private void refreshSettingsFields() {
        mEndpointInput.setText(TaskStore.getEndpoint(this));
        mModelInput.setText(TaskStore.getModel(this));
        mApiKeyInput.setHint(Credentials.hasKey(this)
                ? "API 密钥（已加密保存，留空不修改）"
                : "API 密钥（AES-GCM 加密保存）");
    }

    private void refreshDiagnostics() {
        boolean avail = ComputerControlDriver.isAvailable(this);
        String msg = "包名：" + getPackageName()
                + "\nComputerControl 版本：v" + VirtualDeviceManager.COMPUTER_CONTROL_VERSION
                + "\n底座状态：" + (avail ? "已就绪（系统平台签名直通）" : "不可用");
        if (mDiagText != null) {
            mDiagText.setText(msg);
        }
        if (mStatusPill != null && "idle".equals(AssistantService.currentState().state)) {
            mStatusPill.setText(avail ? "底座就绪" : "底座未就绪");
            mStatusPill.setTextColor(avail ? GREEN : RED);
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

        mCheckStatusText.setText("正在检测接口与图文 JSON 能力…");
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
        if (mStatusPill != null) {
            if ("idle".equals(s.state)) {
                boolean avail = ComputerControlDriver.isAvailable(this);
                mStatusPill.setText(avail ? "底座就绪" : "底座未就绪");
                mStatusPill.setTextColor(avail ? GREEN : RED);
            } else {
                mStatusPill.setText(stateLabel(s.state));
                mStatusPill.setTextColor("running".equals(s.state) ? ACCENT
                        : "completed".equals(s.state) ? GREEN
                        : ("blocked".equals(s.state) || "paused".equals(s.state)) ? AMBER : RED);
            }
        }

        if (mCurrentTab != 0 || mActiveSection == null) return;

        boolean showActive = !"idle".equals(s.state) || s.hasSession;
        mActiveSection.setVisibility(showActive ? View.VISIBLE : View.GONE);
        if (showActive) {
            mActiveTitle.setText(stateLabel(s.state)
                    + (s.currentApp.isEmpty() ? "" : " · " + s.currentApp));
            mActiveMeta.setText("当前动作：" + (s.currentAction.isEmpty() ? "—" : s.currentAction)
                    + (s.steps > 0 ? "  |  已执行 " + s.steps + " 步" : "")
                    + (s.displayId > 0 ? "  |  隐藏屏 #" + s.displayId : ""));

            mBtnTogglePreview.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);
            mBtnTogglePreview.setText(mPreviewExpanded ? "收起画面" : "实时画面");
            mBtnPause.setVisibility("running".equals(s.state) && s.hasSession ? View.VISIBLE : View.GONE);
            mBtnResume.setVisibility(("paused".equals(s.state) || "blocked".equals(s.state))
                    && s.hasSession && "task".equals(s.mode) ? View.VISIBLE : View.GONE);
            mBtnHandoff.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);
            mBtnDiscard.setVisibility(s.hasSession ? View.VISIBLE : View.GONE);

            if (s.stepLog.isEmpty()) {
                mStepLogText.setVisibility(View.GONE);
            } else {
                mStepLogText.setVisibility(View.VISIBLE);
                StringBuilder log = new StringBuilder();
                int start = Math.max(0, s.stepLog.size() - 6);
                for (int i = start; i < s.stepLog.size(); i++) {
                    if (log.length() > 0) log.append('\n');
                    log.append(s.stepLog.get(i));
                }
                mStepLogText.setText(log.toString());
            }
        }

        // InteractiveMirror preview / in-place intervention
        ComputerControlSession session = AssistantService.activeSession();
        boolean shouldShowMirror = session != null && (mPreviewExpanded || s.needsIntervention);
        mMirrorCard.setVisibility(shouldShowMirror ? View.VISIBLE : View.GONE);
        if (shouldShowMirror) {
            boolean interactive = s.needsIntervention
                    || "paused".equals(s.state) || "blocked".equals(s.state);
            mMirrorHint.setText(interactive
                    ? "原地介入模式：可直接在下方画面点击/输入，完成后点「继续执行」或「移到主屏接管」"
                    : "后台实时预览（只读）：主屏照常使用，不干扰音频与输入法");
            mMirrorHint.setTextColor(interactive ? AMBER : TEXT_SECONDARY);
            mMirrorView.attachSession(session, interactive);
        } else {
            mMirrorView.detach();
        }

        // Result card
        boolean hasResult = !s.completedText.isEmpty() || !s.unfinishedText.isEmpty();
        mResultCard.setVisibility(hasResult ? View.VISIBLE : View.GONE);
        if (hasResult) {
            mResultText.setVisibility(s.completedText.isEmpty() ? View.GONE : View.VISIBLE);
            mResultText.setText(s.completedText);
            mUnfinishedText.setVisibility(s.unfinishedText.isEmpty() ? View.GONE : View.VISIBLE);
            mUnfinishedText.setText(s.unfinishedText);
        }
    }

    private void showRecordDetail(TaskStore.TaskRecord r) {
        StringBuilder msg = new StringBuilder();
        msg.append("状态：").append(stateLabel(r.state)).append("（").append(r.steps).append(" 步）\n");
        msg.append("时间：").append(mDateFmt.format(new Date(r.createdAt))).append("\n");
        if (!r.completed.isEmpty()) msg.append("\n已完成：\n").append(r.completed).append("\n");
        if (!r.unfinished.isEmpty()) msg.append("\n待处理 / 原因：\n").append(r.unfinished);
        new AlertDialog.Builder(this)
                .setTitle(r.prompt)
                .setMessage(msg.toString().trim())
                .setPositiveButton("填入草稿", (d, w) -> {
                    mPromptInput.setText(r.prompt);
                    switchTab(0);
                })
                .setNegativeButton("关闭", null)
                .show();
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

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(roundRect(BG_CARD, BORDER, dp(16)));
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        return l;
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
        lp.topMargin = dp(10);
        return lp;
    }

    private LinearLayout.LayoutParams weightedLp(float weight, int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.leftMargin = left;
        lp.rightMargin = right;
        return lp;
    }

    private EditText settingField(String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(TEXT_SECONDARY);
        et.setTextColor(TEXT_PRIMARY);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setBackground(roundRect(BG_INPUT, BORDER, dp(10)));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setBackground(roundRect(ACCENT, ACCENT, dp(12)));
        b.setMinimumHeight(dp(42));
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(TEXT_PRIMARY);
        b.setTextSize(13);
        b.setBackground(roundRect(ACCENT_SOFT, BORDER, dp(12)));
        b.setMinimumHeight(dp(42));
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        return b;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(dp(1), stroke);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private GradientDrawable pill(int fill, int stroke) {
        return roundRect(fill, stroke, dp(99));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
