package org.udon.assistant;

import android.app.assist.AssistContent;
import android.app.assist.AssistStructure;
import android.content.ComponentName;
import android.graphics.Rect;
import android.net.Uri;
import android.service.voice.VoiceInteractionSession;
import android.text.InputType;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Extracts sanitized foreground screen text, coordinates, app package, and web URL
 * from Android's AssistStructure & AssistContent while strictly skipping password fields.
 */
final class AssistContextExtractor {
    private static final int MAX_ITEMS = 90;
    private static final int MAX_SUMMARY_CHARS = 2400;

    static final class TextNode {
        final String text;
        final Rect bounds; // Screen coordinates

        TextNode(String text, Rect bounds) {
            this.text = text;
            this.bounds = bounds;
        }
    }

    static final class ScreenContext {
        final String packageName;
        final String activityTitle;
        final String webUrl;
        final List<TextNode> textNodes;
        final List<Rect> imageBounds;
        final String compactText;

        ScreenContext(String packageName, String activityTitle, String webUrl,
                List<TextNode> textNodes, List<Rect> imageBounds, String compactText) {
            this.packageName = packageName;
            this.activityTitle = activityTitle;
            this.webUrl = webUrl;
            this.textNodes = textNodes;
            this.imageBounds = imageBounds;
            this.compactText = compactText;
        }

        boolean isEmpty() {
            return packageName.isEmpty() && webUrl.isEmpty()
                    && textNodes.isEmpty() && imageBounds.isEmpty();
        }

        /** Compact context summary for summarization, Q&A, or background ComputerControl handoff. */
        String toPromptSummary() {
            StringBuilder sb = new StringBuilder();
            if (!packageName.isEmpty()) {
                sb.append("前台应用包名：").append(packageName);
                if (!activityTitle.isEmpty()) {
                    sb.append("（").append(activityTitle).append("）");
                }
                sb.append('\n');
            }
            if (!webUrl.isEmpty()) {
                sb.append("当前网页链接：").append(webUrl).append('\n');
            }
            if (!compactText.isEmpty()) {
                sb.append("屏幕可见文本摘录：\n").append(compactText);
            }
            return sb.toString().trim();
        }

        /** Normalized [0..1000] text anchors inside {@code cropRect} to assist translation layout. */
        String toNormalizedHints(Rect cropRect, int screenW, int screenH) {
            if (textNodes.isEmpty() || screenW <= 0 || screenH <= 0) return "";
            int cl = cropRect != null && !cropRect.isEmpty() ? cropRect.left : 0;
            int ct = cropRect != null && !cropRect.isEmpty() ? cropRect.top : 0;
            int cw = cropRect != null && !cropRect.isEmpty() ? cropRect.width() : screenW;
            int ch = cropRect != null && !cropRect.isEmpty() ? cropRect.height() : screenH;
            if (cw <= 0 || ch <= 0) return "";

            JSONArray arr = new JSONArray();
            int added = 0;
            for (TextNode n : textNodes) {
                if (added >= 45) break;
                if (n.bounds.isEmpty()) continue;
                int il = Math.max(cl, n.bounds.left);
                int it = Math.max(ct, n.bounds.top);
                int ir = Math.min(cl + cw, n.bounds.right);
                int ib = Math.min(ct + ch, n.bounds.bottom);
                if (ir <= il || ib <= it) continue;
                try {
                    JSONObject item = new JSONObject();
                    item.put("t", n.text.length() > 140 ? n.text.substring(0, 140) : n.text);
                    item.put("box", new JSONArray()
                            .put(Math.round((il - cl) * 1000f / cw))
                            .put(Math.round((it - ct) * 1000f / ch))
                            .put(Math.round((ir - cl) * 1000f / cw))
                            .put(Math.round((ib - ct) * 1000f / ch)));
                    arr.put(item);
                    added++;
                } catch (Exception ignored) {
                }
            }
            return added == 0 ? "" : arr.toString();
        }
    }

    static ScreenContext empty() {
        return new ScreenContext("", "", "", new ArrayList<>(), new ArrayList<>(), "");
    }

