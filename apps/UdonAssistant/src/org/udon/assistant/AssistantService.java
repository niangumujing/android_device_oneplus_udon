package org.udon.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.companion.virtual.computercontrol.ComputerControlSession;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified foreground service powering org.udon.assistant:
 * - Background UI automation directly on Android 17 native ComputerControlSession
 * - Multi-turn conversation continuation (keeps conversation ID, context, memory & active session)
 * - Reliable synchronous unblock & reversible main-display handoff
 */
public final class AssistantService extends Service {
    private static final String TAG = "UdonAssistantService";
    private static final String CHANNEL_ID = "udon_assistant_tasks";
    private static final int NOTIFICATION_ID = 1001;
    private static final int STEP_BUDGET_PER_RUN = 60;

    static final String ACTION_START_TASK = "org.udon.assistant.ACTION_START_TASK";
    static final String ACTION_CHAT = "org.udon.assistant.ACTION_CHAT";
    static final String ACTION_CONTINUE = "org.udon.assistant.ACTION_CONTINUE";
    static final String ACTION_OPEN_APP = "org.udon.assistant.ACTION_OPEN_APP";
    static final String ACTION_COMMAND = "org.udon.assistant.ACTION_COMMAND";

    static final String EXTRA_PROMPT = "prompt";
    static final String EXTRA_PACKAGE = "package";
    static final String EXTRA_COMMAND = "command";
    static final String EXTRA_CONVERSATION_ID = "conversation_id";
    static final String EXTRA_TASK_MODE = "task_mode";

    static final class StateSnapshot {
        final String taskId;
        final String mode;
        final String prompt;
        final String state; // idle, running, paused, blocked, completed, handed_off, discarded, failed
        final String currentApp;
        final String currentAction;
        final String completedText;
        final String unfinishedText;
        final int steps;
        final int displayId;
        final boolean hasSession;
        final boolean needsIntervention;
        final boolean handedOffToMain;
        final List<String> stepLog;
        final List<TaskStore.Turn> turns;

        StateSnapshot(String taskId, String mode, String prompt, String state, String currentApp,
                String currentAction, String completedText, String unfinishedText, int steps,
                int displayId, boolean hasSession, boolean needsIntervention,
                boolean handedOffToMain, List<String> stepLog, List<TaskStore.Turn> turns) {
            this.taskId = taskId;
            this.mode = mode;
            this.prompt = prompt;
            this.state = state;
            this.currentApp = currentApp;
            this.currentAction = currentAction;
            this.completedText = completedText;
            this.unfinishedText = unfinishedText;
            this.steps = steps;
            this.displayId = displayId;
            this.hasSession = hasSession;
            this.needsIntervention = needsIntervention;
            this.handedOffToMain = handedOffToMain;
            this.stepLog = Collections.unmodifiableList(new ArrayList<>(stepLog));
            this.turns = Collections.unmodifiableList(new ArrayList<>(turns));
        }

        static StateSnapshot idle() {
            return new StateSnapshot("", "", "", "idle", "", "", "", "", 0, -1, false, false,
                    false, Collections.emptyList(), Collections.emptyList());
        }
    }

    interface StateListener {
        void onStateChanged(StateSnapshot snapshot);
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static volatile AssistantService sInstance;
    private static volatile StateSnapshot sLastSnapshot = StateSnapshot.idle();
    private static volatile StateListener sListener;

    static void setListener(StateListener listener) {
        sListener = listener;
        StateSnapshot snap = sLastSnapshot;
        if (listener != null) {
            MAIN_HANDLER.post(() -> listener.onStateChanged(snap));
        }
    }

    static StateSnapshot currentState() {
        return sLastSnapshot;
    }

    static ComputerControlSession activeSession() {
        AssistantService svc = sInstance;
        return svc == null ? null : svc.mDriver.getActiveSession();
    }

    static void startTask(Context context, String prompt) {
        Intent i = new Intent(context, AssistantService.class)
                .setAction(ACTION_START_TASK)
                .putExtra(EXTRA_PROMPT, prompt);
        context.startForegroundService(i);
    }

    static void startChat(Context context, String prompt) {
        Intent i = new Intent(context, AssistantService.class)
                .setAction(ACTION_CHAT)
                .putExtra(EXTRA_PROMPT, prompt);
        context.startForegroundService(i);
    }

    static void continueConversation(Context context, String conversationId, String prompt,
            boolean taskMode) {
        Intent i = new Intent(context, AssistantService.class)
                .setAction(ACTION_CONTINUE)
                .putExtra(EXTRA_CONVERSATION_ID, conversationId)
                .putExtra(EXTRA_PROMPT, prompt)
                .putExtra(EXTRA_TASK_MODE, taskMode);
        context.startForegroundService(i);
    }

    static void openAppPreview(Context context, String packageName) {
        Intent i = new Intent(context, AssistantService.class)
                .setAction(ACTION_OPEN_APP)
                .putExtra(EXTRA_PACKAGE, packageName);
        context.startForegroundService(i);
    }

