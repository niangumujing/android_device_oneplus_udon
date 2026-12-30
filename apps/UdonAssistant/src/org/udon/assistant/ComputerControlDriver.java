package org.udon.assistant;

import android.companion.virtual.VirtualDeviceManager;
import android.companion.virtual.computercontrol.ComputerControlSession;
import android.companion.virtual.computercontrol.ComputerControlSessionParams;
import android.content.Context;
import android.content.IntentSender;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.Image;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.util.Size;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native Android 17 ComputerControl driver for org.udon.assistant.
 * Uses VirtualDeviceManager ComputerControlSession directly (no UiAutomation slot contention,
 * hardware on-demand rendering, VirtualAudio isolation, IRemoteComputerControlInputConnection,
 * and InteractiveMirror support).
 */
final class ComputerControlDriver {
    private static final String TAG = "UdonCcDriver";
    private static final int SCREENSHOT_MAX_WIDTH = 720;
    private static final int SCREENSHOT_QUALITY = 65;
    private static final int OPEN_RETRY_LIMIT = 2;

    interface LifecycleListener {
        void onSessionActive();
        void onSessionBlocked(int reason, String blockingPackage);
        void onSessionClosed(int closeReason);
    }

    private final Context mContext;
    private final Executor mCallbackExecutor = Executors.newSingleThreadExecutor();
    private final TreeDump mTree = new TreeDump();
    private final Object mLock = new Object();

    private ComputerControlSession mSession;
    private LifecycleListener mListener;
    private volatile boolean mActive;
    private volatile boolean mBlocked;
    private volatile int mBlockReason;
    private volatile String mBlockingPackage = "";
    private volatile String mCurrentPackage = "";
    private volatile int mHandedOffTaskId = -1;
    private volatile boolean mRebindingProxy = false;
    private volatile CountDownLatch mStabilityLatch = new CountDownLatch(0);
    private volatile CountDownLatch mLastCloseLatch = new CountDownLatch(0);
    private volatile CountDownLatch mResumeLatch = null;

    ComputerControlDriver(Context context) {
        mContext = context.getApplicationContext();
    }

    static boolean isAvailable(Context context) {
        VirtualDeviceManager vdm = context.getSystemService(VirtualDeviceManager.class);
        return vdm != null && vdm.isComputerControlAvailable(
                VirtualDeviceManager.COMPUTER_CONTROL_VERSION);
    }

    void setLifecycleListener(LifecycleListener listener) {
        mListener = listener;
    }

    ComputerControlSession getActiveSession() {
        synchronized (mLock) {
            return mSession;
        }
    }

    boolean hasSession() {
        synchronized (mLock) {
            return mSession != null;
        }
    }

    boolean isActive() {
        return mActive && hasSession();
    }

    boolean isBlocked() {
        return mBlocked && hasSession();
    }

    int getBlockReason() {
        return mBlockReason;
    }

    String getBlockingPackage() {
        return mBlockingPackage;
    }

    String getCurrentPackage() {
        return mCurrentPackage;
    }

    int getDisplayId() {
        synchronized (mLock) {
            return mSession == null ? -1 : mSession.getDisplayId();
        }
    }

    int getHandedOffTaskId() {
        return mHandedOffTaskId;
    }

    boolean isHandedOffToMain() {
        return mHandedOffTaskId > 0 && hasSession();
    }

