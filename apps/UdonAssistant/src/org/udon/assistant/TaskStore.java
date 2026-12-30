package org.udon.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Persistent local storage for model config, task history (F5), and favorites (F6). */
final class TaskStore {
    private static final String MODEL_PREFS = "assistant_model";
    private static final String DATA_PREFS = "assistant_records";
    private static final String KEY_HISTORY = "history_json";
    private static final String KEY_FAVORITES = "favorites_json";
    private static final int MAX_HISTORY = 100;

    static final class Turn {
        final String role; // "user" or "assistant"
        final String text;
        final String status; // optional state tag for assistant turn
        final String app;    // optional app label for assistant turn
        final int steps;
        final long timestamp;

        Turn(String role, String text, String status, String app, int steps, long timestamp) {
            this.role = role == null ? "user" : role;
            this.text = text == null ? "" : text;
            this.status = status == null ? "" : status;
            this.app = app == null ? "" : app;
            this.steps = steps;
            this.timestamp = timestamp;
        }

        static Turn user(String text, long timestamp) {
            return new Turn("user", text, "", "", 0, timestamp);
        }

        static Turn assistant(String text, String status, String app, int steps, long timestamp) {
            return new Turn("assistant", text, status, app, steps, timestamp);
        }

        JSONObject toJson() throws Exception {
            return ActionPolicy.obj(
                    "role", role,
                    "text", text,
                    "status", status,
                    "app", app,
                    "steps", steps,
                    "timestamp", timestamp);
        }

        static Turn fromJson(JSONObject o) {
            return new Turn(
                    o.optString("role", "user"),
                    o.optString("text", ""),
                    o.optString("status", ""),
                    o.optString("app", ""),
                    o.optInt("steps", 0),
                    o.optLong("timestamp", System.currentTimeMillis()));
        }
    }

    static final class TaskRecord {
        final String id;
        final String mode; // "task" or "chat" or "open"
        final String prompt;
        String state; // running, paused, blocked, completed, handed_off, discarded, failed
        String currentApp;
        String completed;
        String unfinished;
        int steps;
        final long createdAt;
        final String lastPackage;
        final String memory;
        final List<Turn> turns;

        TaskRecord(String id, String mode, String prompt, String state, String currentApp,
                String completed, String unfinished, int steps, long createdAt) {
            this(id, mode, prompt, state, currentApp, completed, unfinished, steps, createdAt,
                    "", "", synthesizeTurns(prompt, state, currentApp, completed, unfinished,
                            steps, createdAt));
        }

        TaskRecord(String id, String mode, String prompt, String state, String currentApp,
                String completed, String unfinished, int steps, long createdAt,
                String lastPackage, String memory, List<Turn> turns) {
            this.id = id;
            this.mode = mode;
            this.prompt = prompt;
            this.state = state;
            this.currentApp = currentApp;
            this.completed = completed;
            this.unfinished = unfinished;
            this.steps = steps;
            this.createdAt = createdAt;
            this.lastPackage = lastPackage == null ? "" : lastPackage;
            this.memory = memory == null ? "" : memory;
            this.turns = turns == null ? new ArrayList<>() : new ArrayList<>(turns);
        }

        private static List<Turn> synthesizeTurns(String prompt, String state, String currentApp,
                String completed, String unfinished, int steps, long createdAt) {
            List<Turn> list = new ArrayList<>();
            if (prompt != null && !prompt.isEmpty()) {
                list.add(Turn.user(prompt, createdAt));
            }
            StringBuilder body = new StringBuilder();
            if (completed != null && !completed.isEmpty()) body.append(completed);
            if (unfinished != null && !unfinished.isEmpty()) {
                if (body.length() > 0) body.append('\n');
                body.append(unfinished);
            }
            if (body.length() > 0 || !"idle".equals(state)) {
                list.add(Turn.assistant(body.toString(), state, currentApp, steps, createdAt));
            }
            return list;
        }

        JSONObject toJson() throws Exception {
            JSONArray turnsArr = new JSONArray();
            for (Turn t : turns) {
                turnsArr.put(t.toJson());
            }
            return ActionPolicy.obj(
                    "id", id,
                    "mode", mode,
                    "prompt", prompt,
                    "state", state,
                    "currentApp", currentApp,
                    "completed", completed,
                    "unfinished", unfinished,
                    "steps", steps,
                    "createdAt", createdAt,
                    "lastPackage", lastPackage,
                    "memory", memory,
                    "turns", turnsArr);
        }

        static TaskRecord fromJson(JSONObject o) {
            String prompt = o.optString("prompt", "");
            String state = o.optString("state", "completed");
            String currentApp = o.optString("currentApp", "");
            String completed = o.optString("completed", "");
            String unfinished = o.optString("unfinished", "");
            int steps = o.optInt("steps", 0);
            long createdAt = o.optLong("createdAt", System.currentTimeMillis());
            String lastPkg = o.optString("lastPackage", "");
            String memory = o.optString("memory", "");

            List<Turn> turns = new ArrayList<>();
            JSONArray turnsArr = o.optJSONArray("turns");
            if (turnsArr != null && turnsArr.length() > 0) {
                for (int i = 0; i < turnsArr.length(); i++) {
                    JSONObject item = turnsArr.optJSONObject(i);
                    if (item != null) turns.add(Turn.fromJson(item));
                }
            } else {
                turns.addAll(synthesizeTurns(
                        prompt, state, currentApp, completed, unfinished, steps, createdAt));
            }
            return new TaskRecord(
                    o.optString("id", UUID.randomUUID().toString()),
                    o.optString("mode", "task"),
                    prompt, state, currentApp, completed, unfinished, steps, createdAt,
                    lastPkg, memory, turns);
        }
    }

