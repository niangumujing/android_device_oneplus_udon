package org.udon.assistant;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Circular Violet-Moonlit portrait with soft atmospheric halo and luminous cyan-violet double ring.
 * Gently rotates its spectral ring while an AI task is actively executing.
 */
final class AvatarRingView extends View {
    private static volatile Bitmap sCachedAvatar;

    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOuterRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mInnerRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix mShaderMatrix = new Matrix();
    private final Matrix mRingMatrix = new Matrix();

    private final boolean mShowGlow;
    private BitmapShader mBitmapShader;
    private SweepGradient mRingGradient;
    private float mRingAngle = 0f;
    private ValueAnimator mAnimator;

    AvatarRingView(Context context, boolean showGlow) {
        super(context);
        mShowGlow = showGlow;
        mOuterRingPaint.setStyle(Paint.Style.STROKE);
        mInnerRingPaint.setStyle(Paint.Style.STROKE);
        mInnerRingPaint.setColor(Color.parseColor("#66EEF4FF"));

        Bitmap bmp = loadAvatar(context);
        if (bmp != null) {
            mBitmapShader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            mBitmapPaint.setShader(mBitmapShader);
        }
    }

    private static Bitmap loadAvatar(Context context) {
        if (sCachedAvatar == null || sCachedAvatar.isRecycled()) {
            sCachedAvatar = BitmapFactory.decodeResource(
                    context.getResources(), R.drawable.udon_avatar);
        }
        return sCachedAvatar;
    }

    void setActive(boolean active) {
        if (active) {
            if (mAnimator == null) {
                mAnimator = ValueAnimator.ofFloat(0f, 360f);
                mAnimator.setDuration(2600);
                mAnimator.setRepeatCount(ValueAnimator.INFINITE);
                mAnimator.setInterpolator(new LinearInterpolator());
                mAnimator.addUpdateListener(a -> {
                    mRingAngle = (float) a.getAnimatedValue();
                    invalidate();
                });
            }
            if (!mAnimator.isRunning()) {
                mAnimator.start();
            }
        } else {
            if (mAnimator != null && mAnimator.isRunning()) {
                mAnimator.cancel();
            }
            mRingAngle = 0f;
            invalidate();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mAnimator != null) {
            mAnimator.cancel();
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float cy = h / 2f;
        float radius = Math.min(w, h) / 2f;

        if (mShowGlow) {
            mGlowPaint.setShader(new RadialGradient(
                    cx, cy, radius,
                    new int[]{0x559E7BFF, 0x265CE1FF, 0x00000000},
                    new float[]{0.55f, 0.78f, 1f},
                    Shader.TileMode.CLAMP));
        }

        mRingGradient = new SweepGradient(cx, cy,
                new int[]{0xFF5CE1FF, 0xFF9E7BFF, 0xFFE0D4FF, 0xFF6B4EFF, 0xFF5CE1FF},
                new float[]{0f, 0.25f, 0.5f, 0.75f, 1f});
        mOuterRingPaint.setShader(mRingGradient);
        mOuterRingPaint.setStrokeWidth(Math.max(2f, radius * (mShowGlow ? 0.045f : 0.075f)));
        mInnerRingPaint.setStrokeWidth(Math.max(1f, radius * 0.018f));

        Bitmap bmp = loadAvatar(getContext());
        if (bmp != null && mBitmapShader != null) {
            float imgRadius = mShowGlow ? radius * 0.78f : radius * 0.86f;
            float scale = (imgRadius * 2f) / Math.min(bmp.getWidth(), bmp.getHeight());
            mShaderMatrix.reset();
            mShaderMatrix.setScale(scale, scale);
            mShaderMatrix.postTranslate(
                    cx - bmp.getWidth() * scale / 2f,
                    cy - bmp.getHeight() * scale / 2f);
            mBitmapShader.setLocalMatrix(mShaderMatrix);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float cy = h / 2f;
        float radius = Math.min(w, h) / 2f;

        if (mShowGlow) {
            canvas.drawCircle(cx, cy, radius, mGlowPaint);
        }

        float ringRadius = mShowGlow ? radius * 0.85f : radius * 0.92f;
        float imgRadius = mShowGlow ? radius * 0.78f : radius * 0.85f;

        if (mRingGradient != null) {
            mRingMatrix.reset();
            mRingMatrix.setRotate(mRingAngle - 45f, cx, cy);
            mRingGradient.setLocalMatrix(mRingMatrix);
            canvas.drawCircle(cx, cy, ringRadius, mOuterRingPaint);
        }

        if (mBitmapShader != null) {
            canvas.drawCircle(cx, cy, imgRadius, mBitmapPaint);
        }
        canvas.drawCircle(cx, cy, imgRadius, mInnerRingPaint);
    }
}