    static void sendCommand(Context context, String command) {
        Intent i = new Intent(context, AssistantService.class)
                .setAction(ACTION_COMMAND)
                .putExtra(EXTRA_COMMAND, command);
        if ("resume".equals(command)) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    private ComputerControlDriver mDriver;
    private final ModelClient mModel = new ModelClient();
    private final ExecutorService mWork = Executors.newSingleThreadExecutor();
    private final AtomicLong mGeneration = new AtomicLong();

    private volatile String mTaskId = "";
    private volatile String mMode = "task";
    private volatile String mPrompt = "";
    private volatile String mState = "idle";
    private volatile String mCurrentApp = "";
    private volatile String mCurrentAction = "";
    private volatile String mCompletedText = "";
    private volatile String mUnfinishedText = "";
    private volatile int mSteps = 0;
    private volatile boolean mNeedsIntervention = false;
    private volatile long mCreatedAt = 0L;
    private volatile int mLastStartId = -1;
    private volatile String mMemory = "";
    private volatile String mLastPackage = "";
    private volatile String mResumeNote = "";

    private final List<String> mStepLog = Collections.synchronizedList(new ArrayList<>());
    private final List<TaskStore.Turn> mTurns = Collections.synchronizedList(new ArrayList<>());
    private final Object mHistoryLock = new Object();
    private JSONArray mActionHistory = new JSONArray();

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "紫霄助手后台任务", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);

        mDriver = new ComputerControlDriver(this);
        mDriver.setLifecycleListener(new ComputerControlDriver.LifecycleListener() {
            @Override
            public void onSessionActive() {
                if ("running".equals(mState)) {
                    mNeedsIntervention = false;
                }
                publishState();
            }

            @Override
            public void onSessionBlocked(int reason, String blockingPackage) {
                if ("running".equals(mState)) {
                    mGeneration.incrementAndGet();
                    mModel.cancel();
                    mState = "blocked";
                    mNeedsIntervention = true;
                    mUnfinishedText = ComputerControlDriver.explainBlockReason(
                            reason, blockingPackage);
                    mCurrentAction = "等待本人介入";
                    saveCurrentToHistory();
                    updateNotification("需要本人介入", mUnfinishedText);
                    publishState();
                }
            }

            @Override
            public void onSessionClosed(int closeReason) {
                Log.i(TAG, "Task CLOSED reason=" + closeReason + " state=" + mState);
                if ("running".equals(mState) || "paused".equals(mState) || "blocked".equals(mState)) {
                    mGeneration.incrementAndGet();
                    mModel.cancel();
                    if (closeReason == ComputerControlSession.CLOSE_REASON_USER_INITIATED) {
                        mState = "discarded";
                        mUnfinishedText = "会话已由用户关闭";
                    } else if (closeReason == ComputerControlSession.CLOSE_REASON_SESSION_TIMED_OUT) {
                        mState = "failed";
                        mUnfinishedText = "后台会话超时已自动关闭";
                    } else if (closeReason == ComputerControlSession.CLOSE_REASON_SESSION_EMPTY) {
                        mState = "failed";
                        mUnfinishedText = "后台应用已退出，会话自动关闭";
                    } else if (!"handed_off".equals(mState) && !"discarded".equals(mState)) {
                        mState = "completed".equals(mState) ? "completed" : "discarded";
                    }
                    mNeedsIntervention = false;
                    saveCurrentToHistory();
                    publishState();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                }
            }
        });

