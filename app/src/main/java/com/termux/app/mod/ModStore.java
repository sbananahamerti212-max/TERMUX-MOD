package com.termux.app.mod;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent state for the Kobra modifications: named tabs (name, start
 * directory, startup commands), the customizable shortcut bar and a few
 * settings. Stored in its own SharedPreferences file so nothing of the
 * original Termux preferences is changed.
 */
public class ModStore {

    private static final String PREFS = "termux_mod";
    private static final String KEY_TABS = "tabs";
    private static final String KEY_SHORTCUTS = "shortcuts";
    private static final String KEY_DEFAULT_CWD = "default_cwd";
    private static final String KEY_BAR_HEIGHT_DP = "bar_height_dp";
    private static final String KEY_BAR_BUTTON_WIDTH_DP = "bar_button_width_dp";
    private static final String KEY_EXPORT_PATH = "export_path";
    private static final String KEY_IMPORT_PATH = "import_path";
    private static final String KEY_CURRENT_TAB = "current_tab";

    public static class Tab {
        public String name = "";
        public String cwd = "";
        public String startupCommands = "";

        public Tab() {}
        public Tab(String name, String cwd, String startupCommands) {
            this.name = name == null ? "" : name;
            this.cwd = cwd == null ? "" : cwd;
            this.startupCommands = startupCommands == null ? "" : startupCommands;
        }
    }

    public static class Shortcut {
        /** "text" types the literal value; "buffer" executes the named key/action. */
        public String type;
        public String value;
        public String label;

        public Shortcut(String type, String value, String label) {
            this.type = type;
            this.value = value;
            this.label = label;
        }
    }

    private final SharedPreferences prefs;

