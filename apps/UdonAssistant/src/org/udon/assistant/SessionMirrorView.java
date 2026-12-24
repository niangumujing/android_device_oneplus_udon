package org.udon.assistant;

import android.companion.virtual.computercontrol.ComputerControlSession;
import android.companion.virtual.computercontrol.InteractiveMirror;
import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

/**
 * Embedded live preview and in-place interactive intervention view backed by Android 17's
 * ComputerControl InteractiveMirror SurfaceControl leash.
 */
final class SessionMirrorView extends FrameLayout implements SurfaceHolder.Callback {
    private static final String TAG = "UdonSessionMirrorView";

    private final SurfaceView mSurfaceView;
    private final HandlerThread mWorkerThread;
    private final Handler mWorkerHandler;

    private ComputerControlSession mSession;
    private InteractiveMirror mMirror;
    private SurfaceControl mMirrorSurface;
    private Size mDisplaySize;
    private boolean mSurfaceCreated;
    private boolean mInteractive;

    SessionMirrorView(Context context) {
        super(context);
        setBackgroundColor(Color.parseColor("#0D0B16"));
        mSurfaceView = new SurfaceView(context);
        mSurfaceView.setZOrderMediaOverlay(true);
        mSurfaceView.getHolder().addCallback(this);
        addView(mSurfaceView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));

        mWorkerThread = new HandlerThread("udon-mirror-view");
        mWorkerThread.start();
        mWorkerHandler = new Handler(mWorkerThread.getLooper());
    }

    void attachSession(ComputerControlSession session, boolean interactive) {
        boolean sessionChanged = (mSession != session);
        boolean interactiveChanged = (mInteractive != interactive);
        mSession = session;
        mInteractive = interactive;

        if (!sessionChanged && !interactiveChanged) {
            return;
        }
        if (sessionChanged) {
            rebuildMirrorAsync(session, interactive);
        } else {
            mWorkerHandler.post(() -> {
                if (mMirror != null) {
                    try {
                        mMirror.setInteractive(interactive);
                    } catch (Throwable t) {
                        Log.w(TAG, "setInteractive failed", t);
                    }
                }
            });
        }
    }

    void detach() {
        mSession = null;
        mInteractive = false;
        rebuildMirrorAsync(null, false);
    }

    void release() {
        detach();
        mWorkerThread.quitSafely();
    }

    private void rebuildMirrorAsync(ComputerControlSession requested, boolean interactive) {
        mWorkerHandler.post(() -> {
            if (mMirror != null) {
                try {
                    mMirror.close();
                } catch (Throwable ignored) {
                }
                mMirror = null;
            }
            if (requested == null) {
                post(() -> applyMirrorSurface(null, null));
                return;
            }
            try {
                InteractiveMirror mirror = requested.createInteractiveMirror(null);
                if (mirror == null) {
                    post(() -> applyMirrorSurface(null, null));
                    return;
                }
                mMirror = mirror;
                mirror.setInteractive(interactive);
                SurfaceControl sc = mirror.getMirrorSurfaceControl();
                Size size = requested.getDisplaySize();
                post(() -> applyMirrorSurface(sc, size));
            } catch (Throwable t) {
                Log.w(TAG, "createInteractiveMirror failed", t);
                post(() -> applyMirrorSurface(null, null));
            }
        });
    }

    private void applyMirrorSurface(SurfaceControl newSurface, Size displaySize) {
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            if (mMirrorSurface != null && mMirrorSurface.isValid()) {
                tx.hide(mMirrorSurface).remove(mMirrorSurface);
                mMirrorSurface.release();
            }
            mMirrorSurface = (newSurface != null && newSurface.isValid())
                    ? new SurfaceControl(newSurface, "UdonSessionMirrorView")
                    : null;
            mDisplaySize = displaySize;
            layoutMirrorLocked(tx);
            tx.apply();
        } catch (Throwable t) {
            Log.w(TAG, "applyMirrorSurface failed", t);
        }
    }

    private void layoutMirrorLocked(SurfaceControl.Transaction tx) {
        if (!mSurfaceCreated || mMirrorSurface == null || !mMirrorSurface.isValid()
                || mDisplaySize == null) {
            return;
        }
        SurfaceControl parent = mSurfaceView.getSurfaceControl();
        if (parent == null || !parent.isValid()) return;
        int vw = mSurfaceView.getWidth();
        int vh = mSurfaceView.getHeight();
        if (vw <= 0 || vh <= 0) return;

        float scale = Math.min(
                (float) vw / mDisplaySize.getWidth(),
                (float) vh / mDisplaySize.getHeight());
        float scaledW = mDisplaySize.getWidth() * scale;
        float scaledH = mDisplaySize.getHeight() * scale;
        float dx = (vw - scaledW) / 2f;
        float dy = (vh - scaledH) / 2f;

        tx.reparent(mMirrorSurface, parent)
                .setScale(mMirrorSurface, scale, scale)
                .setPosition(mMirrorSurface, dx, dy)
                .show(mMirrorSurface);

        final int resizeW = Math.max(1, Math.round(scaledW));
        final int resizeH = Math.max(1, Math.round(scaledH));
        mWorkerHandler.post(() -> {
            if (mMirror != null) {
                try {
                    mMirror.resize(resizeW, resizeH);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        mSurfaceCreated = true;
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            layoutMirrorLocked(tx);
            tx.apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        mSurfaceCreated = true;
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            layoutMirrorLocked(tx);
            tx.apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        mSurfaceCreated = false;
        if (mMirrorSurface != null && mMirrorSurface.isValid()) {
            try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                tx.hide(mMirrorSurface);
                tx.apply();
            } catch (Throwable ignored) {
            }
        }
    }
}
