package org.udon.assistant;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Saves cropped static images (PNG) and Live Photo / animated screen recordings (GIF)
 * straight into the system Gallery under Pictures/紫霄表情包 so they are immediately
 * ready for WeChat/QQ sticker sending and sharing.
 */
final class StickerMediaSaver {
    static final String ALBUM_SUBDIR = Environment.DIRECTORY_PICTURES + "/紫霄表情包";

    static final class SaveResult {
        final Uri uri;
        final String mimeType;
        final String summary;

        SaveResult(Uri uri, String mimeType, String summary) {
            this.uri = uri;
            this.mimeType = mimeType;
            this.summary = summary;
        }
    }

    static SaveResult saveStaticSticker(Context context, Bitmap fullScreen, Rect cropRect)
            throws IOException {
        if (fullScreen == null || fullScreen.isRecycled()) {
            throw new IllegalArgumentException("屏幕图像为空");
        }
        int fw = fullScreen.getWidth();
        int fh = fullScreen.getHeight();
        int l = 0, t = 0, r = fw, b = fh;
        if (cropRect != null && !cropRect.isEmpty()) {
            l = Math.max(0, Math.min(fw - 1, cropRect.left));
            t = Math.max(0, Math.min(fh - 1, cropRect.top));
            r = Math.max(l + 1, Math.min(fw, cropRect.right));
            b = Math.max(t + 1, Math.min(fh, cropRect.bottom));
        }
        int cw = r - l;
        int ch = b - t;
        Bitmap cropped = (l == 0 && t == 0 && cw == fw && ch == fh)
                ? fullScreen
                : Bitmap.createBitmap(fullScreen, l, t, cw, ch);
        try {
            String name = "zixiao_pic_" + timestamp() + ".png";
            Uri uri = insertMediaEntry(context, name, "image/png");
            try (OutputStream os = context.getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("无法写入相册文件");
                cropped.compress(Bitmap.CompressFormat.PNG, 100, os);
            }
            markMediaReady(context, uri);
            return new SaveResult(uri, "image/png",
                    "已存相册 · 紫霄表情包（" + cw + "×" + ch + "）");
        } finally {
            if (cropped != fullScreen) {
                cropped.recycle();
            }
        }
    }

    static SaveResult saveAnimatedGifSticker(Context context, List<Bitmap> frames, int delayMs)
            throws IOException {
        if (frames == null || frames.isEmpty()) {
            throw new IllegalArgumentException("未采集到动态画面帧");
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256 * 1024);
        GifStickerEncoder.encode(frames, delayMs, baos);
        byte[] gifBytes = baos.toByteArray();

        String name = "zixiao_live_" + timestamp() + ".gif";
        Uri uri = insertMediaEntry(context, name, "image/gif");
        try (OutputStream os = context.getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new IOException("无法写入相册动图");
            os.write(gifBytes);
        }
        markMediaReady(context, uri);

        String sizeStr = gifBytes.length >= 1024 * 1024
                ? String.format(Locale.US, "%.1fMB", gifBytes.length / (1024f * 1024f))
                : Math.max(1, gifBytes.length / 1024) + "KB";
        return new SaveResult(uri, "image/gif",
                "动图表情包已存相册（" + frames.size() + " 帧 · " + sizeStr + "）");
    }

    static void shareSticker(Context context, Uri uri, String mimeType) {
        if (uri == null) return;
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(mimeType == null ? "image/*" : mimeType)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent chooser = Intent.createChooser(send, "发送表情包")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        context.startActivity(chooser);
    }

    private static Uri insertMediaEntry(Context context, String displayName, String mimeType)
            throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_SUBDIR);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("创建相册媒体记录失败");
        }
        return uri;
    }

    private static void markMediaReady(Context context, Uri uri) {
        ContentValues done = new ContentValues();
        done.put(MediaStore.Images.Media.IS_PENDING, 0);
        context.getContentResolver().update(uri, done, null, null);
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }
}
