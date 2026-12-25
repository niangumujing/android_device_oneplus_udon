package org.udon.assistant;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.IWindowManager;
import android.view.View;
import android.view.WindowManagerGlobal;
import android.window.ScreenCaptureInternal;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Privileged silent main-display screen capture utility backed by Android 17
 * IWindowManager.captureDisplay (READ_FRAME_BUFFER). Zero consent dialogs, zero
 * shutter animations, and zero gallery clutter.
 */
final class ScreenCapturer {
    private static final String TAG = "UdonScreenCapturer";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    static final class CaptureOutcome {
        final Bitmap bitmap;
        final boolean secureBlocked;
        final String error;

        CaptureOutcome(Bitmap bitmap, boolean secureBlocked, String error) {
            this.bitmap = bitmap;
            this.secureBlocked = secureBlocked;
            this.error = error;
        }
    }

    static final class EncodedImage {
        final String jpegBase64;
        final int cropLeft;
        final int cropTop;
        final int cropWidth;
        final int cropHeight;

        EncodedImage(String jpegBase64, int cropLeft, int cropTop, int cropWidth, int cropHeight) {
            this.jpegBase64 = jpegBase64;
            this.cropLeft = cropLeft;
            this.cropTop = cropTop;
            this.cropWidth = cropWidth;
            this.cropHeight = cropHeight;
        }
    }

    interface Callback {
        void onCaptured(CaptureOutcome outcome);
    }

    /**
     * Temporarily hides {@code overlayRoot} for a single compositor frame so our own
     * assistant overlay never appears inside the screenshot, then captures DEFAULT_DISPLAY.
     */
    static void captureMainDisplayExcluding(Context context, View overlayRoot, Callback callback) {
        if (context != null
                && context.checkSelfPermission("android.permission.READ_FRAME_BUFFER")
                        != PackageManager.PERMISSION_GRANTED) {
            MAIN.post(() -> callback.onCaptured(new CaptureOutcome(
                    null, false, "缺少系统截屏权限（READ_FRAME_BUFFER），请刷入包含特权白名单的系统镜像")));
            return;
        }
        MAIN.post(() -> {
            final int prevVisibility = overlayRoot != null ? overlayRoot.getVisibility() : View.GONE;
            final float prevAlpha = overlayRoot != null ? overlayRoot.getAlpha() : 1f;
            if (overlayRoot != null && prevVisibility == View.VISIBLE) {
                overlayRoot.setAlpha(0f);
                overlayRoot.setVisibility(View.INVISIBLE);
                overlayRoot.invalidate();
            }
            // Allow SurfaceFlinger to commit the cleared overlay buffer before capturing so
            // our own orb / radial menu never leaks into screenshots or AI screen summaries.
            MAIN.postDelayed(() -> Choreographer.getInstance().postFrameCallback(t -> IO.submit(() -> {
                CaptureOutcome outcome = captureDisplaySync();
                MAIN.post(() -> {
                    if (overlayRoot != null && prevVisibility == View.VISIBLE) {
                        overlayRoot.setAlpha(prevAlpha);
                        overlayRoot.setVisibility(View.VISIBLE);
                    }
                    callback.onCaptured(outcome);
                });
            })), 110);
        });
    }

    static CaptureOutcome captureDisplaySync() {
        try {
            IWindowManager wm = WindowManagerGlobal.getWindowManagerService();
            if (wm == null) {
                return new CaptureOutcome(null, false, "无法连接窗口服务");
            }
            ScreenCaptureInternal.SynchronousScreenCaptureListener listener =
                    ScreenCaptureInternal.createSyncCaptureListener();
            ScreenCaptureInternal.CaptureArgs args =
                    new ScreenCaptureInternal.CaptureArgs.Builder<>()
                            .setIncludeSystemOverlays(false)
                            .build();
            wm.captureDisplay(Display.DEFAULT_DISPLAY, args, listener);
            ScreenCaptureInternal.ScreenshotHardwareBuffer buf = listener.getBuffer();
            if (buf == null) {
                return new CaptureOutcome(null, true, "当前页面受隐私保护或暂不可截屏");
            }
            try {
                boolean secure = buf.containsSecureLayers();
                Bitmap hw = buf.asBitmap();
                if (hw == null) {
                    return new CaptureOutcome(null, secure, "截屏缓冲为空");
                }
                Bitmap soft = toSoftwareBitmap(hw);
                if (soft != hw) {
                    hw.recycle();
                }
                return new CaptureOutcome(soft, secure, "");
            } finally {
                HardwareBuffer raw = buf.getHardwareBuffer();
                if (raw != null) {
                    raw.close();
                }
            }
        } catch (SecurityException se) {
            Log.e(TAG, "captureDisplay permission denied", se);
            return new CaptureOutcome(null, false, "缺少系统截屏权限（READ_FRAME_BUFFER）");
        } catch (Throwable t) {
            Log.e(TAG, "captureDisplay failed", t);
            return new CaptureOutcome(null, false, "截屏失败：" + t.getMessage());
        }
    }

