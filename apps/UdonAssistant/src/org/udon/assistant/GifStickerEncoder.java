package org.udon.assistant;

import android.graphics.Bitmap;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Self-contained GIF89a animated sticker encoder with adaptive 256-color Median-Cut
 * quantization and O(1) RGB555 lookup table. Optimized for Live Photos / short animated
 * memes (30-45 frames at <=360px encodes in ~150-250ms with zero external dependencies).
 */
final class GifStickerEncoder {
    private static final int MAX_COLORS = 256;

    static void encode(List<Bitmap> frames, int delayMs, OutputStream out) throws IOException {
        if (frames == null || frames.isEmpty()) {
            throw new IllegalArgumentException("没有可编码的画面帧");
        }
        int width = frames.get(0).getWidth();
        int height = frames.get(0).getHeight();
        int delayCs = Math.max(2, Math.round(delayMs / 10f));

        // 1. Build a shared adaptive 256-color palette via Median-Cut across sampled frames
        int[] palette = buildMedianCutPalette(frames);
        byte[] rgb555Lut = buildRgb555Lookup(palette);

        // 2. GIF89a Header
        writeAscii(out, "GIF89a");

        // 3. Logical Screen Descriptor (Global Color Table, 256 colors = 2^(7+1))
        writeShort(out, width);
        writeShort(out, height);
        out.write(0xF7); // GCT flag=1, color res=7, sort=0, size of GCT=7 (256 entries)
        out.write(0);    // Background color index
        out.write(0);    // Pixel aspect ratio

        // 4. Global Color Table (256 * 3 bytes)
        for (int i = 0; i < MAX_COLORS; i++) {
            int c = palette[i];
            out.write((c >> 16) & 0xFF);
            out.write((c >> 8) & 0xFF);
            out.write(c & 0xFF);
        }

        // 5. NETSCAPE2.0 Infinite Loop Application Extension
        out.write(0x21);
        out.write(0xFF);
        out.write(11);
        writeAscii(out, "NETSCAPE2.0");
        out.write(3);
        out.write(1);
        writeShort(out, 0); // 0 = loop forever
        out.write(0);

        // 6. Encode each frame
        int[] pixels = new int[width * height];
        byte[] indices = new byte[width * height];
        for (int f = 0; f < frames.size(); f++) {
            Bitmap bmp = frames.get(f);
            if (bmp == null || bmp.isRecycled()) continue;
            if (bmp.getWidth() != width || bmp.getHeight() != height) {
                Bitmap resized = Bitmap.createScaledBitmap(bmp, width, height, true);
                resized.getPixels(pixels, 0, width, 0, 0, width, height);
                resized.recycle();
            } else {
                bmp.getPixels(pixels, 0, width, 0, 0, width, height);
            }

            for (int i = 0; i < pixels.length; i++) {
                int c = pixels[i];
                int key = (((c >> 19) & 0x1F) << 10)
                        | (((c >> 11) & 0x1F) << 5)
                        | ((c >> 3) & 0x1F);
                indices[i] = rgb555Lut[key];
            }

            // Graphic Control Extension
            out.write(0x21);
            out.write(0xF9);
            out.write(4);
            out.write(0x04); // disposal = do not dispose (overwrite opaque frame)
            writeShort(out, delayCs);
            out.write(0);    // transparent color index (unused)
            out.write(0);

            // Image Descriptor
            out.write(0x2C);
            writeShort(out, 0);
            writeShort(out, 0);
            writeShort(out, width);
            writeShort(out, height);
            out.write(0); // no local color table, non-interlaced

            // LZW Compressed Image Data (minCodeSize = 8)
            writeLzwData(out, indices, 8);
        }

        // 7. GIF Trailer
        out.write(0x3B);
        out.flush();
    }

    private static final class ColorBox {
        final int[] hist;
        final int[] keys;
        int start;
        int end;
        int count;
        int minR, maxR, minG, maxG, minB, maxB;

        ColorBox(int[] hist, int[] keys, int start, int end) {
            this.hist = hist;
            this.keys = keys;
            this.start = start;
            this.end = end;
            recomputeBounds();
        }

        void recomputeBounds() {
            minR = minG = minB = 31;
            maxR = maxG = maxB = 0;
            count = 0;
            for (int i = start; i < end; i++) {
                int k = keys[i];
                int r = (k >> 10) & 31;
                int g = (k >> 5) & 31;
                int b = k & 31;
                if (r < minR) minR = r;
                if (r > maxR) maxR = r;
                if (g < minG) minG = g;
                if (g > maxG) maxG = g;
                if (b < minB) minB = b;
                if (b > maxB) maxB = b;
                count += hist[k];
            }
        }