    void openSession(String initialPackage) throws Exception {
        closeSession();
        VirtualDeviceManager vdm = mContext.getSystemService(VirtualDeviceManager.class);
        if (vdm == null || !vdm.isComputerControlAvailable(
                VirtualDeviceManager.COMPUTER_CONTROL_VERSION)) {
            throw new IllegalStateException("computer_control_unavailable");
        }

        ComputerControlSession session = null;
        int lastError = -1;
        for (int attempt = 0; attempt <= OPEN_RETRY_LIMIT; attempt++) {
            ComputerControlSessionParams params = new ComputerControlSessionParams.Builder()
                    .setName("udon-assistant-" + SystemClock.uptimeMillis())
                    .setTargetComputerControlVersion(VirtualDeviceManager.COMPUTER_CONTROL_VERSION)
                    .setTargetPackageNames(List.of(ComputerControlSession.TARGET_PACKAGE_WILDCARD))
                    .build();

            CountDownLatch createdLatch = new CountDownLatch(1);
            AtomicReference<ComputerControlSession> ref = new AtomicReference<>();
            AtomicInteger errRef = new AtomicInteger(-1);

            vdm.requestComputerControlSession(params, mCallbackExecutor,
                    new ComputerControlSession.Callback() {
                        @Override
                        public void onSessionPending(IntentSender intentSender) {
                            errRef.set(ComputerControlSession.ERROR_PERMISSION_DENIED);
                            createdLatch.countDown();
                        }

                        @Override
                        public void onSessionCreated(ComputerControlSession s) {
                            ref.set(s);
                            createdLatch.countDown();
                        }

                        @Override
                        public void onSessionCreationFailed(int errorCode) {
                            errRef.set(errorCode);
                            createdLatch.countDown();
                        }

                        @Override
                        public void onSessionClosed() {
                            Log.i(TAG, "ComputerControlSession callback onSessionClosed");
                        }
                    });

            if (!createdLatch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("session_create_timeout");
            }
            session = ref.get();
            if (session != null) break;
            lastError = errRef.get();
            if (lastError == ComputerControlSession.ERROR_SESSION_LIMIT_REACHED
                    && attempt < OPEN_RETRY_LIMIT) {
                Log.w(TAG, "Session busy on attempt " + (attempt + 1) + ", retrying...");
                SystemClock.sleep(450);
                continue;
            }
            throw new IllegalStateException(mapCreateError(lastError));
        }

        final ComputerControlSession createdSession = session;
        final CountDownLatch closeLatch = new CountDownLatch(1);
        CountDownLatch activeLatch = new CountDownLatch(1);
        createdSession.setLifecycleCallback(mCallbackExecutor, new ComputerControlSession.LifecycleCallback() {
            @Override
            public void onActive() {
                mActive = true;
                mBlocked = false;
                mBlockReason = 0;
                mBlockingPackage = "";
                activeLatch.countDown();
                CountDownLatch rl = mResumeLatch;
                if (rl != null) rl.countDown();
                LifecycleListener l = mListener;
                if (l != null) l.onSessionActive();
            }

            @Override
            public void onBlocked(int reason, String blockingPackage) {
                mActive = false;
                if (mRebindingProxy) return;
                mBlocked = true;
                mBlockReason = reason;
                mBlockingPackage = blockingPackage == null ? "" : blockingPackage;
                LifecycleListener l = mListener;
                if (l != null) l.onSessionBlocked(reason, mBlockingPackage);
            }

            @Override
            public void onClosed(int closeReason) {
                synchronized (mLock) {
                    if (mSession == createdSession) {
                        mSession = null;
                    }
                }
                mActive = false;
                mBlocked = false;
                mHandedOffTaskId = -1;
                mTree.invalidate();
                closeLatch.countDown();
                CountDownLatch rl = mResumeLatch;
                if (rl != null) rl.countDown();
                LifecycleListener l = mListener;
                if (l != null) l.onSessionClosed(closeReason);
            }
        });

        createdSession.setStabilityListener(Duration.ofMillis(450), mCallbackExecutor,
                new ComputerControlSession.StabilityListener() {
                    @Override
                    public void onSessionStable() {
                        mStabilityLatch.countDown();
                    }

                    @Override
                    public void onSessionUnstable(int reason) {
                        mStabilityLatch = new CountDownLatch(1);
                    }
                });

        synchronized (mLock) {
            mSession = createdSession;
            mLastCloseLatch = closeLatch;
            mHandedOffTaskId = -1;
        }

        if (!activeLatch.await(5, TimeUnit.SECONDS)) {
            closeSession();
            throw new IllegalStateException("session_not_active");
        }

        if (initialPackage != null && !initialPackage.isEmpty()) {
            launchPackage(initialPackage);
        }

        // Work around AOSP race where early onActive() may fire before mAccessibilityProxy
        // is initialized inside ComputerControlSession's constructor: if no windows are visible
        // to the proxy yet, bounce Blocked -> Active once so registerDisplayProxy() re-runs.
        List<AccessibilityWindowInfo> initialWindows = createdSession.getAccessibilityWindows();
        if (initialWindows == null || initialWindows.isEmpty()) {
            Log.w(TAG, "AccessibilityDisplayProxy returned 0 windows after launch; re-registering via unblock bounce");
            mRebindingProxy = true;
            try {
                createdSession.notifyBlocked();
                SystemClock.sleep(200);
                createdSession.requestUnblock();
                long bounceDeadline = SystemClock.uptimeMillis() + 3000;
                while (SystemClock.uptimeMillis() < bounceDeadline && !mActive) {
                    SystemClock.sleep(50);
                }
            } finally {
                mRebindingProxy = false;
            }
            SystemClock.sleep(250);
            List<AccessibilityWindowInfo> afterBounce = createdSession.getAccessibilityWindows();
            Log.i(TAG, "After proxy bounce windows="
                    + (afterBounce == null ? 0 : afterBounce.size()));
        }
    }