    /**
     * Fast GPU-cropped, downscaled capture of a single region for Live Photo / animated GIF
     * sticker recording. Never hides the overlay because the recording viewfinder border is
     * drawn strictly OUTSIDE {@code cropRect}.
     */
    static Bitmap captureRegionSync(Context context, Rect cropRect, int maxEdge) {
        if (cropRect == null || cropRect.isEmpty()) return null;
        if (context != null
                && context.checkSelfPermission("android.permission.READ_FRAME_BUFFER")
                        != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        try {
            IWindowManager wm = WindowManagerGlobal.getWindowManagerService();
            if (wm == null) return null;
            int longest = Math.max(cropRect.width(), cropRect.height());
            float scale = longest > maxEdge ? ((float) maxEdge / longest) : 1.0f;
            ScreenCaptureInternal.SynchronousScreenCaptureListener listener =
                    ScreenCaptureInternal.createSyncCaptureListener();
            ScreenCaptureInternal.CaptureArgs args =
                    new ScreenCaptureInternal.CaptureArgs.Builder<>()
                            .setSourceCrop(cropRect)
                            .setFrameScale(scale)
                            .setIncludeSystemOverlays(false)
                            .build();
            wm.captureDisplay(Display.DEFAULT_DISPLAY, args, listener);
            ScreenCaptureInternal.ScreenshotHardwareBuffer buf = listener.getBuffer();
            if (buf == null) return null;
            try {
                if (buf.containsSecureLayers()) return null;
                Bitmap hw = buf.asBitmap();
                if (hw == null) return null;
                Bitmap soft = toSoftwareBitmap(hw);
                if (soft != hw) hw.recycle();
                return soft;
            } finally {
                HardwareBuffer raw = buf.getHardwareBuffer();
                if (raw != null) raw.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "captureRegionSync failed: " + t.getMessage());
            return null;
        }
    }

    /** Ensures any incoming screenshot Bitmap (including HARDWARE bitmaps) is software-readable. */
    static Bitmap toSoftwareBitmap(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        if (src.getConfig() != Bitmap.Config.HARDWARE) {
            return src.copy(Bitmap.Config.ARGB_8888, false);
        }
        return src.copy(Bitmap.Config.ARGB_8888, false);
    }

    /**
     * Crops {@code fullScreen} to {@code cropRect} (or full bounds if null), downscales so the
     * longest edge does not exceed {@code maxEdge}, and returns JPEG Base64 + original screen rect.
     */
    static EncodedImage cropAndEncodeJpeg(Bitmap fullScreen, Rect cropRect, int maxEdge, int quality) {
        if (fullScreen == null || fullScreen.isRecycled()) {
            throw new IllegalArgumentException("屏幕图像为空");
        }
        int fw = fullScreen.getWidth();
        int fh = fullScreen.getHeight();
        int left = 0;
        int top = 0;
        int right = fw;
        int bottom = fh;
        if (cropRect != null && !cropRect.isEmpty()) {
            left = Math.max(0, Math.min(fw - 1, cropRect.left));
            top = Math.max(0, Math.min(fh - 1, cropRect.top));
            right = Math.max(left + 1, Math.min(fw, cropRect.right));
            bottom = Math.max(top + 1, Math.min(fh, cropRect.bottom));
        }
        int cw = right - left;
        int ch = bottom - top;

        Bitmap cropped = (left == 0 && top == 0 && cw == fw && ch == fh)
                ? fullScreen
                : Bitmap.createBitmap(fullScreen, left, top, cw, ch);

        Bitmap scaled = cropped;
        int longest = Math.max(cw, ch);
        if (longest > maxEdge) {
            float scale = (float) maxEdge / (float) longest;
            int sw = Math.max(1, Math.round(cw * scale));
            int sh = Math.max(1, Math.round(ch * scale));
            scaled = Bitmap.createScaledBitmap(cropped, sw, sh, true);
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos);
        } finally {
            if (scaled != cropped && scaled != fullScreen) {
                scaled.recycle();
            }
            if (cropped != fullScreen) {
                cropped.recycle();
            }
        }
        String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        return new EncodedImage(b64, left, top, cw, ch);
    }
}
