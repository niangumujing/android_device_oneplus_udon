package org.udon.assistant;

import android.graphics.Rect;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;

import java.util.ArrayDeque;

/** Flattens a hidden-display accessibility tree into compact rows for the vision/action model. */
final class TreeDump {
    static final int FLAG_CLICKABLE = 1;
    static final int FLAG_LONG_CLICKABLE = 2;
    static final int FLAG_EDITABLE = 4;
    static final int FLAG_SCROLLABLE = 8;
    static final int FLAG_CHECKED = 16;
    static final int FLAG_SENSITIVE = 32;

    private static final int FLAG_ACTIONABLE = FLAG_CLICKABLE | FLAG_LONG_CLICKABLE
            | FLAG_EDITABLE | FLAG_SCROLLABLE | FLAG_CHECKED;

    private static final int MAX_DEPTH = 60;
    private static final int MAX_TEXT = 60;

    private final SparseArray<AccessibilityNodeInfo> mById = new SparseArray<>();
    private long mEpoch;
    private int mNextId = 1;
    private boolean mTruncated;

    synchronized void invalidate() {
        mById.clear();
        mTruncated = false;
        mEpoch++;
    }

    synchronized JSONArray snapshot(AccessibilityNodeInfo root, boolean interactiveOnly,
            int maxNodes) {
        mById.clear();
        mTruncated = false;
        JSONArray rows = new JSONArray();
        if (root == null) return rows;
        mEpoch++;

        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        queue.add(root);
        depths.add(0);

        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.poll();
            int depth = depths.poll();
            if (node == null || !node.isVisibleToUser()) continue;

            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (bounds.width() <= 0 || bounds.height() <= 0) {
                if (depth < MAX_DEPTH) enqueueChildren(node, queue, depths, depth);
                continue;
            }

            int flags = flags(node);
            boolean actionable = (flags & FLAG_ACTIONABLE) != 0;
            String text = textOf(node);
            if (actionable && text.isEmpty()) {
                text = descendantText(node, 0);
            }
            boolean interesting = actionable || !text.isEmpty();
            if (interesting && (!interactiveOnly || actionable)) {
                if (rows.length() >= maxNodes) {
                    mTruncated = true;
                    break;
                }
                int id = mNextId++;
                mById.put(id, node);
                JSONArray rect = new JSONArray()
                        .put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom);
                rows.put(new JSONArray()
                        .put(id)
                        .put(shortClass(node))
                        .put(text)
                        .put(resourceName(node))
                        .put(rect)
                        .put(flags));
            }
            if (depth < MAX_DEPTH) enqueueChildren(node, queue, depths, depth);
        }
        return rows;
    }

    private static void enqueueChildren(AccessibilityNodeInfo node,
            ArrayDeque<AccessibilityNodeInfo> queue, ArrayDeque<Integer> depths, int depth) {
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                queue.add(child);
                depths.add(depth + 1);
            }
        }
    }

    private static String descendantText(AccessibilityNodeInfo node, int depth) {
        if (depth > 4) return "";
        int count = node.getChildCount();
        for (int i = 0; i < count && i < 32; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null || !child.isVisibleToUser()) continue;
            String text = textOf(child);
            if (!text.isEmpty()) return text;
            text = descendantText(child, depth + 1);
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    synchronized AccessibilityNodeInfo node(int id, long expectedEpoch) {
        if (expectedEpoch != mEpoch) {
            throw new IllegalStateException("stale_observation");
        }
        AccessibilityNodeInfo node = mById.get(id);
        if (node == null || !node.refresh()) {
            throw new IllegalStateException("node_gone:" + id + "@epoch:" + mEpoch);
        }
        return node;
    }

    synchronized long epoch() {
        return mEpoch;
    }

    synchronized boolean truncated() {
        return mTruncated;
    }

    static int flags(AccessibilityNodeInfo node) {
        int flags = 0;
        if (node.isClickable()) flags |= FLAG_CLICKABLE;
        if (node.isLongClickable()) flags |= FLAG_LONG_CLICKABLE;
        if (node.isEditable()) flags |= FLAG_EDITABLE;
        if (node.isScrollable()) flags |= FLAG_SCROLLABLE;
        if (node.isChecked()) flags |= FLAG_CHECKED;
        try {
            if (node.isAccessibilityDataSensitive()) flags |= FLAG_SENSITIVE;
        } catch (Throwable ignored) {
        }
        return flags;
    }

    static String textOf(AccessibilityNodeInfo node) {
        CharSequence text = node.getText();
        if (text == null || text.length() == 0) text = node.getContentDescription();
        if (text == null || text.length() == 0) return "";
        if (node.isPassword()) return "<redacted>";
        String s = String.valueOf(text).replace('\n', ' ').trim();
        return s.length() <= MAX_TEXT ? s : s.substring(0, MAX_TEXT) + "…";
    }

    private static String shortClass(AccessibilityNodeInfo node) {
        CharSequence c = node.getClassName();
        String s = c == null ? "" : String.valueOf(c);
        if (s.startsWith("android.widget.")) return s.substring("android.widget.".length());
        if (s.startsWith("android.view.")) return s.substring("android.view.".length());
        return s;
    }

    static String resourceName(AccessibilityNodeInfo node) {
        String name = node.getViewIdResourceName();
        if (name == null) return "";
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }
}
