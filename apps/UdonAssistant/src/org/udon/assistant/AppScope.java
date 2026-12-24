package org.udon.assistant;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/** Discovers installed launchable apps and matches user task text to an initial target package. */
final class AppScope {
    private static final String[][] ALIASES = {
            {"微信", "com.tencent.mm"},
            {"wechat", "com.tencent.mm"},
            {"qq", "com.tencent.mobileqq"},
            {"淘宝", "com.taobao.taobao"},
            {"京东", "com.jingdong.app.mall"},
            {"美团", "com.sankuai.meituan"},
            {"拼多多", "com.xunmeng.pinduoduo"},
            {"抖音", "com.ss.android.ugc.aweme"},
            {"小红书", "com.xingin.xhs"},
            {"支付宝", "com.eg.android.AlipayGphone"},
            {"哔哩哔哩", "tv.danmaku.bili"},
            {"b站", "tv.danmaku.bili"},
            {"bilibili", "tv.danmaku.bili"},
            {"高德", "com.autonavi.minimap"},
            {"百度地图", "com.baidu.BaiduMap"},
            {"网易云", "com.netease.cloudmusic"},
            {"闲鱼", "com.taobao.idlefish"},
            {"知乎", "com.zhihu.android"},
            {"微博", "com.sina.weibo"},
            {"设置", "com.android.settings"},
            {"settings", "com.android.settings"},
            {"浏览器", "com.android.chrome", "org.lineageos.jelly", "com.android.browser"},
            {"chrome", "com.android.chrome"},
            {"日历", "com.google.android.calendar", "org.lineageos.etar", "com.android.calendar"},
            {"计算器", "com.android.calculator2", "com.google.android.calculator"},
            {"calculator", "com.android.calculator2", "com.google.android.calculator"},
            {"时钟", "com.android.deskclock", "com.google.android.deskclock"},
            {"闹钟", "com.android.deskclock", "com.google.android.deskclock"},
            {"文件", "com.android.documentsui", "com.google.android.documentsui"},
            {"files", "com.android.documentsui", "com.google.android.documentsui"},
            {"相册", "com.google.android.apps.photos", "org.lineageos.glimpse", "com.android.gallery3d"},
            {"照片", "com.google.android.apps.photos", "org.lineageos.glimpse", "com.android.gallery3d"},
            {"联系人", "com.google.android.contacts", "com.android.contacts"},
            {"短信", "com.google.android.apps.messaging", "com.android.messaging"},
            {"电话", "com.google.android.dialer", "com.android.dialer"},
            {"相机", "org.lineageos.aperture", "com.android.camera2"},
            {"录音", "org.lineageos.recorder"},
            {"音乐", "org.lineageos.twelve"},
            {"商店", "com.android.vending"},
            {"play", "com.android.vending"},
    };

    static JSONArray packages(Context context) {
        TreeSet<String> names = new TreeSet<>();
        for (ApplicationInfo app : context.getPackageManager().getInstalledApplications(0)) {
            names.add(app.packageName);
        }
        return new JSONArray(names);
    }

    static LinkedHashMap<String, String> launchers(Context context) {
        PackageManager pm = context.getPackageManager();
        List<ResolveInfo> entries = new ArrayList<>(pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0));
        entries.sort((a, b) -> a.loadLabel(pm).toString()
                .compareToIgnoreCase(b.loadLabel(pm).toString()));
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        String self = context.getPackageName();
        String permController = pm.getPermissionControllerPackageName();
        for (ResolveInfo entry : entries) {
            String pkg = entry.activityInfo.packageName;
            if (pkg.equals(self) || pkg.equals(permController)) continue;
            result.putIfAbsent(pkg, entry.loadLabel(pm).toString());
        }
        return result;
    }

    /** Suggests the earliest-mentioned launchable package from user task text, or "" if none. */
    static String suggestPackage(Context context, String task) {
        if (task == null || task.trim().isEmpty()) return "";
        String lower = task.toLowerCase(Locale.ROOT);
        LinkedHashMap<String, String> apps = launchers(context);

        String bestPkg = "";
        int bestPos = Integer.MAX_VALUE;
        int bestLen = 0;

        for (String[] entry : ALIASES) {
            String key = entry[0];
            int pos = lower.indexOf(key);
            if (pos < 0) continue;
            String matchedPkg = "";
            for (int i = 1; i < entry.length; i++) {
                if (apps.containsKey(entry[i])) {
                    matchedPkg = entry[i];
                    break;
                }
            }
            if (matchedPkg.isEmpty()) continue;
            if (pos < bestPos || (pos == bestPos && key.length() > bestLen)) {
                bestPos = pos;
                bestLen = key.length();
                bestPkg = matchedPkg;
            }
        }

        for (Map.Entry<String, String> entry : apps.entrySet()) {
            String label = entry.getValue().trim();
            if (label.length() < 2) continue;
            int pos = lower.indexOf(label.toLowerCase(Locale.ROOT));
            if (pos < 0) continue;
            if (pos < bestPos || (pos == bestPos && label.length() > bestLen)) {
                bestPos = pos;
                bestLen = label.length();
                bestPkg = entry.getKey();
            }
        }
        return bestPkg;
    }

    static String resolveFirstPackage(Context context, String preferredOrTask) {
        LinkedHashMap<String, String> apps = launchers(context);
        if (preferredOrTask != null && apps.containsKey(preferredOrTask)) {
            return preferredOrTask;
        }
        String suggested = suggestPackage(context, preferredOrTask);
        if (!suggested.isEmpty() && apps.containsKey(suggested)) {
            return suggested;
        }
        if (apps.containsKey("com.android.settings")) return "com.android.settings";
        return apps.isEmpty() ? "" : apps.keySet().iterator().next();
    }

    static String labelFor(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) return "";
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
            CharSequence label = pm.getApplicationLabel(info);
            return label == null ? packageName : label.toString();
        } catch (Exception e) {
            return packageName;
        }
    }

    static JSONArray labels(Context context) {
        JSONArray result = new JSONArray();
        for (Map.Entry<String, String> entry : launchers(context).entrySet()) {
            result.put(new JSONArray().put(entry.getKey()).put(entry.getValue()));
        }
        return result;
    }
}
