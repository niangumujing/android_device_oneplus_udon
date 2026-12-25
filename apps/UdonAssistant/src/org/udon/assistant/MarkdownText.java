package org.udon.assistant;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

/**
 * Lightweight zero-dependency Markdown-to-Spannable formatter for clean AI output display:
 * - Headings (# / ## / ###) -> bold larger text
 * - Bullet lines (* / -) -> crisp "• " bullets
 * - **bold** -> native bold span
 * - `inline code` -> monospace pill tint
 */
final class MarkdownText {
    static CharSequence format(String raw, int codeBgColor) {
        if (raw == null || raw.isEmpty()) return "";
        String[] lines = raw.replace("\r\n", "\n").split("\n", -1);
        SpannableStringBuilder out = new SpannableStringBuilder();
        boolean inCodeFence = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence;
                continue;
            }
            if (out.length() > 0) {
                out.append('\n');
            }
            if (inCodeFence) {
                int s = out.length();
                out.append(line);
                out.setSpan(new TypefaceSpan("monospace"), s, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(codeBgColor), s, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }

            // Headings
            int headingLevel = 0;
            while (headingLevel < trimmed.length() && trimmed.charAt(headingLevel) == '#') {
                headingLevel++;
            }
            if (headingLevel > 0 && headingLevel <= 4
                    && trimmed.length() > headingLevel && trimmed.charAt(headingLevel) == ' ') {
                String title = trimmed.substring(headingLevel + 1).trim();
                int s = out.length();
                appendInline(out, title, codeBgColor);
                out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(headingLevel <= 2 ? 1.10f : 1.04f),
                        s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }

            // Unordered bullets ("* ", "- ", "+ ")
            String content = line;
            if (trimmed.startsWith("* ") || trimmed.startsWith("- ") || trimmed.startsWith("+ ")) {
                out.append("• ");
                content = trimmed.substring(2).trim();
            }
            appendInline(out, content, codeBgColor);
        }
        return out;
    }

    private static void appendInline(SpannableStringBuilder out, String text, int codeBgColor) {
        int n = text.length();
        int i = 0;
        while (i < n) {
            // Bold: **text**
            if (i + 1 < n && text.charAt(i) == '*' && text.charAt(i + 1) == '*') {
                int close = text.indexOf("**", i + 2);
                if (close > i + 2) {
                    int s = out.length();
                    appendInline(out, text.substring(i + 2, close), codeBgColor);
                    out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = close + 2;
                    continue;
                }
            }
            // Inline code: `code`
            if (text.charAt(i) == '`') {
                int close = text.indexOf('`', i + 1);
                if (close > i + 1) {
                    int s = out.length();
                    out.append(' ').append(text.substring(i + 1, close)).append(' ');
                    out.setSpan(new TypefaceSpan("monospace"), s, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new BackgroundColorSpan(codeBgColor), s, out.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = close + 1;
                    continue;
                }
            }
            out.append(text.charAt(i));
            i++;
        }
    }
}