    static ScreenContext extract(VoiceInteractionSession.AssistState state) {
        if (state == null) return empty();
        AssistStructure structure = state.getAssistStructure();
        AssistContent content = state.getAssistContent();

        String pkg = "";
        String title = "";
        String webUrl = "";
        if (content != null) {
            Uri uri = content.getWebUri();
            if (uri != null) {
                webUrl = uri.toString();
            }
        }

        List<TextNode> nodes = new ArrayList<>();
        List<Rect> imageBounds = new ArrayList<>();
        StringBuilder compact = new StringBuilder();

        if (structure != null) {
            ComponentName comp = structure.getActivityComponent();
            if (comp != null) {
                pkg = comp.getPackageName() == null ? "" : comp.getPackageName();
            }
            int winCount = structure.getWindowNodeCount();
            for (int w = 0; w < winCount; w++) {
                AssistStructure.WindowNode wn = structure.getWindowNodeAt(w);
                if (wn == null) continue;
                if (title.isEmpty() && wn.getTitle() != null) {
                    title = wn.getTitle().toString().trim();
                }
                AssistStructure.ViewNode root = wn.getRootViewNode();
                if (root != null) {
                    traverse(root, wn.getLeft(), wn.getTop(),
                            wn.getWidth(), wn.getHeight(), nodes, imageBounds, compact);
                }
            }
        }

        return new ScreenContext(pkg, title, webUrl, nodes, imageBounds, compact.toString().trim());
    }

    private static void traverse(AssistStructure.ViewNode node, int parentX, int parentY,
            int winW, int winH, List<TextNode> out, List<Rect> imageBounds,
            StringBuilder compact) {
        if (node == null) return;
        if (node.getVisibility() != View.VISIBLE) return;
        if (isPasswordField(node)) return;

        int left = parentX + node.getLeft() - node.getScrollX();
        int top = parentY + node.getTop() - node.getScrollY();
        int width = node.getWidth();
        int height = node.getHeight();

        String text = extractSafeText(node);
        if (out.size() < MAX_ITEMS && !text.isEmpty() && width > 8 && height > 8) {
            Rect rect = new Rect(left, top, left + width, top + height);
            out.add(new TextNode(text, rect));
            if (compact.length() < MAX_SUMMARY_CHARS) {
                if (compact.length() > 0) compact.append('\n');
                compact.append(text);
            }
        }

        // Collect candidate image / sticker / Fresco DraweeView bounds for one-tap region snapping
        if (imageBounds.size() < 32 && looksLikeImageView(node, width, height, winW, winH)) {
            int l = Math.max(0, left);
            int t = Math.max(0, top);
            int r = winW > 0 ? Math.min(winW, left + width) : (left + width);
            int b = winH > 0 ? Math.min(winH, top + height) : (top + height);
            if (r - l >= 140 && b - t >= 140) {
                imageBounds.add(new Rect(l, t, r, b));
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            traverse(node.getChildAt(i), left, top, winW, winH, out, imageBounds, compact);
        }
    }

    private static boolean looksLikeImageView(AssistStructure.ViewNode node,
            int width, int height, int winW, int winH) {
        if (width < 150 || height < 150) return false;
        // Skip full-screen background containers and ultra-thin banners
        if (winW > 0 && winH > 0 && width > winW * 0.94f && height > winH * 0.85f) return false;
        float ratio = (float) Math.max(width, height) / Math.max(1, Math.min(width, height));
        if (ratio > 3.6f) return false;

        String cls = node.getClassName() == null ? "" : node.getClassName().toLowerCase();
        String id = node.getIdEntry() == null ? "" : node.getIdEntry().toLowerCase();
        if (cls.contains("imageview") || cls.contains("drawee") || cls.contains("gif")
                || cls.contains("sticker") || cls.contains("emoji") || cls.contains("photo")
                || cls.contains("picture") || cls.contains("webp") || cls.contains("lottie")) {
            // Skip tiny circular user avatars (usually <= 145px on 480dpi)
            if ((id.contains("avatar") || id.contains("head") || id.contains("icon"))
                    && width < 210 && height < 210) {
                return false;
            }
            return true;
        }
        return (id.contains("sticker") || id.contains("emoji") || id.contains("comment_image")
                || id.contains("photo") || id.contains("pic") || id.contains("gif"))
                && node.getChildCount() == 0;
    }

    private static boolean isPasswordField(AssistStructure.ViewNode node) {
        int inputType = node.getInputType();
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        if (cls == InputType.TYPE_CLASS_TEXT
                && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            return true;
        }
        return cls == InputType.TYPE_CLASS_NUMBER
                && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    private static String extractSafeText(AssistStructure.ViewNode node) {
        CharSequence t = node.getText();
        if (t == null || t.length() == 0) {
            t = node.getContentDescription();
        }
        if (t == null) return "";
        String clean = t.toString().replace('\r', ' ').trim();
        if (clean.isEmpty()) return "";
        return clean.length() > 240 ? clean.substring(0, 240) + "…" : clean;
    }
}
