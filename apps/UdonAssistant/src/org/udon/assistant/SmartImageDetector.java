package org.udon.assistant;

import android.graphics.Bitmap;
import android.graphics.Rect;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Fast on-device (~10-20ms, zero network/token) image & sticker region detector.
 * Combines two complementary signals:
 * 1. View hierarchy image bounds from AssistStructure (ImageView, Fresco DraweeView, etc.)
 * 2. Pixel-level connected-region & color-variance analysis over a downsampled screenshot to
 *    catch stickers/images inside custom-drawn feeds (e.g. Douyin comments, WebViews, chats).
 * Also provides {@link #refineTightBounds} to snap any rough crop tightly onto the actual
 * image edges by trimming surrounding uniform background margins.
 */
final class SmartImageDetector {
    private static final int GRID_W = 160;

    static List<Rect> detectCandidates(Bitmap screen, List<Rect> assistImageBounds) {
        List<Rect> results = new ArrayList<>();
        if (screen == null || screen.isRecycled()) return results;
        int fw = screen.getWidth();
        int fh = screen.getHeight();
        if (fw < 200 || fh < 200) return results;

        // 1. Keep valid AssistStructure image candidates first (highest precision for native feeds)
        if (assistImageBounds != null) {
            for (Rect r : assistImageBounds) {
                if (r == null) continue;
                Rect clamped = new Rect(
                        Math.max(0, r.left),
                        Math.max(0, r.top),
                        Math.min(fw, r.right),
                        Math.min(fh, r.bottom));
                if (isPlausibleImageRect(clamped, fw, fh) && hasVisualRichness(screen, clamped)) {
                    Rect tight = refineTightBounds(screen, clamped);
                    if (isPlausibleImageRect(tight, fw, fh)) {
                        addIfDistinct(results, tight);
                    }
                }
            }
        }

        // 2. Pixel-level connected-component scan to find images/stickers even without AssistStructure
        List<Rect> visual = detectVisualBlocks(screen);
        for (Rect v : visual) {
            Rect tight = refineTightBounds(screen, v);
            if (isPlausibleImageRect(tight, fw, fh) && hasVisualRichness(screen, tight)) {
                addIfDistinct(results, tight);
            }
        }

        // Sort top-to-bottom, left-to-right for predictable UX
        Collections.sort(results, Comparator
                .comparingInt((Rect r) -> r.top / 120)
                .thenComparingInt(r -> r.left));
        if (results.size() > 14) {
            return new ArrayList<>(results.subList(0, 14));
        }
        return results;
    }

    /**
     * Trims uniform/solid background strips (e.g. white or dark comment background padding)
     * from all four sides of {@code rough} so extracted stickers have crisp, clean edges.
     */
    static Rect refineTightBounds(Bitmap screen, Rect rough) {
        if (screen == null || screen.isRecycled() || rough == null || rough.isEmpty()) {
            return rough;
        }
        int fw = screen.getWidth();
        int fh = screen.getHeight();
        int l = Math.max(0, Math.min(fw - 1, rough.left));
        int t = Math.max(0, Math.min(fh - 1, rough.top));
        int r = Math.max(l + 1, Math.min(fw, rough.right));
        int b = Math.max(t + 1, Math.min(fh, rough.bottom));
        int cw = r - l;
        int ch = b - t;
        if (cw < 80 || ch < 80) return new Rect(l, t, r, b);

        // Estimate the dominant background color along the outer border of the rough selection
        int bg = sampleBorderMedianColor(screen, l, t, r, b);
        int maxTrimX = cw / 3;
        int maxTrimY = ch / 3;
        int step = Math.max(2, Math.min(cw, ch) / 90);

        int nl = l;
        while (nl - l < maxTrimX && isUniformColumn(screen, nl, t, b, bg, step)) nl += step;
        int nr = r;
        while (r - nr < maxTrimX && isUniformColumn(screen, nr - 1, t, b, bg, step)) nr -= step;
        int nt = t;
        while (nt - t < maxTrimY && isUniformRow(screen, nt, nl, nr, bg, step)) nt += step;
        int nb = b;
        while (b - nb < maxTrimY && isUniformRow(screen, nb - 1, nl, nr, bg, step)) nb -= step;

        if (nr - nl < 60 || nb - nt < 60) {
            return new Rect(l, t, r, b);
        }
        return new Rect(nl, nt, nr, nb);
    }

    private static List<Rect> detectVisualBlocks(Bitmap screen) {
        int fw = screen.getWidth();
        int fh = screen.getHeight();
        int gw = GRID_W;
        int gh = Math.max(60, Math.round((float) fh * gw / fw));

        Bitmap small = Bitmap.createScaledBitmap(screen, gw, gh, true);
        int[] px = new int[gw * gh];
        try {
            small.getPixels(px, 0, gw, 0, 0, gw, gh);
        } finally {
            small.recycle();
        }

        // Compute per-row dominant background color (handles split dark video + white comment sheet!)
        int[] rowBg = new int[gh];
        int[] hist = new int[4096]; // 4-bit per channel quantized color
        for (int y = 0; y < gh; y++) {
            int rowOff = y * gw;
            int bestKey = 0;
            int bestCnt = 0;
            // Clear only touched bins via simple full clear every row (4096 ints = tiny)
            java.util.Arrays.fill(hist, 0);
            for (int x = 0; x < gw; x++) {
                int c = px[rowOff + x];
                int key = (((c >> 20) & 0xF) << 8)
                        | (((c >> 12) & 0xF) << 4)
                        | ((c >> 4) & 0xF);
                int cnt = ++hist[key];
                if (cnt > bestCnt) {
                    bestCnt = cnt;
                    bestKey = key;
                }
            }
            int r = ((bestKey >> 8) & 0xF) * 17;
            int g = ((bestKey >> 4) & 0xF) * 17;
            int b = (bestKey & 0xF) * 17;
            rowBg[y] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        // Mark pixels that clearly differ from their row's background color
        boolean[] fg = new boolean[gw * gh];
        int statusCutY = Math.max(4, Math.round(gh * 0.045f));
        int navCutY = Math.min(gh - 2, Math.round(gh * 0.955f));
        for (int y = statusCutY; y < navCutY; y++) {
            int bg = rowBg[y];
            int rowOff = y * gw;
            for (int x = 1; x < gw - 1; x++) {
                if (colorDist(px[rowOff + x], bg) > 34) {
                    fg[rowOff + x] = true;
                }
            }
        }

        // Morphological 3x3 close (dilate then erode) to fill interior holes in stickers/images
        // while keeping separate stickers apart, and remove thin 1px text strokes via 2-pass erode.
        boolean[] dense = new boolean[gw * gh];
        for (int y = statusCutY + 1; y < navCutY - 1; y++) {
            for (int x = 2; x < gw - 2; x++) {
                int count = 0;
                for (int dy = -2; dy <= 2; dy++) {
                    int ro = (y + dy) * gw;
                    for (int dx = -2; dx <= 2; dx++) {
                        if (fg[ro + x + dx]) count++;
                    }
                }
                // Text lines have sparse fg density; solid images/stickers have high 5x5 fill (>=16/25)
                if (count >= 16) {
                    dense[y * gw + x] = true;
                }
            }
        }

        // Connected components on dense foreground mask
        boolean[] visited = new boolean[gw * gh];
        ArrayDeque<Integer> q = new ArrayDeque<>();
        List<Rect> out = new ArrayList<>();
        float sx = (float) fw / gw;
        float sy = (float) fh / gh;

        for (int y = statusCutY; y < navCutY; y++) {
            for (int x = 1; x < gw - 1; x++) {
                int start = y * gw + x;
                if (!dense[start] || visited[start]) continue;
                visited[start] = true;
                q.clear();
                q.add(start);
                int minX = x, maxX = x, minY = y, maxY = y, area = 0;
                while (!q.isEmpty()) {
                    int idx = q.poll();
                    int cx = idx % gw;
                    int cy = idx / gw;
                    area++;
                    if (cx < minX) minX = cx;
                    if (cx > maxX) maxX = cx;
                    if (cy < minY) minY = cy;
                    if (cy > maxY) maxY = cy;

                    int[] nbrs = {idx - 1, idx + 1, idx - gw, idx + gw};
                    for (int n : nbrs) {
                        if (n >= 0 && n < dense.length && dense[n] && !visited[n]) {
                            visited[n] = true;
                            q.add(n);
                        }
                    }
                }
                int bw = maxX - minX + 1;
                int bh = maxY - minY + 1;
                float fillRatio = (float) area / Math.max(1, bw * bh);
                // Plausible image/sticker blob: substantial size, solid rectangular-ish fill
                if (bw >= 18 && bh >= 18 && fillRatio >= 0.36f) {
                    int pad = 3;
                    int l = Math.max(0, Math.round((minX - pad) * sx));
                    int t = Math.max(0, Math.round((minY - pad) * sy));
                    int r = Math.min(fw, Math.round((maxX + 1 + pad) * sx));
                    int b = Math.min(fh, Math.round((maxY + 1 + pad) * sy));
                    Rect rect = new Rect(l, t, r, b);
                    if (isPlausibleImageRect(rect, fw, fh)) {
                        out.add(rect);
                    }
                }
            }
        }
        return out;
    }

    /** Rejects plain monochrome text boxes or solid buttons; images/stickers have color/luma variety. */
    private static boolean hasVisualRichness(Bitmap screen, Rect rect) {
        int stepX = Math.max(4, rect.width() / 24);
        int stepY = Math.max(4, rect.height() / 24);
        int[] buckets = new int[512]; // 3-bit per channel
        int distinct = 0;
        int samples = 0;
        long edgeEnergy = 0;
        int prev = screen.getPixel(rect.left, rect.top);
        for (int y = rect.top; y < rect.bottom; y += stepY) {
            for (int x = rect.left; x < rect.right; x += stepX) {
                int c = screen.getPixel(x, y);
                int k = (((c >> 21) & 7) << 6) | (((c >> 13) & 7) << 3) | ((c >> 5) & 7);
                if (buckets[k]++ == 0) distinct++;
                edgeEnergy += colorDist(c, prev);
                prev = c;
                samples++;
            }
        }
        if (samples < 16) return false;
        return distinct >= 5 && (edgeEnergy / samples) >= 14;
    }

    private static boolean isPlausibleImageRect(Rect r, int fw, int fh) {
        int w = r.width();
        int h = r.height();
        if (w < fw * 0.13f || h < fw * 0.13f) return false;
        if (w > fw * 0.96f && h > fh * 0.78f) return false;
        float aspect = (float) Math.max(w, h) / Math.max(1, Math.min(w, h));
        return aspect <= 3.2f;
    }

    private static void addIfDistinct(List<Rect> list, Rect candidate) {
        for (Rect existing : list) {
            if (iou(existing, candidate) > 0.52f) return;
        }
        list.add(candidate);
    }

    private static float iou(Rect a, Rect b) {
        int il = Math.max(a.left, b.left);
        int it = Math.max(a.top, b.top);
        int ir = Math.min(a.right, b.right);
        int ib = Math.min(a.bottom, b.bottom);
        if (ir <= il || ib <= it) return 0f;
        float inter = (float) (ir - il) * (ib - it);
        float union = (float) a.width() * a.height() + (float) b.width() * b.height() - inter;
        return union <= 0f ? 0f : inter / union;
    }

    private static int sampleBorderMedianColor(Bitmap bmp, int l, int t, int r, int b) {
        int[] samples = new int[16];
        int n = 0;
        int w = r - l;
        int h = b - t;
        for (int i = 0; i < 4; i++) {
            int x = l + (w * (i * 2 + 1)) / 8;
            int y = t + (h * (i * 2 + 1)) / 8;
            samples[n++] = bmp.getPixel(Math.min(r - 1, x), t);
            samples[n++] = bmp.getPixel(Math.min(r - 1, x), b - 1);
            samples[n++] = bmp.getPixel(l, Math.min(b - 1, y));
            samples[n++] = bmp.getPixel(r - 1, Math.min(b - 1, y));
        }
        // Pick the sample with minimum total color distance to others (medoid)
        int best = samples[0];
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            long sum = 0;
            for (int j = 0; j < n; j++) sum += colorDist(samples[i], samples[j]);
            if (sum < bestScore) {
                bestScore = sum;
                best = samples[i];
            }
        }
        return best;
    }

    private static boolean isUniformRow(Bitmap bmp, int y, int l, int r, int bg, int step) {
        int total = 0;
        int match = 0;
        for (int x = l; x < r; x += step) {
            total++;
            if (colorDist(bmp.getPixel(x, y), bg) <= 26) match++;
        }
        return total > 0 && match * 100 >= total * 92;
    }

    private static boolean isUniformColumn(Bitmap bmp, int x, int t, int b, int bg, int step) {
        int total = 0;
        int match = 0;
        for (int y = t; y < b; y += step) {
            total++;
            if (colorDist(bmp.getPixel(x, y), bg) <= 26) match++;
        }
        return total > 0 && match * 100 >= total * 92;
    }

    private static int colorDist(int c1, int c2) {
        int dr = Math.abs(((c1 >> 16) & 0xFF) - ((c2 >> 16) & 0xFF));
        int dg = Math.abs(((c1 >> 8) & 0xFF) - ((c2 >> 8) & 0xFF));
        int db = Math.abs((c1 & 0xFF) - (c2 & 0xFF));
        return (dr * 3 + dg * 4 + db * 2) / 9;
    }
}