        startForeground(NOTIFICATION_ID, buildNotification("紫霄助手", "准备就绪"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        mLastStartId = startId;
        if (intent == null || intent.getAction() == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        String cmdExtra = ACTION_COMMAND.equals(action) ? intent.getStringExtra(EXTRA_COMMAND) : null;
        if (ACTION_START_TASK.equals(action) || ACTION_CHAT.equals(action)
                || ACTION_OPEN_APP.equals(action) || ACTION_CONTINUE.equals(action)
                || "resume".equals(cmdExtra)) {
            startForeground(NOTIFICATION_ID, buildNotification("紫霄助手", "正在准备任务…"));
        }

        if (ACTION_START_TASK.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            String prompt = intent.getStringExtra(EXTRA_PROMPT);
            beginRecord("task", prompt == null ? "" : prompt.trim());
            mWork.submit(() -> runTask(run, mPrompt));
        } else if (ACTION_CHAT.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            String prompt = intent.getStringExtra(EXTRA_PROMPT);
            beginRecord("chat", prompt == null ? "" : prompt.trim());
            mWork.submit(() -> runChat(run, mPrompt));
        } else if (ACTION_CONTINUE.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            String convId = intent.getStringExtra(EXTRA_CONVERSATION_ID);
            String prompt = intent.getStringExtra(EXTRA_PROMPT);
            boolean taskMode = intent.getBooleanExtra(EXTRA_TASK_MODE, true);
            String cleanPrompt = prompt == null ? "" : prompt.trim();
            boolean loaded = prepareContinueRecord(convId, cleanPrompt, taskMode);
            if (!loaded) {
                beginRecord(taskMode ? "task" : "chat", cleanPrompt);
                if (taskMode) {
                    mWork.submit(() -> runTask(run, mPrompt));
                } else {
                    mWork.submit(() -> runChat(run, mPrompt));
                }
            } else if (taskMode) {
                String note = "用户在当前对话中发出后续指示：「" + cleanPrompt
                        + "」。若用户刚刚完成了手动操控/介入，请直接观察当前最新画面，结合原始目标与已收集笔记继续完成尚未完成的部分，不要重复已完成的步骤。";
                mWork.submit(() -> resumeTaskOnWorker(run, note, cleanPrompt));
            } else {
                mWork.submit(() -> runChat(run, cleanPrompt));
            }
        } else if (ACTION_OPEN_APP.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            String pkg = intent.getStringExtra(EXTRA_PACKAGE);
            String resolved = AppScope.resolveFirstPackage(this, pkg);
            beginRecord("open", "后台试开：" + AppScope.labelFor(this, resolved));
            mWork.submit(() -> runOpenAppPreview(run, resolved));
        } else if (ACTION_COMMAND.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            if ("resume".equals(cmdExtra)) {
                mState = "running";
                mNeedsIntervention = false;
                mUnfinishedText = "";
                mCurrentAction = "正在继续执行…";
                saveCurrentToHistory();
                updateNotification("AI 正在后台执行", mCurrentApp);
                publishState();
                mWork.submit(() -> resumeTaskOnWorker(
                        run,
                        "用户已完成手动操控/介入并点击了「继续执行」。当前画面为最新状态，请结合原始目标与已收集笔记直接继续完成尚未完成的部分。",
                        ""));
            } else {
                new Thread(() -> handleCommand(cmdExtra, run), "udon-assistant-cmd").start();
            }
        }
        return START_NOT_STICKY;
    }

    private void beginRecord(String mode, String prompt) {
        mTaskId = UUID.randomUUID().toString();
        mMode = mode;
        mPrompt = prompt;
        mState = "running";
        mCurrentApp = "";
        mCurrentAction = "准备执行";
        mCompletedText = "";
        mUnfinishedText = "";
        mSteps = 0;
        mNeedsIntervention = false;
        mCreatedAt = System.currentTimeMillis();
        mMemory = "";
        mLastPackage = "";
        mResumeNote = "";
        mStepLog.clear();
        synchronized (mTurns) {
            mTurns.clear();
            if (!prompt.isEmpty()) {
                mTurns.add(TaskStore.Turn.user(prompt, mCreatedAt));
            }
        }
        synchronized (mHistoryLock) {
            mActionHistory = new JSONArray();
        }
        saveCurrentToHistory();
        updateNotification("正在准备", prompt);
        publishState();
    }

    /**
     * Continues an existing conversation in-place (keeping its taskId, original goal,
     * turn history, memory, and active ComputerControlSession when still attached).
     */
    private boolean prepareContinueRecord(String convId, String followUp, boolean taskMode) {
        if (convId == null || convId.isEmpty() || followUp.isEmpty()) {
            return false;
        }
        long now = System.currentTimeMillis();
        boolean sameLive = convId.equals(mTaskId) && !mTaskId.isEmpty();
        if (sameLive) {
            commitCurrentAssistantTurnLocked(now);
            synchronized (mTurns) {
                mTurns.add(TaskStore.Turn.user(followUp, now));
            }
            if (taskMode) {
                mMode = "task";
            } else if (!mDriver.hasSession()) {
                mMode = "chat";
            }
            mState = "running";
            mNeedsIntervention = false;
            mCompletedText = "";
            mUnfinishedText = "";
            mCurrentAction = taskMode ? "正在继续执行…" : "思考中…";
            mStepLog.clear();
            saveCurrentToHistory();
            updateNotification(taskMode ? "AI 正在继续执行" : "正在思考", followUp);
            publishState();
            return true;
        }

        // Loading a historical conversation from TaskStore to continue in the SAME conversation.
        TaskStore.TaskRecord rec = TaskStore.findHistory(this, convId);
        if (rec == null) {
            return false;
        }
        if (mDriver.hasSession()) {
            mDriver.closeSession();
        }
        mTaskId = rec.id;
        mMode = taskMode ? "task" : "chat";
        mPrompt = rec.prompt;
        mCreatedAt = rec.createdAt;
        mSteps = rec.steps;
        mCurrentApp = rec.currentApp;
        mMemory = rec.memory;
        mLastPackage = rec.lastPackage;
        mResumeNote = "";
        mState = "running";
        mNeedsIntervention = false;
        mCompletedText = "";
        mUnfinishedText = "";
        mCurrentAction = taskMode ? "正在恢复任务…" : "思考中…";
        mStepLog.clear();
        synchronized (mTurns) {
            mTurns.clear();
            mTurns.addAll(rec.turns);
            mTurns.add(TaskStore.Turn.user(followUp, now));
        }
        synchronized (mHistoryLock) {
            mActionHistory = new JSONArray();
        }
        saveCurrentToHistory();
        updateNotification(taskMode ? "正在恢复任务" : "正在思考", followUp);
        publishState();
        return true;
    }

    private void commitCurrentAssistantTurnLocked(long timestamp) {
        synchronized (mTurns) {
            if (mTurns.isEmpty()) return;
            TaskStore.Turn last = mTurns.get(mTurns.size() - 1);
            if (!"user".equals(last.role)) return;
            String summary = buildAssistantTurnSummary();
            mTurns.add(TaskStore.Turn.assistant(summary, mState, mCurrentApp, mSteps, timestamp));
        }
    }

    private String buildAssistantTurnSummary() {
        StringBuilder sb = new StringBuilder();
        if (!mCompletedText.isEmpty()) {
            sb.append(mCompletedText);
        }
        if (!mUnfinishedText.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(mUnfinishedText);
        }
        if (sb.length() == 0 && !mCurrentAction.isEmpty()) {
            sb.append(mCurrentAction);
        }
        return sb.toString();
    }

    private void runChat(long run, String prompt) {
        try {
            if (prompt.isEmpty()) throw new IllegalArgumentException("请输入问题或任务");
            String endpoint = TaskStore.getEndpoint(this);
            String modelName = TaskStore.getModel(this);
            String key = Credentials.load(this);
            mCurrentAction = "思考中…";
            updateNotification("正在思考", prompt);
            publishState();

            List<TaskStore.Turn> turnsCopy;
            synchronized (mTurns) {
                turnsCopy = new ArrayList<>(mTurns);
            }
            String reply = mModel.chatReply(endpoint, modelName, key, prompt, turnsCopy);
            if (mGeneration.get() != run) return;
            mState = "completed";
            mCompletedText = reply;
            mCurrentAction = "回答完成";
            saveCurrentToHistory();
            publishState();
            stopForegroundIfIdle(run);
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            markFailed(run, explainError(e.getMessage()));
        }
    }

    private void runOpenAppPreview(long run, String pkg) {
        try {
            if (pkg.isEmpty()) throw new IllegalArgumentException("未找到可启动的应用");
            mLastPackage = pkg;
            mCurrentApp = AppScope.labelFor(this, pkg);
            mCurrentAction = "正在隐藏屏打开 " + mCurrentApp;
            updateNotification("正在后台打开应用", mCurrentApp);
            publishState();

            mDriver.openSession(pkg);
            if (mGeneration.get() != run) {
                mDriver.closeSession();
                return;
            }
            // Pause immediately so the user can interact inside MirrorView or hand off to main screen.
            mDriver.pauseForUserIntervention();
            mState = "paused";
            mNeedsIntervention = true;
            mCompletedText = "已在独立隐藏屏打开「" + mCurrentApp + "」（displayId="
                    + mDriver.getDisplayId() + "）。可直接在此画面体验原地触控，或点击「移到主屏接管」。";
            mUnfinishedText = "";
            mCurrentAction = "后台画面已就绪";
            saveCurrentToHistory();
            updateNotification("后台画面已就绪", mCurrentApp);
            publishState();
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            markFailed(run, explainError(e.getMessage()));
        }
    }

    private void runTask(long run, String taskPrompt) {
        try {
            if (taskPrompt.isEmpty()) throw new IllegalArgumentException("请输入要执行的任务");
            String endpoint = TaskStore.getEndpoint(this);
            String modelName = TaskStore.getModel(this);
            ModelClient.validate(endpoint, modelName);
            Credentials.load(this);

            String firstPkg = AppScope.resolveFirstPackage(this, taskPrompt);
            if (firstPkg.isEmpty()) throw new IllegalArgumentException("未找到可启动的应用");

            Log.i(TAG, "Starting task firstPkg=" + firstPkg + " prompt=" + clip(taskPrompt, 120));
            mLastPackage = firstPkg;
            mCurrentApp = AppScope.labelFor(this, firstPkg);
            mCurrentAction = "正在启动独立后台工作区…";
            updateNotification("正在启动后台任务", mCurrentApp);
            publishState();

            mDriver.openSession(firstPkg);
            if (mGeneration.get() != run) {
                mDriver.pauseForUserIntervention();
                return;
            }
            executeLoop(run);
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            markFailed(run, explainError(e.getMessage()));
        }
    }

    /**
     * Resumes the active ComputerControlSession synchronously (waiting for onActive()),
     * or reopens a session in the same conversation if the previous session was already closed.
     */
    private void resumeTaskOnWorker(long run, String resumeNote, String latestUserText) {
        try {
            if (mGeneration.get() != run) return;
            String endpoint = TaskStore.getEndpoint(this);
            String modelName = TaskStore.getModel(this);
            ModelClient.validate(endpoint, modelName);
            Credentials.load(this);

            mResumeNote = resumeNote == null ? "" : resumeNote;
            mMode = "task";
            mState = "running";
            mNeedsIntervention = false;
            mUnfinishedText = "";
            mCurrentAction = "正在恢复后台工作区…";
            publishState();

            if (mDriver.hasSession()) {
                Log.i(TAG, "Resuming existing session taskId=" + mTaskId
                        + " handedOff=" + mDriver.isHandedOffToMain()
                        + " latestUser=" + clip(latestUserText, 80));
                boolean becameActive = mDriver.resumeFromUserIntervention(3500);
                if (mGeneration.get() != run) return;

                if (!becameActive) {
                    if (mDriver.hasSession() && mDriver.isBlocked()) {
                        String reason = ComputerControlDriver.explainBlockReason(
                                mDriver.getBlockReason(), mDriver.getBlockingPackage());
                        mState = "blocked";
                        mNeedsIntervention = true;
                        mCurrentAction = "仍需本人完成当前页面";
                        mUnfinishedText = reason + "（完成后请先离开该受限页面再点继续）";
                        saveCurrentToHistory();
                        updateNotification("需要本人介入", mUnfinishedText);
                        publishState();
                        return;
                    }
                    // Session closed or became unusable during resume: fall through to reopen.
                } else {
                    // If the user dismissed the app while it was on main display, re-launch cleanly.
                    if (!mDriver.hasVisibleWindows()) {
                        String pkg = resolveResumePackage(latestUserText);
                        if (!pkg.isEmpty()) {
                            Log.i(TAG, "No visible windows after resume; relaunching " + pkg);
                            mDriver.launchPackage(pkg);
                        }
                    }
                    if (mGeneration.get() != run) return;
                    executeLoop(run);
                    return;
                }
            }

            // No active session left (closed / timed out / continuing from history): reopen cleanly.
            String reopenPkg = resolveResumePackage(latestUserText);
            if (reopenPkg.isEmpty()) throw new IllegalArgumentException("未找到可启动的应用");
            Log.i(TAG, "Reopening session for conversation taskId=" + mTaskId
                    + " pkg=" + reopenPkg + " goal=" + clip(mPrompt, 100));
            mLastPackage = reopenPkg;
            mCurrentApp = AppScope.labelFor(this, reopenPkg);
            mCurrentAction = "正在重新打开 " + mCurrentApp + "…";
            updateNotification("正在恢复后台任务", mCurrentApp);
            publishState();

            mDriver.openSession(reopenPkg);
            if (mGeneration.get() != run) {
                mDriver.pauseForUserIntervention();
                return;
            }
            executeLoop(run);
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            markFailed(run, explainError(e.getMessage()));
        }
    }

    private String resolveResumePackage(String latestUserText) {
        String explicit = AppScope.suggestPackage(this, latestUserText);
        if (!explicit.isEmpty()) return explicit;
        if (mLastPackage != null && !mLastPackage.isEmpty()
                && AppScope.launchers(this).containsKey(mLastPackage)) {
            return mLastPackage;
        }
        String combined = mPrompt + (latestUserText == null || latestUserText.isEmpty()
                ? "" : " " + latestUserText);
        return AppScope.resolveFirstPackage(this, combined);
    }

    private String buildEffectiveTaskPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append(mPrompt);
        List<String> followUps = new ArrayList<>();
        synchronized (mTurns) {
            boolean skippedFirst = false;
            for (TaskStore.Turn t : mTurns) {
                if (!"user".equals(t.role) || t.text.isEmpty()) continue;
                if (!skippedFirst && t.text.equals(mPrompt)) {
                    skippedFirst = true;
                    continue;
                }
                followUps.add(t.text);
            }
        }
        if (!followUps.isEmpty()) {
            sb.append("\n\n【同一对话中用户的后续指示】");
            int start = Math.max(0, followUps.size() - 6);
            for (int i = start; i < followUps.size(); i++) {
                sb.append('\n').append(i - start + 1).append(". ").append(followUps.get(i));
            }
        }
        if (mResumeNote != null && !mResumeNote.isEmpty()) {
            sb.append("\n\n【当前状态提示】\n").append(mResumeNote);
        }
        return sb.toString();
    }

    private void executeLoop(long run) {
        final int stepLimit = mSteps + STEP_BUDGET_PER_RUN;
        long deadline = SystemClock.elapsedRealtime() + 10 * 60_000L;
        List<String> recentSigs = new ArrayList<>();
        String lastScreenFp = "";
        String lastOp = "";
        int rejected = 0;
        int handoffChecks = 0;
        int emptyTransitions = 0;
        String recoveryHint = "";

        try {
            String endpoint = TaskStore.getEndpoint(this);
            String modelName = TaskStore.getModel(this);
            String key = Credentials.load(this);

            while (mGeneration.get() == run && mSteps < stepLimit
                    && SystemClock.elapsedRealtime() < deadline) {
                if (!mDriver.isActive()) {
                    if (mDriver.isBlocked()) {
                        if ("running".equals(mState)) {
                            mState = "blocked";
                            mNeedsIntervention = true;
                            mCurrentAction = "等待本人介入";
                            mUnfinishedText = ComputerControlDriver.explainBlockReason(
                                    mDriver.getBlockReason(), mDriver.getBlockingPackage());
                            saveCurrentToHistory();
                            updateNotification("需要本人介入", mUnfinishedText);
                            publishState();
                        }
                        return;
                    }
                    throw new IllegalStateException("session_not_active");
                }

                JSONObject observation = mDriver.observe(true);
                if (mGeneration.get() != run) return;

                String pkg = observation.optString("package", "");
                if (!pkg.isEmpty()) {
                    mLastPackage = pkg;
                    mCurrentApp = AppScope.labelFor(this, pkg);
                }

                JSONArray nodes = observation.optJSONArray("nodes");
                if (pkg.isEmpty() && (nodes == null || nodes.length() == 0)
                        && emptyTransitions++ < 5) {
                    SystemClock.sleep(400);
                    continue;
                }
                emptyTransitions = 0;

                String screenFp = screenFingerprint(pkg, nodes);
                if (recoveryHint.isEmpty() && !lastScreenFp.isEmpty()
                        && screenFp.equals(lastScreenFp)
                        && ("tap".equals(lastOp) || "scroll".equals(lastOp)
                                || "swipe".equals(lastOp))) {
                    recoveryHint = "上一步操作后页面内容没有明显变化，请尝试其他控件、使用坐标点击、滚动查找或返回，避免重复无效点击。";
                }

                observation.put("installedPackages", AppScope.packages(this));
                observation.put("availableApplications", AppScope.labels(this));
                if (!recoveryHint.isEmpty()) {
                    observation.put("recoveryHint", recoveryHint);
                }

                mCurrentAction = "分析当前页面（第 " + (mSteps + 1) + " 步）";
                updateNotification("AI 正在后台执行", mCurrentApp + " · " + mCurrentAction);
                publishState();

                String effectiveTask = buildEffectiveTaskPrompt();
                JSONArray historyCopy;
                synchronized (mHistoryLock) {
                    historyCopy = new JSONArray(mActionHistory.toString());
                }
                JSONObject action = mModel.nextAction(
                        endpoint, modelName, key, effectiveTask, observation, historyCopy,
                        mMemory, mSteps + 1, stepLimit);
                if (mGeneration.get() != run) return;

                String memUpdate = action.optString("memory", "").trim();
                if (!memUpdate.isEmpty()) {
                    mMemory = clip(memUpdate, 800);
                }

                String op = action.getString("op");
                String invalid = ActionPolicy.invalidTarget(action, observation);
                if ("done".equals(op)
                        && (ActionPolicy.installTask(effectiveTask)
                                || action.has("installed_packages"))
                        && !ActionPolicy.verifiedInstall(action,
                                observation.getJSONArray("installedPackages"))) {
                    invalid = "installation_not_verified";
                }
                if (!invalid.isEmpty()) {
                    Log.w(TAG, "Step " + (mSteps + 1) + " rejected target: " + invalid
                            + " op=" + op + " pkg=" + pkg);
                    if (++rejected > 3) throw new IllegalStateException("recognition_failed");
                    recoveryHint = "installation_not_verified".equals(invalid)
                            ? "下载不等于安装完成，请完成安装确认并在 installed_packages 中核实。"
                            : "上次目标节点已失效或不可输入，请重新选择当前 nodes 中的合法 ID 或使用坐标。";
                    mCurrentAction = "页面变化，重新识别中…";
                    publishState();
                    continue;
                }

                if ("done".equals(op)) {
                    mDriver.pauseForUserIntervention();
                    mState = "completed";
                    mNeedsIntervention = false;
                    mCompletedText = action.optString("summary", "任务已完成");
                    mUnfinishedText = "";
                    mCurrentAction = "任务完成";
                    mResumeNote = "";
                    Log.i(TAG, "Task DONE in " + mSteps + " steps: " + clip(mCompletedText, 300));
                    saveCurrentToHistory();
                    updateNotification("后台任务已完成", mCompletedText);
                    publishState();
                    return;
                }

                if ("need_user".equals(op)) {
                    String reason = action.optString("summary", "需要本人确认当前页面");
                    if (!ActionPolicy.personalVerification(reason) && handoffChecks++ < 1) {
                        recoveryHint = "请再次确认当前页面是否可继续自动操作，仅在登录/密码/验证码/支付/人脸等本人操作时才返回 need_user。";
                        continue;
                    }
                    mDriver.pauseForUserIntervention();
                    mState = "blocked";
                    mNeedsIntervention = true;
                    mUnfinishedText = reason;
                    mCurrentAction = "等待本人介入";
                    Log.i(TAG, "Task NEED_USER at step " + mSteps + ": " + clip(reason, 200));
                    saveCurrentToHistory();
                    updateNotification("需要本人介入", reason);
                    publishState();
                    return;
                }

                String stepDesc = ActionPolicy.describeAction(action, observation);
                mCurrentAction = stepDesc;
                publishState();

                JSONObject actResult;
                try {
                    actResult = mDriver.act(observation.getLong("epoch"), action);
                } catch (Exception err) {
                    if (mGeneration.get() != run) return;
                    if ("password_requires_handoff".equals(err.getMessage())) {
                        mDriver.pauseForUserIntervention();
                        mState = "blocked";
                        mNeedsIntervention = true;
                        mUnfinishedText = "检测到密码输入框，请直接在下方画面或转主屏手动输入后继续";
                        mCurrentAction = "密码输入需本人介入";
                        saveCurrentToHistory();
                        updateNotification("密码输入需本人介入", mUnfinishedText);
                        publishState();
                        return;
                    }
                    if (!ActionPolicy.rejectedBeforeInput(err.getMessage()) || ++rejected > 3) {
                        throw err;
                    }
                    recoveryHint = "页面已刷新，请根据最新画面继续。";
                    SystemClock.sleep(350);
                    continue;
                }

                rejected = 0;
                handoffChecks = 0;
                recoveryHint = "";
                lastScreenFp = screenFp;
                lastOp = op;
                mSteps++;
                Log.i(TAG, "Step " + mSteps + "/" + stepLimit + " pkg=" + pkg
                        + " nodes=" + (nodes == null ? 0 : nodes.length())
                        + " op=" + op
                        + " desc=" + stepDesc + " via=" + actResult.optString("via", "")
                        + (mMemory.isEmpty() ? "" : " mem=" + clip(mMemory, 120)));

                String sig = op + "|" + pkg + "|" + stepDesc;
                recentSigs.add(sig);
                if (recentSigs.size() > 6) recentSigs.remove(0);
                if (isLooping(recentSigs)) {
                    recoveryHint = "检测到你正在重复相同操作或反复来回切换页面。请结合已收集笔记(memory)直接推进尚未完成的子任务；若所需信息已全部拿到，请立即返回 done 汇总结果。";
                }

                mStepLog.add(mSteps + ". [" + (mCurrentApp.isEmpty() ? "系统" : mCurrentApp)
                        + "] " + stepDesc);
                synchronized (mHistoryLock) {
                    if (mActionHistory.length() >= 12) mActionHistory.remove(0);
                    mActionHistory.put(ActionPolicy.record(action, actResult, observation));
                }
                saveCurrentToHistory();
                publishState();

                // Wait for Android 17 AccessibilityDisplayProxy stability signal instead of blind sleep
                mDriver.waitForStability("launch".equals(op) ? 2000 : 900);
            }

            if (mGeneration.get() == run) {
                mDriver.pauseForUserIntervention();
                mState = "paused";
                mNeedsIntervention = true;
                mUnfinishedText = "已达到本轮步数或时长上限，可点击「继续执行」继续推进，或直接接管当前页面";
                mCurrentAction = "已暂停";
                Log.w(TAG, "Task PAUSED at limit steps=" + mSteps + " mem=" + clip(mMemory, 160));
                saveCurrentToHistory();
                updateNotification("任务已暂停", mUnfinishedText);
                publishState();
            }
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            if (mDriver.isBlocked()) {
                if ("running".equals(mState)) {
                    mState = "blocked";
                    mNeedsIntervention = true;
                    mCurrentAction = "等待本人介入";
                    mUnfinishedText = ComputerControlDriver.explainBlockReason(
                            mDriver.getBlockReason(), mDriver.getBlockingPackage());
                    saveCurrentToHistory();
                    updateNotification("需要本人介入", mUnfinishedText);
                    publishState();
                }
                return;
            }
            markFailed(run, explainError(e.getMessage()));
        }
    }

    private static String screenFingerprint(String pkg, JSONArray nodes) {
        StringBuilder sb = new StringBuilder(pkg == null ? "" : pkg).append('|');
        if (nodes == null) return sb.append('0').toString();
        sb.append(nodes.length());
        int limit = Math.min(12, nodes.length());
        for (int i = 0; i < limit; i++) {
            JSONArray row = nodes.optJSONArray(i);
            if (row == null) continue;
            sb.append('|').append(row.optString(2, "")).append('#').append(row.optString(3, ""));
        }
        return sb.toString();
    }

    private static boolean isLooping(List<String> sigs) {
        int n = sigs.size();
        if (n < 3) return false;
        String last = sigs.get(n - 1);
        int sameCount = 0;
        for (int i = Math.max(0, n - 4); i < n; i++) {
            if (last.equals(sigs.get(i))) sameCount++;
        }
        if (sameCount >= 3) return true;
        if (n >= 4 && last.equals(sigs.get(n - 3))
                && sigs.get(n - 2).equals(sigs.get(n - 4))) {
            return true;
        }
        return false;
    }

    private static String clip(String s, int maxLen) {
        if (s == null) return "";
        String clean = s.replace('\n', ' ').trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen) + "…";
    }