        int longestChannel() {
            int dr = maxR - minR;
            int dg = maxG - minG;
            int db = maxB - minB;
            if (dg >= dr && dg >= db) return 1;
            if (dr >= dg && dr >= db) return 0;
            return 2;
        }

        int spreadScore() {
            if (end - start <= 1) return 0;
            int maxSpan = Math.max(maxR - minR, Math.max(maxG - minG, maxB - minB));
            return maxSpan * count;
        }

        int averageColor() {
            long sr = 0, sg = 0, sb = 0, total = 0;
            for (int i = start; i < end; i++) {
                int k = keys[i];
                int w = hist[k];
                sr += ((k >> 10) & 31) * (long) w;
                sg += ((k >> 5) & 31) * (long) w;
                sb += (k & 31) * (long) w;
                total += w;
            }
            if (total == 0) return 0xFF000000;
            int r = (int) Math.min(255, (sr * 255) / (total * 31));
            int g = (int) Math.min(255, (sg * 255) / (total * 31));
            int b = (int) Math.min(255, (sb * 255) / (total * 31));
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    private static int[] buildMedianCutPalette(List<Bitmap> frames) {
        int[] hist = new int[32768];
        int stepFrame = Math.max(1, frames.size() / 12);
        int[] row = null;
        for (int f = 0; f < frames.size(); f += stepFrame) {
            Bitmap b = frames.get(f);
            if (b == null || b.isRecycled()) continue;
            int w = b.getWidth();
            int h = b.getHeight();
            if (row == null || row.length < w) row = new int[w];
            int yStep = Math.max(1, h / 120);
            int xStep = Math.max(1, w / 120);
            for (int y = 0; y < h; y += yStep) {
                b.getPixels(row, 0, w, 0, y, w, 1);
                for (int x = 0; x < w; x += xStep) {
                    int c = row[x];
                    int key = (((c >> 19) & 0x1F) << 10)
                            | (((c >> 11) & 0x1F) << 5)
                            | ((c >> 3) & 0x1F);
                    hist[key]++;
                }
            }
        }

        int unique = 0;
        for (int i = 0; i < hist.length; i++) {
            if (hist[i] > 0) unique++;
        }
        int[] keys = new int[Math.max(1, unique)];
        int idx = 0;
        for (int i = 0; i < hist.length; i++) {
            if (hist[i] > 0) keys[idx++] = i;
        }

        List<ColorBox> boxes = new ArrayList<>(MAX_COLORS);
        if (unique > 0) {
            boxes.add(new ColorBox(hist, keys, 0, unique));
        }

        while (boxes.size() < MAX_COLORS) {
            int bestIdx = -1;
            int bestScore = 0;
            for (int i = 0; i < boxes.size(); i++) {
                int s = boxes.get(i).spreadScore();
                if (s > bestScore) {
                    bestScore = s;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            ColorBox box = boxes.get(bestIdx);
            int ch = box.longestChannel();
            sortKeysByChannel(keys, box.start, box.end, ch);

            int half = box.count / 2;
            int acc = 0;
            int split = box.start + 1;
            for (int i = box.start; i < box.end - 1; i++) {
                acc += hist[keys[i]];
                if (acc >= half) {
                    split = i + 1;
                    break;
                }
            }
            ColorBox right = new ColorBox(hist, keys, split, box.end);
            box.end = split;
            box.recomputeBounds();
            boxes.add(right);
        }

        int[] palette = new int[MAX_COLORS];
        for (int i = 0; i < boxes.size(); i++) {
            palette[i] = boxes.get(i).averageColor();
        }
        return palette;
    }

    private static void sortKeysByChannel(int[] keys, int start, int end, int channel) {
        // Bucket counting sort across 32 levels (O(N), zero boxing allocations)
        int[] counts = new int[32];
        int shift = (channel == 0) ? 10 : (channel == 1 ? 5 : 0);
        for (int i = start; i < end; i++) {
            counts[(keys[i] >> shift) & 31]++;
        }
        int[] offsets = new int[32];
        int sum = 0;
        for (int i = 0; i < 32; i++) {
            offsets[i] = sum;
            sum += counts[i];
        }
        int[] tmp = new int[end - start];
        for (int i = start; i < end; i++) {
            int b = (keys[i] >> shift) & 31;
            tmp[offsets[b]++] = keys[i];
        }
        System.arraycopy(tmp, 0, keys, start, tmp.length);
    }

    private static byte[] buildRgb555Lookup(int[] palette) {
        int[] pr = new int[MAX_COLORS];
        int[] pg = new int[MAX_COLORS];
        int[] pb = new int[MAX_COLORS];
        for (int i = 0; i < MAX_COLORS; i++) {
            pr[i] = (palette[i] >> 16) & 0xFF;
            pg[i] = (palette[i] >> 8) & 0xFF;
            pb[i] = palette[i] & 0xFF;
        }
        byte[] lut = new byte[32768];
        for (int r5 = 0; r5 < 32; r5++) {
            int r = (r5 * 255) / 31;
            for (int g5 = 0; g5 < 32; g5++) {
                int g = (g5 * 255) / 31;
                for (int b5 = 0; b5 < 32; b5++) {
                    int b = (b5 * 255) / 31;
                    int best = 0;
                    int bestDist = Integer.MAX_VALUE;
                    for (int p = 0; p < MAX_COLORS; p++) {
                        int dr = r - pr[p];
                        int dg = g - pg[p];
                        int db = b - pb[p];
                        int dist = dr * dr * 2 + dg * dg * 4 + db * db;
                        if (dist < bestDist) {
                            bestDist = dist;
                            best = p;
                            if (dist == 0) break;
                        }
                    }
                    lut[(r5 << 10) | (g5 << 5) | b5] = (byte) best;
                }
            }
        }
        return lut;
    }

    private static void writeLzwData(OutputStream out, byte[] pixels, int minCodeSize)
            throws IOException {
        out.write(minCodeSize);
        int clearCode = 1 << minCodeSize;
        int eoiCode = clearCode + 1;
        int nextCode = eoiCode + 1;
        int codeSize = minCodeSize + 1;
        int maxCodeForSize = (1 << codeSize);

        // Open-addressed hash table (size 8192) for fast LZW dictionary lookup
        final int tableSize = 8192;
        int[] hashKey = new int[tableSize];
        int[] hashVal = new int[tableSize];
        Arrays.fill(hashKey, -1);

        BitSubBlockWriter bits = new BitSubBlockWriter(out);
        bits.writeCode(clearCode, codeSize);

        int prefix = pixels[0] & 0xFF;
        for (int i = 1; i < pixels.length; i++) {
            int k = pixels[i] & 0xFF;
            int combined = (prefix << 8) | k;
            int slot = ((prefix << 5) ^ k) & (tableSize - 1);
            int found = -1;
            while (hashKey[slot] != -1) {
                if (hashKey[slot] == combined) {
                    found = hashVal[slot];
                    break;
                }
                slot = (slot + 1) & (tableSize - 1);
            }
            if (found >= 0) {
                prefix = found;
            } else {
                bits.writeCode(prefix, codeSize);
                if (nextCode < 4096) {
                    hashKey[slot] = combined;
                    hashVal[slot] = nextCode++;
                    if (nextCode > maxCodeForSize && codeSize < 12) {
                        codeSize++;
                        maxCodeForSize = (1 << codeSize);
                    }
                } else {
                    bits.writeCode(clearCode, codeSize);
                    Arrays.fill(hashKey, -1);
                    nextCode = eoiCode + 1;
                    codeSize = minCodeSize + 1;
                    maxCodeForSize = (1 << codeSize);
                }
                prefix = k;
            }
        }
        bits.writeCode(prefix, codeSize);
        bits.writeCode(eoiCode, codeSize);
        bits.finish();
    }

    private static final class BitSubBlockWriter {
        private final OutputStream mOut;
        private final byte[] mBlock = new byte[255];
        private int mBlockLen = 0;
        private int mBitBuf = 0;
        private int mBitCount = 0;

        BitSubBlockWriter(OutputStream out) {
            mOut = out;
        }

        void writeCode(int code, int bits) throws IOException {
            mBitBuf |= (code << mBitCount);
            mBitCount += bits;
            while (mBitCount >= 8) {
                emitByte(mBitBuf & 0xFF);
                mBitBuf >>>= 8;
                mBitCount -= 8;
            }
        }

        void finish() throws IOException {
            if (mBitCount > 0) {
                emitByte(mBitBuf & 0xFF);
                mBitBuf = 0;
                mBitCount = 0;
            }
            if (mBlockLen > 0) {
                flushBlock();
            }
            mOut.write(0); // Block terminator
        }

        private void emitByte(int b) throws IOException {
            mBlock[mBlockLen++] = (byte) b;
            if (mBlockLen == 255) {
                flushBlock();
            }
        }

        private void flushBlock() throws IOException {
            mOut.write(mBlockLen);
            mOut.write(mBlock, 0, mBlockLen);
            mBlockLen = 0;
        }
    }

    private static void writeShort(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeAscii(OutputStream out, String s) throws IOException {
        for (int i = 0; i < s.length(); i++) {
            out.write(s.charAt(i));
        }
    }
}
