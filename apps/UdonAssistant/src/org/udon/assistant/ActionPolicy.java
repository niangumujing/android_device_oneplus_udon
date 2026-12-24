package org.udon.assistant;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Validates model actions before input dispatch and produces sanitized action history. */
final class ActionPolicy {
    static JSONObject obj(Object... kv) throws JSONException {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return o;
    }

    static boolean rejectedBeforeInput(String error) {
        return error != null && (error.startsWith("node_gone:")
                || error.equals("stale_observation")
                || error.equals("wrong_display"));
    }

    static JSONArray target(JSONObject observation, int id) {
        JSONArray nodes = observation.optJSONArray("nodes");
        if (nodes != null) {
            for (int i = 0; i < nodes.length(); i++) {
                JSONArray row = nodes.optJSONArray(i);
                if (row != null && row.optInt(0, -1) == id) return row;
            }
        }
        return null;
    }

    static String invalidTarget(JSONObject action, JSONObject observation) {
        String op = action.optString("op");
        if ((op.equals("type") && action.has("id"))
                || (op.equals("tap") && action.has("id"))
                || (op.equals("long_tap") && action.has("id"))
                || (op.equals("scroll") && action.has("id"))) {
            JSONArray row = target(observation, action.optInt("id", -1));
            if (row == null) return "stale_target";
            if (op.equals("type") && (row.optInt(5) & TreeDump.FLAG_EDITABLE) == 0) {
                return "target_not_editable";
            }
        }
        return "";
    }

    static JSONObject record(JSONObject action, JSONObject result, JSONObject observation)
            throws Exception {
        JSONObject safeAction = new JSONObject(action.toString());
        safeAction.remove("memory");
        if (safeAction.has("id")) {
            JSONArray row = target(observation, safeAction.optInt("id", -1));
            safeAction.remove("id");
            if (row != null) {
                safeAction.put("target", obj(
                        "class", row.optString(1),
                        "label", row.optString(2),
                        "resource", row.optString(3)));
            }
        }
        return obj("action", safeAction, "result", result);
    }

    static String describeAction(JSONObject action, JSONObject observation) {
        String op = action.optString("op", "");
        String label = "";
        if (action.has("id")) {
            JSONArray row = target(observation, action.optInt("id", -1));
            if (row != null) label = row.optString(2, "");
        }
        switch (op) {
            case "launch":
                return "打开应用 " + action.optString("package", "");
            case "tap":
                return label.isEmpty() ? "点击页面元素" : "点击「" + label + "」";
            case "long_tap":
                return label.isEmpty() ? "长按页面元素" : "长按「" + label + "」";
            case "type":
                return "输入文字";
            case "swipe":
            case "scroll":
                return "滑动页面";
            case "back":
                return "返回上一页";
            case "enter":
                return "确认提交";
            case "wait":
                return "等待页面加载";
            default:
                return "执行操作";
        }
    }

    static boolean installTask(String task) {
        String text = task == null ? "" : task.toLowerCase(Locale.ROOT);
        for (String phrase : new String[]{
                "不要安装", "不安装", "不进行安装", "无需安装", "先不安装",
                "只下载", "仅下载", "do not install", "download only"}) {
            if (text.contains(phrase)) return false;
        }
        return text.contains("安装") || text.contains("下一个")
                || text.contains("装一个") || text.contains("install");
    }

    static boolean verifiedInstall(JSONObject action, JSONArray installed) {
        JSONArray claimed = action.optJSONArray("installed_packages");
        if (claimed == null || claimed.length() == 0) return false;
        for (int i = 0; i < claimed.length(); i++) {
            String pkg = claimed.optString(i, "");
            boolean found = false;
            for (int j = 0; j < installed.length(); j++) {
                if (!pkg.isEmpty() && pkg.equals(installed.optString(j))) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    static boolean personalVerification(String reason) {
        if (reason == null) return false;
        String lower = reason.toLowerCase(Locale.ROOT);
        for (String word : new String[]{
                "密码", "验证码", "登录", "登陆", "人脸", "指纹",
                "付款", "支付", "身份", "captcha", "password", "sign in", "biometric"}) {
            if (lower.contains(word)) return true;
        }
        return false;
    }
}