    private void handleCommand(String cmd, long run) {
        if (cmd == null) return;
        try {
            switch (cmd) {
                case "pause":
                case "intervene":
                    if (mDriver.hasSession()) {
                        mDriver.pauseForUserIntervention();
                    }
                    mState = "paused";
                    mNeedsIntervention = true;
                    mCurrentAction = "等待本人介入";
                    if (mUnfinishedText.isEmpty()) {
                        mUnfinishedText = "已暂停，可直接在实时画面操作，完成后点击「继续执行」或发消息继续";
                    }
                    saveCurrentToHistory();
                    updateNotification("任务已暂停", mCurrentApp);
                    publishState();
                    break;
                case "handoff": {
                    boolean keepResumable = "task".equals(mMode)
                            && !"completed".equals(mState)
                            && mDriver.hasSession();
                    if (keepResumable) {
                        int movedTaskId = mDriver.handOverTopTaskKeepSession();
                        if (movedTaskId > 0) {
                            mState = "paused";
                            mNeedsIntervention = true;
                            mCurrentAction = "已临时移至主屏操作";
                            mUnfinishedText = "应用已无缝移至主屏。完成操控后返回紫霄助手点击「继续执行」或直接发消息即可拉回后台继续；不再需要 AI 继续可点「结束」。";
                            saveCurrentToHistory();
                            updateNotification("已移至主屏（可拉回继续）",
                                    mCurrentApp + " · 操控完可点「继续执行」");
                            publishState();
                            break;
                        }
                    }
                    mState = "handed_off";
                    mNeedsIntervention = false;
                    mCurrentAction = "已移交到主屏";
                    if (mCompletedText.isEmpty()) {
                        mCompletedText = "当前任务已无缝移交到主屏继续操作";
                    }
                    saveCurrentToHistory();
                    mDriver.handOverToMainDisplay();
                    publishState();
                    stopForegroundIfIdle(run);
                    break;
                }
                case "discard":
                    mState = "discarded";
                    mNeedsIntervention = false;
                    mCurrentAction = "已结束";
                    saveCurrentToHistory();
                    mDriver.closeSession();
                    publishState();
                    stopForegroundIfIdle(run);
                    break;
                default:
                    Log.w(TAG, "Unknown command: " + cmd);
            }
        } catch (Exception e) {
            markFailed(run, explainError(e.getMessage()));
        }
    }

