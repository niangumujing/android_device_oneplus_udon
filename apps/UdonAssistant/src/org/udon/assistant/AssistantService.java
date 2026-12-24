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
 * - Direct chat responses when no app automation is needed
 * - In-place InteractiveMirror intervention and restart-free main-display handoff
 */
public final class AssistantService extends Service {
    private static final String TAG = "UdonAssistantService";
    private static final String CHANNEL_ID = "udon_assistant_tasks";
    private static final int NOTIFICATION_ID = 1001;

    static final String ACTION_START_TASK = "org.udon.assistant.ACTION_START_TASK";
    static final String ACTION_CHAT = "org.udon.assistant.ACTION_CHAT";
    static final String ACTION_OPEN_APP = "org.udon.assistant.ACTION_OPEN_APP";
    static final String ACTION_COMMAND = "org.udon.assistant.ACTION_COMMAND";

    static final String EXTRA_PROMPT = "prompt";
    static final String EXTRA_PACKAGE = "package";
    static final String EXTRA_COMMAND = "command";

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
        final List<String> stepLog;

        StateSnapshot(String taskId, String mode, String prompt, String state, String currentApp,
                String currentAction, String completedText, String unfinishedText, int steps,
                int displayId, boolean hasSession, boolean needsIntervention,
                List<String> stepLog) {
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
            this.stepLog = Collections.unmodifiableList(new ArrayList<>(stepLog));
        }