    void launchPackage(String packageName) throws Exception {
        ComputerControlSession session = requireActiveSession();
        mStabilityLatch = new CountDownLatch(1);
        mCurrentPackage = packageName;
        session.launchApplication(packageName);
        waitForPackageOrStable(packageName, 8_000);
    }

    private void waitForPackageOrStable(String expectedPackage, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline && mActive) {
            AccessibilityNodeInfo root = currentRoot();
            if (root != null && expectedPackage.equals(String.valueOf(root.getPackageName()))) {
                try {
                    mStabilityLatch.await(1500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                }
                return;
            }
            SystemClock.sleep(150);
        }
    }

    void waitForStability(long maxMs) {
        try {
            mStabilityLatch.await(maxMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    JSONObject observe(boolean includeScreenshot) throws Exception {
        ComputerControlSession session = requireActiveSession();
        Size size = session.getDisplaySize();
        AccessibilityNodeInfo root = currentRoot();
        String pkg = root == null || root.getPackageName() == null
                ? mCurrentPackage : root.getPackageName().toString();
        mCurrentPackage = pkg;

        JSONArray nodes = mTree.snapshot(root, false, 500);
        JSONObject result = ActionPolicy.obj(
                "displayId", session.getDisplayId(),
                "width", size.getWidth(),
                "height", size.getHeight(),
                "package", pkg,
                "appName", AppScope.labelFor(mContext, pkg),
                "nodes", nodes,
                "truncated", mTree.truncated(),
                "epoch", mTree.epoch());

        if (includeScreenshot) {
            String jpeg = captureScreenshotBase64(session, size);
            if (!jpeg.isEmpty()) {
                int imgW = Math.min(SCREENSHOT_MAX_WIDTH, size.getWidth());
                int imgH = Math.max(1, size.getHeight() * imgW / size.getWidth());
                result.put("jpeg_b64", jpeg);
                result.put("imageWidth", imgW);
                result.put("imageHeight", imgH);
            }
        }
        return result;
    }

    JSONObject act(long epoch, JSONObject action) throws Exception {
        ComputerControlSession session = requireActiveSession();
        Size size = session.getDisplaySize();
        String op = action.getString("op");
        boolean ok = true;
        String via = op;

        switch (op) {
            case "launch": {
                String pkg = action.getString("package");
                launchPackage(pkg);
                break;
            }
            case "tap": {
                if (action.has("id")) {
                    AccessibilityNodeInfo node = mTree.node(action.getInt("id"), epoch);
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        via = "a11y_click";
                        SystemClock.sleep(220);
                    } else {
                        session.tap(clamp(b.centerX(), size.getWidth()),
                                clamp(b.centerY(), size.getHeight()));
                        via = "cc_tap";
                    }
                } else {
                    session.tap(clamp((int) Math.round(action.getDouble("x")), size.getWidth()),
                            clamp((int) Math.round(action.getDouble("y")), size.getHeight()));
                    via = "cc_tap";
                }
                break;
            }
            case "long_tap": {
                int x, y;
                if (action.has("id")) {
                    AccessibilityNodeInfo node = mTree.node(action.getInt("id"), epoch);
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    x = clamp(b.centerX(), size.getWidth());
                    y = clamp(b.centerY(), size.getHeight());
                } else {
                    x = clamp((int) Math.round(action.getDouble("x")), size.getWidth());
                    y = clamp((int) Math.round(action.getDouble("y")), size.getHeight());
                }
                session.longPress(x, y);
                via = "cc_long_press";
                break;
            }
            case "swipe": {
                int x1 = clamp((int) Math.round(action.getDouble("x1")), size.getWidth());
                int y1 = clamp((int) Math.round(action.getDouble("y1")), size.getHeight());
                int x2 = clamp((int) Math.round(action.getDouble("x2")), size.getWidth());
                int y2 = clamp((int) Math.round(action.getDouble("y2")), size.getHeight());
                long ms = Math.max(50, Math.min(1500, action.optLong("ms", 350)));
                session.swipe(x1, y1, x2, y2, ms);
                via = "cc_swipe";
                break;
            }
            case "scroll": {
                AccessibilityNodeInfo node = mTree.node(action.getInt("id"), epoch);
                String dir = action.getString("direction");
                int a11yAction;
                switch (dir) {
                    case "up": a11yAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId(); break;
                    case "down": a11yAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId(); break;
                    case "left": a11yAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId(); break;
                    case "right": a11yAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId(); break;
                    default: throw new IllegalArgumentException("invalid_direction");
                }
                ok = node.performAction(a11yAction);
                if (!ok) {
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    b.intersect(0, 0, size.getWidth(), size.getHeight());
                    int x1 = b.centerX(), y1 = b.centerY(), x2 = x1, y2 = y1;
                    if ("down".equals(dir)) { y1 = b.top + (int) (b.height() * 0.8); y2 = b.top + (int) (b.height() * 0.2); }
                    else if ("up".equals(dir)) { y1 = b.top + (int) (b.height() * 0.2); y2 = b.top + (int) (b.height() * 0.8); }
                    else if ("right".equals(dir)) { x1 = b.left + (int) (b.width() * 0.8); x2 = b.left + (int) (b.width() * 0.2); }
                    else { x1 = b.left + (int) (b.width() * 0.2); x2 = b.left + (int) (b.width() * 0.8); }
                    session.swipe(clamp(x1, size.getWidth()), clamp(y1, size.getHeight()),
                            clamp(x2, size.getWidth()), clamp(y2, size.getHeight()), 300);
                    ok = true;
                    via = "cc_swipe_scroll";
                } else {
                    via = "a11y_scroll";
                }
                break;
            }
            case "type": {
                String text = action.getString("text");
                if (text.length() > 4096) throw new IllegalArgumentException("text_too_long");
                boolean submit = action.optBoolean("submit", false);
                boolean isBrowser = "com.android.chrome".equals(mCurrentPackage)
                        || "org.lineageos.jelly".equals(mCurrentPackage)
                        || "com.android.browser".equals(mCurrentPackage);

                AccessibilityNodeInfo node = null;
                boolean hasExistingText = false;
                if (action.has("id")) {
                    node = mTree.node(action.getInt("id"), epoch);
                    if (node.isPassword()) {
                        throw new IllegalStateException("password_requires_handoff");
                    }
                    CharSequence existing = node.getText();
                    CharSequence hint = node.getHintText();
                    String existingStr = existing == null ? "" : existing.toString();
                    String hintStr = hint == null ? "" : hint.toString();
                    hasExistingText = !existingStr.isEmpty() && !existingStr.equals(hintStr);

                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    if (!node.isFocused() || isBrowser) {
                        session.tap(clamp(b.centerX(), size.getWidth()),
                                clamp(b.centerY(), size.getHeight()));
                        SystemClock.sleep(isBrowser ? 380 : 240);
                    }
                } else if (action.has("x") && action.has("y")) {
                    session.tap(clamp((int) Math.round(action.getDouble("x")), size.getWidth()),
                            clamp((int) Math.round(action.getDouble("y")), size.getHeight()));
                    SystemClock.sleep(380);
                }

                // Prefer Android 17 native InputConnection injection (works even when a11y tree is empty,
                // e.g. Chrome NTP/WebView, Flutter, custom canvases).
                boolean replace = hasExistingText && !isBrowser;
                boolean inserted = session.insertTextWithResult(text, replace, submit);
                if (!inserted && !action.has("id")) {
                    SystemClock.sleep(300);
                    inserted = session.insertTextWithResult(text, false, submit);
                }
                if (inserted) {
                    via = "cc_input_connection";
                    ok = true;
                } else if (node != null) {
                    // Fallback to Accessibility ACTION_SET_TEXT if view has no active InputConnection.
                    Bundle args = new Bundle();
                    args.putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                    ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                    if (ok && submit) {
                        node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                    }
                    via = "a11y_set_text_fallback";
                } else {
                    ok = false;
                    via = "cc_input_connection_unavailable";
                }
                break;
            }
            case "back":
                session.performAction(ComputerControlSession.ACTION_GO_BACK);
                via = "cc_back";
                break;
            case "enter":
                session.sendKeyEvent(KeyEvent.KEYCODE_ENTER);
                via = "cc_enter";
                break;
            case "wait":
                SystemClock.sleep(Math.max(0, Math.min(2000, action.optLong("ms", 500))));
                via = "wait";
                break;
            default:
                throw new IllegalArgumentException("unknown_action:" + op);
        }

        return ActionPolicy.obj("ok", ok, "via", via, "package", mCurrentPackage);
    }

    /** Pauses automation & unlocks InteractiveMirror touch input so the user can intervene in-place. */
    void pauseForUserIntervention() {
        ComputerControlSession session = getActiveSession();
        if (session != null && mActive) {
            session.notifyBlocked();
        }
    }

    /**
     * Exits blocked/intervention state and synchronously waits for LifecycleCallback.onActive()
     * so callers never race into executeLoop() while mActive is still false.
     *
     * @return true if the session is now active and ready for AI observation/actions.
     */
    boolean resumeFromUserIntervention(long timeoutMs) {
        ComputerControlSession session = getActiveSession();
        if (session == null) return false;

        int handedOffTaskId = mHandedOffTaskId;
        if (mActive && handedOffTaskId <= 0) {
            return true;
        }

        CountDownLatch latch = new CountDownLatch(1);
        mResumeLatch = latch;
        try {
            if (handedOffTaskId > 0) {
                mHandedOffTaskId = -1;
                boolean returned = false;
                try {
                    returned = session.returnTaskToSession(handedOffTaskId);
                } catch (Throwable t) {
                    Log.w(TAG, "returnTaskToSession failed for taskId=" + handedOffTaskId, t);
                }
                if (!returned) {
                    try {
                        session.requestUnblock();
                    } catch (Throwable t) {
                        Log.w(TAG, "requestUnblock fallback failed", t);
                    }
                }
            } else {
                session.requestUnblock();
            }

            if (!mActive) {
                try {
                    latch.await(Math.max(200L, timeoutMs), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                }
            }
        } finally {
            if (mResumeLatch == latch) {
                mResumeLatch = null;
            }
        }

        if (!mActive || !hasSession()) {
            return false;
        }

        // Wait briefly for AccessibilityDisplayProxy to report windows again after unblock / task return.
        long winDeadline = SystemClock.uptimeMillis() + 800;
        while (SystemClock.uptimeMillis() < winDeadline && mActive && hasSession()) {
            List<AccessibilityWindowInfo> windows = session.getAccessibilityWindows();
            if (windows != null && !windows.isEmpty()) {
                break;
            }
            SystemClock.sleep(80);
        }
        return mActive && hasSession();
    }

    boolean hasVisibleWindows() {
        ComputerControlSession session = getActiveSession();
        if (session == null) return false;
        List<AccessibilityWindowInfo> windows = session.getAccessibilityWindows();
        return windows != null && !windows.isEmpty();
    }

    /** Moves all automated tasks to main display and closes the session (permanent handoff). */
    void handOverToMainDisplay() {
        ComputerControlSession session = getActiveSession();
        CountDownLatch closeLatch = mLastCloseLatch;
        if (session != null) {
            session.handOverApplications();
            try {
                closeLatch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
    }

    /** Moves top task to main display while keeping the session alive for optional return. */
    int handOverTopTaskKeepSession() {
        ComputerControlSession session = getActiveSession();
        if (session == null) return -1;
        int id = session.handOverTopTask(true);
        mHandedOffTaskId = id;
        return id;
    }

    void closeSession() {
        ComputerControlSession session;
        CountDownLatch closeLatch;
        synchronized (mLock) {
            session = mSession;
            mSession = null;
            closeLatch = mLastCloseLatch;
        }
        mActive = false;
        mBlocked = false;
        mHandedOffTaskId = -1;
        mTree.invalidate();
        if (session != null) {
            try {
                session.close();
            } catch (Throwable t) {
                Log.w(TAG, "closeSession error", t);
            }
        }
        if (closeLatch != null) {
            try {
                closeLatch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private ComputerControlSession requireActiveSession() {
        ComputerControlSession session = getActiveSession();
        if (session == null) throw new IllegalStateException("session_closed");
        if (mBlocked) throw new IllegalStateException("session_blocked:" + mBlockReason);
        if (!mActive) throw new IllegalStateException("session_not_active");
        return session;
    }

    private AccessibilityNodeInfo currentRoot() {
        ComputerControlSession session = getActiveSession();
        if (session == null) return null;
        List<AccessibilityWindowInfo> windows = session.getAccessibilityWindows();
        if (windows == null || windows.isEmpty()) return null;
        for (AccessibilityWindowInfo w : windows) {
            if (w.isFocused() || w.isActive()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        for (AccessibilityWindowInfo w : windows) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null) return r;
        }
        return null;
    }

    private String captureScreenshotBase64(ComputerControlSession session, Size size) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> b64Ref = new AtomicReference<>("");
        session.requestScreenshot(mCallbackExecutor,
                new OutcomeReceiver<Image, ComputerControlSession.ScreenshotException>() {
                    @Override
                    public void onResult(Image img) {
                        try {
                            Image.Plane plane = img.getPlanes()[0];
                            int w = img.getWidth();
                            int h = img.getHeight();
                            int pixelStride = plane.getPixelStride();
                            int rowStride = plane.getRowStride();
                            int rowPadding = rowStride - pixelStride * w;
                            ByteBuffer buffer = plane.getBuffer();
                            Bitmap full = Bitmap.createBitmap(
                                    w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
                            full.copyPixelsFromBuffer(buffer);
                            Bitmap cropped = rowPadding > 0
                                    ? Bitmap.createBitmap(full, 0, 0, w, h) : full;
                            if (cropped != full) full.recycle();

                            int outW = Math.min(SCREENSHOT_MAX_WIDTH, w);
                            int outH = Math.max(1, h * outW / w);
                            Bitmap scaled = Bitmap.createScaledBitmap(cropped, outW, outH, true);
                            if (scaled != cropped) cropped.recycle();

                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            scaled.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_QUALITY, baos);
                            scaled.recycle();
                            b64Ref.set(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                        } catch (Throwable t) {
                            Log.w(TAG, "Screenshot encode failed", t);
                        } finally {
                            img.close();
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onError(ComputerControlSession.ScreenshotException error) {
                        Log.w(TAG, "Screenshot error code=" + error.getErrorCode());
                        latch.countDown();
                    }
                }, null);
        try {
            latch.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return b64Ref.get();
    }

    private static int clamp(int value, int bound) {
        if (bound <= 1) return 0;
        return Math.max(0, Math.min(bound - 1, value));
    }

    private static String mapCreateError(int code) {
        switch (code) {
            case ComputerControlSession.ERROR_SESSION_LIMIT_REACHED:
                return "session_busy";
            case ComputerControlSession.ERROR_DEVICE_LOCKED:
                return "device_locked";
            case ComputerControlSession.ERROR_PERMISSION_DENIED:
                return "permission_denied";
            default:
                return "session_create_failed:" + code;
        }
    }

    static String explainBlockReason(int reason, String pkg) {
        switch (reason) {
            case ComputerControlSession.BLOCK_REASON_SECURE_CONTENT:
                return "页面包含隐私/密码保护内容，请直接在此画面或转主屏完成操作";
            case ComputerControlSession.BLOCK_REASON_AUTHENTICATION_PROMPT_REQUESTED:
                return "页面请求指纹/人脸验证，请亲自确认后继续";
            case ComputerControlSession.BLOCK_REASON_DISALLOWED_ACTIVITY_LAUNCH:
                return "触发受限系统页面（" + pkg + "），请亲自确认后继续";
            case ComputerControlSession.BLOCK_REASON_CALLER_INITIATED:
                return "已暂停等待人工介入";
            default:
                return "任务已暂停，可在此画面直接操作或转主屏接管";
        }
    }
}