    private void markFailed(long run, String reason) {
        Log.e(TAG, "Task FAILED: " + reason);
        if (mDriver.hasSession()) {
            mDriver.pauseForUserIntervention();
        }
        mState = "failed";
        mNeedsIntervention = mDriver.hasSession();
        mUnfinishedText = reason;
        mCurrentAction = "执行停止";
        saveCurrentToHistory();
        publishState();
        if (!mDriver.hasSession()) {
            stopForegroundIfIdle(run);
        } else {
            updateNotification("任务已停止", reason);
        }
    }

    private void stopForegroundIfIdle(long run) {
        if (mGeneration.get() == run && !mDriver.hasSession()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            int sid = mLastStartId;
            if (sid >= 0) {
                stopSelfResult(sid);
            }
        }
    }

    private void saveCurrentToHistory() {
        if (mTaskId.isEmpty()) return;
        List<TaskStore.Turn> savedTurns;
        synchronized (mTurns) {
            savedTurns = new ArrayList<>(mTurns);
        }
        if (!savedTurns.isEmpty() && "user".equals(savedTurns.get(savedTurns.size() - 1).role)) {
            savedTurns.add(TaskStore.Turn.assistant(
                    buildAssistantTurnSummary(), mState, mCurrentApp, mSteps,
                    System.currentTimeMillis()));
        }
        TaskStore.upsertHistory(this, new TaskStore.TaskRecord(
                mTaskId, mMode, mPrompt, mState, mCurrentApp,
                mCompletedText, mUnfinishedText, mSteps, mCreatedAt,
                mLastPackage, mMemory, savedTurns));
    }