    static final class FavoriteRecord {
        final String id;
        final String prompt;
        final long createdAt;

        FavoriteRecord(String id, String prompt, long createdAt) {
            this.id = id;
            this.prompt = prompt;
            this.createdAt = createdAt;
        }

        JSONObject toJson() throws Exception {
            return ActionPolicy.obj("id", id, "prompt", prompt, "createdAt", createdAt);
        }

        static FavoriteRecord fromJson(JSONObject o) {
            return new FavoriteRecord(
                    o.optString("id", UUID.randomUUID().toString()),
                    o.optString("prompt", ""),
                    o.optLong("createdAt", System.currentTimeMillis()));
        }
    }

    static String getEndpoint(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getString("endpoint", "");
    }

    static String getModel(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getString("model", "");
    }

    /** 0 = follow system, 1 = light (Warm Porcelain), 2 = dark (Matte Obsidian). */
    static int getThemeMode(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getInt("theme_mode", 0);
    }

    static void setThemeMode(Context context, int mode) {
        context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE).edit()
                .putInt("theme_mode", mode)
                .apply();
    }

    /** Preferred translation target language code: zh-CN, en, ja, ko. */
    static String getTranslateTargetLang(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getString("translate_target_lang", "zh-CN");
    }

    static void setTranslateTargetLang(Context context, String lang) {
        context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE).edit()
                .putString("translate_target_lang", lang == null ? "zh-CN" : lang)
                .apply();
    }

    /** Saved floating orb dock side (true = right edge, false = left edge). */
    static boolean isOrbOnRight(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getBoolean("orb_on_right", true);
    }

    /** Saved floating orb vertical ratio [0.15 .. 0.85]. */
    static float getOrbYFraction(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getFloat("orb_y_fraction", 0.56f);
    }

    static void saveOrbPosition(Context context, boolean onRight, float yFraction) {
        float clamped = Math.max(0.14f, Math.min(0.84f, yFraction));
        context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("orb_on_right", onRight)
                .putFloat("orb_y_fraction", clamped)
                .apply();
    }

    /** Hide text labels under radial orb menu icons for a tighter, ultra-compact ring. */
    static boolean isOrbHideLabels(Context context) {
        return context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE)
                .getBoolean("orb_hide_labels", false);
    }

    static void setOrbHideLabels(Context context, boolean hide) {
        context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("orb_hide_labels", hide)
                .apply();
    }

    static void saveModelConfig(Context context, String endpoint, String model, String apiKey)
            throws Exception {
        context.getSharedPreferences(MODEL_PREFS, Context.MODE_PRIVATE).edit()
                .putString("endpoint", endpoint == null ? "" : endpoint.trim())
                .putString("model", model == null ? "" : model.trim())
                .apply();
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            Credentials.save(context, apiKey.trim());
        }
    }

    static synchronized List<TaskRecord> loadHistory(Context context) {
        List<TaskRecord> out = new ArrayList<>();
        String raw = context.getSharedPreferences(DATA_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_HISTORY, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(TaskRecord.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static synchronized void upsertHistory(Context context, TaskRecord record) {
        List<TaskRecord> list = loadHistory(context);
        int existing = -1;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(record.id)) {
                existing = i;
                break;
            }
        }
        if (existing >= 0) {
            list.set(existing, record);
        } else {
            list.add(0, record);
            while (list.size() > MAX_HISTORY) {
                list.remove(list.size() - 1);
            }
        }
        writeHistory(context, list);
    }

    static synchronized TaskRecord findHistory(Context context, String id) {
        if (id == null || id.isEmpty()) return null;
        for (TaskRecord r : loadHistory(context)) {
            if (id.equals(r.id)) return r;
        }
        return null;
    }

    static synchronized void deleteHistory(Context context, String id) {
        List<TaskRecord> list = loadHistory(context);
        list.removeIf(item -> item.id.equals(id));
        writeHistory(context, list);
    }

    private static void writeHistory(Context context, List<TaskRecord> list) {
        JSONArray arr = new JSONArray();
        for (TaskRecord r : list) {
            try {
                arr.put(r.toJson());
            } catch (Exception ignored) {
            }
        }
        context.getSharedPreferences(DATA_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_HISTORY, arr.toString())
                .apply();
    }

    static synchronized List<FavoriteRecord> loadFavorites(Context context) {
        List<FavoriteRecord> out = new ArrayList<>();
        String raw = context.getSharedPreferences(DATA_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_FAVORITES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(FavoriteRecord.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static synchronized boolean saveFavorite(Context context, String prompt) {
        String trimmed = prompt == null ? "" : prompt.trim();
        if (trimmed.isEmpty()) return false;
        List<FavoriteRecord> list = loadFavorites(context);
        for (FavoriteRecord f : list) {
            if (f.prompt.equals(trimmed)) return false;
        }
        list.add(0, new FavoriteRecord(UUID.randomUUID().toString(), trimmed,
                System.currentTimeMillis()));
        writeFavorites(context, list);
        return true;
    }

    static synchronized void deleteFavorite(Context context, String id) {
        List<FavoriteRecord> list = loadFavorites(context);
        list.removeIf(f -> f.id.equals(id));
        writeFavorites(context, list);
    }

    private static void writeFavorites(Context context, List<FavoriteRecord> list) {
        JSONArray arr = new JSONArray();
        for (FavoriteRecord f : list) {
            try {
                arr.put(f.toJson());
            } catch (Exception ignored) {
            }
        }
        context.getSharedPreferences(DATA_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_FAVORITES, arr.toString())
                .apply();
    }
}