        static StateSnapshot idle() {
            return new StateSnapshot("", "", "", "idle", "", "", "", "", 0, -1, false, false,
                    Collections.emptyList());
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
        context.startService(i);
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
    private final List<String> mStepLog = Collections.synchronizedList(new ArrayList<>());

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
                if ("blocked".equals(mState) || "paused".equals(mState)) {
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
        if (ACTION_START_TASK.equals(action) || ACTION_CHAT.equals(action)
                || ACTION_OPEN_APP.equals(action)) {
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
        } else if (ACTION_OPEN_APP.equals(action)) {
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            String pkg = intent.getStringExtra(EXTRA_PACKAGE);
            String resolved = AppScope.resolveFirstPackage(this, pkg);
            beginRecord("open", "后台试开：" + AppScope.labelFor(this, resolved));
            mWork.submit(() -> runOpenAppPreview(run, resolved));
        } else if (ACTION_COMMAND.equals(action)) {
            String cmd = intent.getStringExtra(EXTRA_COMMAND);
            long run = mGeneration.incrementAndGet();
            mModel.cancel();
            new Thread(() -> handleCommand(cmd, run), "udon-assistant-cmd").start();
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
        mStepLog.clear();
        saveCurrentToHistory();
        updateNotification("正在准备", prompt);
        publishState();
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

            String reply = mModel.chatReply(endpoint, modelName, key, prompt);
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

    private void executeLoop(long run) {
        final int maxSteps = 60;
        long deadline = SystemClock.elapsedRealtime() + 10 * 60_000L;
        JSONArray history = new JSONArray();
        List<String> recentSigs = new ArrayList<>();
        String memory = "";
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

            while (mGeneration.get() == run && mSteps < maxSteps
                    && SystemClock.elapsedRealtime() < deadline) {
                if (!mDriver.isActive()) {
                    if (mDriver.isBlocked()) return;
                    throw new IllegalStateException("session_not_active");
                }

                JSONObject observation = mDriver.observe(true);
                if (mGeneration.get() != run) return;

                String pkg = observation.optString("package", "");
                if (!pkg.isEmpty()) {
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

                JSONObject action = mModel.nextAction(
                        endpoint, modelName, key, mPrompt, observation, history,
                        memory, mSteps + 1, maxSteps);
                if (mGeneration.get() != run) return;

                String memUpdate = action.optString("memory", "").trim();
                if (!memUpdate.isEmpty()) {
                    memory = clip(memUpdate, 600);
                }

                String op = action.getString("op");
                String invalid = ActionPolicy.invalidTarget(action, observation);
                if ("done".equals(op)
                        && (ActionPolicy.installTask(mPrompt) || action.has("installed_packages"))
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
                Log.i(TAG, "Step " + mSteps + "/" + maxSteps + " pkg=" + pkg
                        + " nodes=" + (nodes == null ? 0 : nodes.length())
                        + " op=" + op
                        + " desc=" + stepDesc + " via=" + actResult.optString("via", "")
                        + (memory.isEmpty() ? "" : " mem=" + clip(memory, 120)));

                String sig = op + "|" + pkg + "|" + stepDesc;
                recentSigs.add(sig);
                if (recentSigs.size() > 6) recentSigs.remove(0);
                if (isLooping(recentSigs)) {
                    recoveryHint = "检测到你正在重复相同操作或反复来回切换页面。请结合已收集笔记(memory)直接推进尚未完成的子任务；若所需信息已全部拿到，请立即返回 done 汇总结果。";
                }

                mStepLog.add(mSteps + ". [" + (mCurrentApp.isEmpty() ? "系统" : mCurrentApp)
                        + "] " + stepDesc);
                if (history.length() >= 12) history.remove(0);
                history.put(ActionPolicy.record(action, actResult, observation));
                saveCurrentToHistory();
                publishState();

                // Wait for Android 17 AccessibilityDisplayProxy stability signal instead of blind sleep
                mDriver.waitForStability("launch".equals(op) ? 2000 : 900);
            }

            if (mGeneration.get() == run) {
                mDriver.pauseForUserIntervention();
                mState = "paused";
                mNeedsIntervention = true;
                mUnfinishedText = "已达到单次步数或时长上限，可直接接管当前页面";
                mCurrentAction = "已暂停";
                Log.w(TAG, "Task PAUSED at limit steps=" + mSteps + " mem=" + clip(memory, 160));
                saveCurrentToHistory();
                updateNotification("任务已暂停", mUnfinishedText);
                publishState();
            }
        } catch (Exception e) {
            if (mGeneration.get() != run) return;
            if (mDriver.isBlocked()) return;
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
                        mUnfinishedText = "已暂停，可直接在实时画面操作，完成后点击「继续执行」";
                    }
                    saveCurrentToHistory();
                    updateNotification("任务已暂停", mCurrentApp);
                    publishState();
                    break;
                case "resume":
                    if (!mDriver.hasSession()) {
                        markFailed(run, "后台工作区已释放，请重新开始任务");
                        return;
                    }
                    mDriver.resumeFromUserIntervention();
                    mState = "running";
                    mNeedsIntervention = false;
                    mUnfinishedText = "";
                    mCurrentAction = "正在继续执行…";
                    saveCurrentToHistory();
                    updateNotification("AI 正在后台执行", mCurrentApp);
                    publishState();
                    if ("task".equals(mMode)) {
                        mWork.submit(() -> executeLoop(run));
                    }
                    break;
                case "handoff":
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
        TaskStore.upsertHistory(this, new TaskStore.TaskRecord(
                mTaskId, mMode, mPrompt, mState, mCurrentApp,
                mCompletedText, mUnfinishedText, mSteps, mCreatedAt));
    }

    private void publishState() {
        StateSnapshot snap = new StateSnapshot(
                mTaskId, mMode, mPrompt, mState, mCurrentApp, mCurrentAction,
                mCompletedText, mUnfinishedText, mSteps, mDriver.getDisplayId(),
                mDriver.hasSession(), mNeedsIntervention, mStepLog);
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
                    commandPendingIntent("pause", 1)).build());
        }
        if (mDriver.hasSession()) {
            b.addAction(new Notification.Action.Builder(null, "移到主屏",
                    commandPendingIntent("handoff", 2)).build());
        }
        return b.build();
    }

    private PendingIntent commandPendingIntent(String cmd, int reqCode) {
        Intent i = new Intent(this, AssistantService.class)
                .setAction(ACTION_COMMAND)
                .putExtra(EXTRA_COMMAND, cmd);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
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