    public ModStore(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public List<Tab> loadTabs() {
        List<Tab> tabs = new ArrayList<>();
        String json = prefs.getString(KEY_TABS, null);
        if (json == null) return tabs;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                tabs.add(new Tab(o.optString("name"), o.optString("cwd"), o.optString("cmds")));
            }
        } catch (JSONException ignored) {}
        return tabs;
    }

    public void saveTabs(List<Tab> tabs) {
        JSONArray array = new JSONArray();
        for (Tab t : tabs) {
            JSONObject o = new JSONObject();
            try {
                o.put("name", t.name);
                o.put("cwd", t.cwd);
                o.put("cmds", t.startupCommands);
            } catch (JSONException ignored) {}
            array.put(o);
        }
        prefs.edit().putString(KEY_TABS, array.toString()).apply();
    }

    public List<Shortcut> loadShortcuts() {
        String json = prefs.getString(KEY_SHORTCUTS, null);
        if (json == null) return defaultShortcuts();
        List<Shortcut> list = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                list.add(new Shortcut(o.optString("type", "buffer"), o.optString("value"), o.optString("label")));
            }
        } catch (JSONException ignored) {
            return defaultShortcuts();
        }
        // Lista salva vazia é escolha do usuário (apagou todos): respeitar.
        // Padrões só quando a chave não existe ou o JSON está corrompido.
        return list;
    }

    public void saveShortcuts(List<Shortcut> shortcuts) {
        JSONArray array = new JSONArray();
        for (Shortcut s : shortcuts) {
            JSONObject o = new JSONObject();
            try {
                o.put("type", s.type);
                o.put("value", s.value);
                o.put("label", s.label);
            } catch (JSONException ignored) {}
            array.put(o);
        }
        prefs.edit().putString(KEY_SHORTCUTS, array.toString()).apply();
    }

    /**
     * Default bar. Arrow buffers travel only through the typed command text
     * (never history); the two small history arrows are separate, as specified.
     * Labels are standard unicode icons included in the app.
     */
    public static List<Shortcut> defaultShortcuts() {
        List<Shortcut> list = new ArrayList<>();
        list.add(new Shortcut("buffer", "ESC", "ESC"));
        list.add(new Shortcut("buffer", "TAB", "⇥"));
        list.add(new Shortcut("buffer", "CTRL_C", "^C"));
        list.add(new Shortcut("buffer", "LEFT", "←"));
        list.add(new Shortcut("buffer", "UP", "↑"));
        list.add(new Shortcut("buffer", "DOWN", "↓"));
        list.add(new Shortcut("buffer", "RIGHT", "→"));
        list.add(new Shortcut("buffer", "HIST_UP", "⤒"));
        list.add(new Shortcut("buffer", "HIST_DOWN", "⤓"));
        list.add(new Shortcut("buffer", "HOME", "⇤"));
        list.add(new Shortcut("buffer", "END", "⇥|"));
        list.add(new Shortcut("buffer", "SELECT", "⧉"));
        list.add(new Shortcut("buffer", "COPY", "⎘"));
        list.add(new Shortcut("buffer", "COPY_LAST", "⎘⏎"));
        list.add(new Shortcut("buffer", "CLEAR_CMD", "⌫⌧"));
        list.add(new Shortcut("buffer", "ENTER", "⏎"));
        return list;
    }

    /** Standard icon label for a buffer name, used when the user adds one. */
    public static String iconForBuffer(String value) {
        if (value == null) return "?";
        switch (value.toUpperCase()) {
            case "ENTER": return "⏎";
            case "ESC": return "ESC";
            case "TAB": return "⇥";
            case "SPACE": return "␣";
            case "BACKSPACE": return "⌫";
            case "DELETE": return "⌦";
            case "LEFT": return "←";
            case "RIGHT": return "→";
            case "UP": return "↑";
            case "DOWN": return "↓";
            case "HIST_UP": return "⤒";
            case "HIST_DOWN": return "⤓";
            case "HOME": return "⇤";
            case "END": return "⇥|";
            case "PGUP": return "⇞";
            case "PGDN": return "⇟";
            case "SELECT": return "⧉";
            case "COPY": return "⎘";
            case "COPY_LAST": return "⎘⏎";
            case "CLEAR_CMD": return "⌫⌧";
            case "CLEAR_ALL": return "⌧";
            default:
                if (value.toUpperCase().startsWith("CTRL_"))
                    return "^" + value.substring(5).toUpperCase();
                if (value.toUpperCase().startsWith("ALT_"))
                    return "⎇" + value.substring(4).toUpperCase();
                return value;
        }
    }

    public String getDefaultCwd() { return prefs.getString(KEY_DEFAULT_CWD, ""); }
    public void setDefaultCwd(String cwd) { prefs.edit().putString(KEY_DEFAULT_CWD, cwd == null ? "" : cwd).apply(); }

    public int getBarHeightDp() { return prefs.getInt(KEY_BAR_HEIGHT_DP, 44); }
    public void setBarHeightDp(int dp) { prefs.edit().putInt(KEY_BAR_HEIGHT_DP, dp).apply(); }

    public int getBarButtonWidthDp() { return prefs.getInt(KEY_BAR_BUTTON_WIDTH_DP, 52); }
    public void setBarButtonWidthDp(int dp) { prefs.edit().putInt(KEY_BAR_BUTTON_WIDTH_DP, dp).apply(); }

    public String getExportPath() { return prefs.getString(KEY_EXPORT_PATH, "/storage/emulated/0/Download"); }
    public void setExportPath(String p) { prefs.edit().putString(KEY_EXPORT_PATH, p).apply(); }

    public String getImportPath() { return prefs.getString(KEY_IMPORT_PATH, "/storage/emulated/0/Download/TERMUX-COMPLETO.tar"); }
    public void setImportPath(String p) { prefs.edit().putString(KEY_IMPORT_PATH, p).apply(); }

    public int getCurrentTab() { return prefs.getInt(KEY_CURRENT_TAB, 0); }
    public void setCurrentTab(int i) { prefs.edit().putInt(KEY_CURRENT_TAB, i).apply(); }
}