    private void publishState() {
        List<TaskStore.Turn> turnsCopy;
        synchronized (mTurns) {
            turnsCopy = new ArrayList<>(mTurns);
        }
        StateSnapshot snap = new StateSnapshot(
                mTaskId, mMode, mPrompt, mState, mCurrentApp, mCurrentAction,
                mCompletedText, mUnfinishedText, mSteps, mDriver.getDisplayId(),
                mDriver.hasSession(), mNeedsIntervention, mDriver.isHandedOffToMain(),
                mStepLog, turnsCopy);
        sLastSnapshot = snap;
        StateListener l = sListener;
        if (l != null) {
            MAIN_HANDLER.post(() -> l.onStateChanged(snap));
        }
    }

    private void updateNotification(String title, String content) {
        Notification n = buildNotification(title, content);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, n);
    }

    private Notification buildNotification(String title, String content) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_assistant)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(new Notification.BigTextStyle().bigText(content))
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .setOngoing("running".equals(mState) || mDriver.hasSession());

        if ("running".equals(mState)) {
            b.addAction(new Notification.Action.Builder(null, "暂停",
                    commandPendingIntent("pause", 1, false)).build());
        }
        if (mDriver.hasSession()
                && ("paused".equals(mState) || "blocked".equals(mState) || "failed".equals(mState))
                && "task".equals(mMode)) {
            b.addAction(new Notification.Action.Builder(null, "继续执行",
                    commandPendingIntent("resume", 3, true)).build());
        }
        if (mDriver.hasSession() && !mDriver.isHandedOffToMain()) {
            b.addAction(new Notification.Action.Builder(null, "移到主屏",
                    commandPendingIntent("handoff", 2, false)).build());
        } else if (mDriver.hasSession() && mDriver.isHandedOffToMain()) {
            b.addAction(new Notification.Action.Builder(null, "结束",
                    commandPendingIntent("discard", 4, false)).build());
        }
        return b.build();
    }

    private PendingIntent commandPendingIntent(String cmd, int reqCode, boolean foreground) {
        Intent i = new Intent(this, AssistantService.class)
                .setAction(ACTION_COMMAND)
                .putExtra(EXTRA_COMMAND, cmd);
        if (foreground) {
            return PendingIntent.getForegroundService(
                    this, reqCode, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        return PendingIntent.getService(
                this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static String explainError(String raw) {
        if (raw == null || raw.isEmpty()) return "执行失败";
        if (raw.contains("computer_control_unavailable")) return "系统 ComputerControl 底座不可用";
        if (raw.contains("device_locked")) return "请先解锁手机后再执行后台任务";
        if (raw.contains("session_busy")) return "当前已有后台控制会话正在运行，请先结束再试";
        if (raw.contains("model_http_401") || raw.contains("model_http_403")) return "模型认证失败（HTTP 401/403），请检查密钥";
        if (raw.contains("model_http_404")) return "模型接口或模型名不存在（HTTP 404）";
        if (raw.contains("model_output_invalid")) return "模型返回格式异常，已暂停";
        if (raw.contains("recognition_failed")) return "页面控件识别多次未命中，可接管继续";
        return raw;
    }

    @Override
    public void onDestroy() {
        mGeneration.incrementAndGet();
        mModel.cancel();
        mDriver.closeSession();
        mWork.shutdownNow();
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
