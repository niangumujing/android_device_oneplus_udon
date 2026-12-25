package org.udon.assistant;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;

/**
 * Shared Warm Porcelain (Light) & Matte Obsidian (Dark) design tokens used across
 * MainActivity and the non-intrusive VoiceInteraction overlay UI.
 */
final class UdonTheme {
    static final Typeface FONT_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface FONT_REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);

    final boolean isDark;
    final int bg;
    final int surface;
    final int surfaceAlt;
    final int surfaceElevated;
    final int hairline;
    final int drawerBg;
    final int textPrimary;
    final int textSecondary;
    final int textMuted;
    final int accent;
    final int accentSoft;
    final int sendBg;
    final int sendFg;
    final int green;
    final int amber;
    final int red;

    private UdonTheme(boolean dark) {
        this.isDark = dark;
        if (dark) {
            bg = Color.parseColor("#0D0D0F");
            surface = Color.parseColor("#17171A");
            surfaceAlt = Color.parseColor("#232328");
            surfaceElevated = Color.parseColor("#CC181820");
            hairline = Color.parseColor("#44FFFFFF");
            drawerBg = Color.parseColor("#111114");
            textPrimary = Color.parseColor("#F4F4F6");
            textSecondary = Color.parseColor("#9A9AA3");
            textMuted = Color.parseColor("#65656E");
            accent = Color.parseColor("#E2704A");
            accentSoft = Color.parseColor("#2EE2704A");
            sendBg = Color.parseColor("#F4F4F6");
            sendFg = Color.parseColor("#0D0D0F");
            green = Color.parseColor("#34D399");
            amber = Color.parseColor("#F59E0B");
            red = Color.parseColor("#F87171");
        } else {
            bg = Color.parseColor("#F7F6F2");
            surface = Color.parseColor("#FFFFFF");
            surfaceAlt = Color.parseColor("#ECEAE3");
            surfaceElevated = Color.parseColor("#D6FAF9F5");
            hairline = Color.parseColor("#99FFFFFF");
            drawerBg = Color.parseColor("#F1EFE9");
            textPrimary = Color.parseColor("#161618");
            textSecondary = Color.parseColor("#6B6A66");
            textMuted = Color.parseColor("#9C9A94");
            accent = Color.parseColor("#D45B35");
            accentSoft = Color.parseColor("#22D45B35");
            sendBg = Color.parseColor("#161618");
            sendFg = Color.parseColor("#FFFFFF");
            green = Color.parseColor("#16A34A");
            amber = Color.parseColor("#D97706");
            red = Color.parseColor("#DC2626");
        }
    }

    static UdonTheme resolve(Context context) {
        int pref = TaskStore.getThemeMode(context);
        boolean sysDark = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        return new UdonTheme(pref == 2 || (pref == 0 && sysDark));
    }

    static GradientDrawable roundRect(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (stroke != Color.TRANSPARENT && strokePx > 0) {
            d.setStroke(strokePx, stroke);
        }
        return d;
    }

    static GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    static int dp(Context context, int v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }
}
