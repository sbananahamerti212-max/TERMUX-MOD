package com.termux.app.mod;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kobra modifications layered on top of the original Termux interface:
 * named persistent tabs, per-tab startup commands and start directory,
 * tap-to-position cursor in the typed command, a fully customizable shortcut
 * bar (literal text or buffer/key actions), text selection driven by arrows,
 * copy of prompt+last command+output as plain text, and export/import of the
 * complete home+usr tar backup. Package, paths, names and defaults of the
 * original Termux are unchanged.
 */
public class ModController {

    private final TermuxActivity activity;
    private final ModStore store;
    private final BackupManager backupManager;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private LinearLayout tabBar;
    private LinearLayout shortcutBar;
    private TextView selectionStatus;

    /** Tab metadata aligned by index with the service session list. */
    private final List<ModStore.Tab> tabs = new ArrayList<>();
    private List<ModStore.Shortcut> shortcuts = new ArrayList<>();
    private boolean restoredTabs;
    private String lastSessionSignature = "";

    /** Typed-input tracking per session handle, for copy-last-command. */
    private static class InputTracker {
        final StringBuilder typed = new StringBuilder();
        String lastCommand = "";
    }
    private final Map<String, InputTracker> trackers = new HashMap<>();

    // Selection state in transcript coordinates (row may be negative).
    private boolean selecting;
    private int selAnchorCol, selAnchorRow, selCol, selRow;

    public ModController(TermuxActivity activity) {
        this.activity = activity;
        this.store = new ModStore(activity);
        this.backupManager = new BackupManager(activity);
        this.shortcuts = store.loadShortcuts();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ setup

    public void onCreate() {
        tabBar = activity.findViewById(R.id.mod_tab_bar);
        shortcutBar = activity.findViewById(R.id.mod_shortcut_bar);
        selectionStatus = activity.findViewById(R.id.mod_selection_status);
        tabs.clear();
        tabs.addAll(store.loadTabs());
        rebuildShortcutBar();
        rebuildTabBar();
        // Keep tab bar in sync with sessions created/closed/renamed elsewhere
        // (drawer, keyboard shortcuts, session exit).
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (activity.isDestroyed()) return;
                syncWithSessions();
                handler.postDelayed(this, 1000);
            }
        }, 1000);
    }

    public void onPause() {
        saveTabsFromSessions();
    }

    /**
     * Called from TermuxActivity.onServiceConnected when there are no sessions.
     * Returns true if stored tabs were restored (caller must not create the
     * default single session in that case).
     */
    public boolean restoreTabsIfAny(boolean failsafe) {
        TermuxService service = activity.getTermuxService();
        if (service == null || failsafe) return false;
        List<ModStore.Tab> stored = store.loadTabs();
        if (stored.isEmpty()) return false;
        restoredTabs = true;
        tabs.clear();
        tabs.addAll(stored);
        TerminalSession first = null;
        for (ModStore.Tab tab : stored) {
            try {
                String cwd = resolveCwd(tab.cwd);
                TermuxSession session = service.createTermuxSession(null, null, null, cwd, false,
                    tab.name.isEmpty() ? null : tab.name);
                if (session == null) continue;
                TerminalSession terminal = session.getTerminalSession();
                attachTracker(terminal);
                if (first == null) first = terminal;
                scheduleStartupCommands(terminal, tab.startupCommands);
            } catch (Exception ignored) {
                // Uma aba que falha ao restaurar não pode derrubar a abertura;
                // as demais abas e o fallback de sessão padrão seguem valendo.
            }
        }
        if (first != null) {
            try {
                int current = Math.min(store.getCurrentTab(), Math.max(0, service.getTermuxSessionsSize() - 1));
                TermuxSession toShow = service.getTermuxSession(current);
                activity.getTermuxTerminalSessionClient().setCurrentSession(
                    toShow != null ? toShow.getTerminalSession() : first);
            } catch (Exception ignored) {}
        }
        rebuildTabBar();
        return first != null;
    }

    private String resolveCwd(String tabCwd) {
        if (isExistingDirectory(tabCwd)) return tabCwd.trim();
        String defaultCwd = store.getDefaultCwd();
        if (isExistingDirectory(defaultCwd)) return defaultCwd.trim();
        try {
            String propertyCwd = activity.getProperties().getDefaultWorkingDirectory();
            if (isExistingDirectory(propertyCwd)) return propertyCwd;
        } catch (Exception ignored) {}
        return TermuxConstants.TERMUX_HOME_DIR_PATH;
    }

    private static boolean isExistingDirectory(String path) {
        if (path == null || path.trim().isEmpty()) return false;
        try {
            return new File(path.trim()).isDirectory();
        } catch (Exception e) {
            return false;
        }
    }

    /** Paragraphs separated by a blank line are separate commands, in order. */
    static List<String> parseStartupCommands(String text) {
        List<String> commands = new ArrayList<>();
        if (text == null) return commands;
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String paragraph : normalized.split("\\n[ \\t]*\\n")) {
            String command = paragraph.replace('\n', ' ').trim();
            if (!command.isEmpty()) commands.add(command);
        }
        return commands;
    }

    private void scheduleStartupCommands(TerminalSession session, String startupCommands) {
        List<String> commands = parseStartupCommands(startupCommands);
        if (commands.isEmpty()) return;
        // Give the shell time to print its prompt before typing.
        handler.postDelayed(() -> {
            for (int i = 0; i < commands.size(); i++) {
                final String command = commands.get(i);
                handler.postDelayed(() -> {
                    if (session.isRunning()) {
                        byte[] bytes = (command + "\r").getBytes(StandardCharsets.UTF_8);
                        session.write(bytes, 0, bytes.length);
                    }
                }, i * 400L);
            }
        }, 900);
    }

    // ------------------------------------------------------------- tab sync

    private void syncWithSessions() {
        TermuxService service = activity.getTermuxService();
        if (service == null) return;
        List<TermuxSession> sessions = new ArrayList<>(service.getTermuxSessions());
        StringBuilder signature = new StringBuilder();
        for (TermuxSession s : sessions) {
            TerminalSession t = s.getTerminalSession();
            signature.append(t.mHandle).append(':')
                .append(t.mSessionName == null ? "" : t.mSessionName).append(';');
            attachTracker(t);
        }
        TerminalSession current = activity.getCurrentSession();
        signature.append('|').append(current == null ? "" : current.mHandle);
        if (!signature.toString().equals(lastSessionSignature)) {
            lastSessionSignature = signature.toString();
            alignTabsWithSessions(sessions);
            rebuildTabBar();
            saveTabsFromSessions();
        }
    }

    private void alignTabsWithSessions(List<TermuxSession> sessions) {
        while (tabs.size() < sessions.size()) tabs.add(new ModStore.Tab());
        while (tabs.size() > sessions.size() && !sessions.isEmpty()) tabs.remove(tabs.size() - 1);
        for (int i = 0; i < sessions.size() && i < tabs.size(); i++) {
            String name = sessions.get(i).getTerminalSession().mSessionName;
            if (name != null && !name.isEmpty()) tabs.get(i).name = name;
            else if (!tabs.get(i).name.isEmpty())
                sessions.get(i).getTerminalSession().mSessionName = tabs.get(i).name;
        }
    }

    private void saveTabsFromSessions() {
        TermuxService service = activity.getTermuxService();
        if (service == null) return;
        List<TermuxSession> sessions = new ArrayList<>(service.getTermuxSessions());
        if (sessions.isEmpty()) return; // never wipe stored tabs on shutdown
        alignTabsWithSessions(sessions);
        store.saveTabs(new ArrayList<>(tabs.subList(0, Math.min(tabs.size(), sessions.size()))));
        TerminalSession current = activity.getCurrentSession();
        int index = current == null ? 0 : service.getIndexOfSession(current);
        if (index >= 0) store.setCurrentTab(index);
    }

    // ---------------------------------------------------------------- tab bar

    private void rebuildTabBar() {
        if (tabBar == null) return;
        tabBar.removeAllViews();
        TermuxService service = activity.getTermuxService();
        List<TermuxSession> sessions = service == null ? new ArrayList<>() : service.getTermuxSessions();
        TerminalSession current = activity.getCurrentSession();

        for (int i = 0; i < sessions.size(); i++) {
            final int index = i;
            TerminalSession terminal = sessions.get(i).getTerminalSession();
            String name = terminal.mSessionName;
            if ((name == null || name.isEmpty()) && i < tabs.size()) name = tabs.get(i).name;
            if (name == null || name.isEmpty()) name = "Aba " + (i + 1);
            Button tab = new Button(activity);
            tab.setText(name);
            tab.setAllCaps(false);
            tab.setTextSize(13);
            tab.setPadding(dp(12), 0, dp(12), 0);
            boolean selected = terminal == current;
            tab.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
            tab.setTextColor(selected ? Color.WHITE : Color.LTGRAY);
            tab.setBackgroundColor(selected ? 0xFF37474F : 0xFF212121);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
            lp.setMargins(dp(1), dp(2), dp(1), dp(2));
            tab.setLayoutParams(lp);
            tab.setOnClickListener(v -> {
                TermuxSession s = service.getTermuxSession(index);
                if (s != null)
                    activity.getTermuxTerminalSessionClient().setCurrentSession(s.getTerminalSession());
                rebuildTabBar();
            });
            tab.setOnLongClickListener(v -> {
                showTabMenu(index);
                return true;
            });
            tabBar.addView(tab);
        }

        Button add = barButton("+", v -> createTab());
        tabBar.addView(add);
        Button menu = barButton("⋮", v -> showModMenu());
        tabBar.addView(menu);
    }

    private Button barButton(String label, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(Color.WHITE);
        button.setBackgroundColor(0xFF212121);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        button.setOnClickListener(listener);
        return button;
    }

    private void createTab() {
        TermuxService service = activity.getTermuxService();
        if (service == null) return;
        String name = "Aba " + (service.getTermuxSessionsSize() + 1);
        ModStore.Tab tab = new ModStore.Tab(name, "", "");
        TermuxSession session = service.createTermuxSession(null, null, null,
            resolveCwd(""), false, name);
        if (session == null) {
            toast("Nao consegui criar a aba");
            return;
        }
        tabs.add(tab);
        attachTracker(session.getTerminalSession());
        activity.getTermuxTerminalSessionClient().setCurrentSession(session.getTerminalSession());
        saveTabsFromSessions();
        rebuildTabBar();
    }

    private void showTabMenu(int index) {
        TermuxService service = activity.getTermuxService();
        if (service == null || index >= service.getTermuxSessionsSize()) return;
        while (tabs.size() <= index) tabs.add(new ModStore.Tab());
        ModStore.Tab tab = tabs.get(index);
        TerminalSession terminal = service.getTermuxSession(index).getTerminalSession();
        String title = tab.name.isEmpty() ? "Aba " + (index + 1) : tab.name;
        String[] options = {
            "Renomear aba",
            "Comandos ao abrir",
            "Caminho inicial desta aba",
            "Fechar aba"
        };
        new AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(options, (dialog, which) -> {
                switch (which) {
                    case 0:
                        textDialog("Nome da aba", tab.name, InputType.TYPE_CLASS_TEXT, text -> {
                            tab.name = text;
                            terminal.mSessionName = text.isEmpty() ? null : text;
                            saveTabsFromSessions();
                            rebuildTabBar();
                        });
                        break;
                    case 1:
                        startupCommandsDialog(tab);
                        break;
                    case 2:
                        textDialog("Caminho inicial desta aba (vazio = padrao)", tab.cwd,
                            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, text -> {
                                tab.cwd = text.trim();
                                saveTabsFromSessions();
                                toast(tab.cwd.isEmpty()
                                    ? "Caminho da aba apagado: volta ao padrao"
                                    : "A aba vai abrir em " + tab.cwd);
                            });
                        break;
                    case 3:
                        closeTab(index);
                        break;
                }
            })
            .show();
    }

    private void closeTab(int index) {
        TermuxService service = activity.getTermuxService();
        if (service == null || index >= service.getTermuxSessionsSize()) return;
        TerminalSession terminal = service.getTermuxSession(index).getTerminalSession();
        if (index < tabs.size()) tabs.remove(index);
        terminal.finishIfRunning();
        service.removeTermuxSession(terminal);
        // Switch to a remaining session if the closed one was current.
        if (service.getTermuxSessionsSize() > 0) {
            TermuxSession next = service.getTermuxSession(
                Math.min(index, service.getTermuxSessionsSize() - 1));
            if (next != null)
                activity.getTermuxTerminalSessionClient().setCurrentSession(next.getTerminalSession());
            saveTabsFromSessions();
        } else {
            store.saveTabs(new ArrayList<>());
        }
        rebuildTabBar();
    }

    private void startupCommandsDialog(ModStore.Tab tab) {
        EditText input = new EditText(activity);
        input.setText(tab.startupCommands);
        input.setHint("Um comando por paragrafo.\nLinha em branco separa os comandos.\n\nExemplo:\napt update\n\napt upgrade");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setMinLines(6);
        input.setGravity(Gravity.TOP);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(input);
        new AlertDialog.Builder(activity)
            .setTitle("Comandos ao abrir esta aba")
            .setView(scroll)
            .setPositiveButton("Salvar", (d, w) -> {
                tab.startupCommands = input.getText().toString();
                saveTabsFromSessions();
                toast("Comandos salvos: " + parseStartupCommands(tab.startupCommands).size());
            })
            .setNeutralButton("Limpar comandos", (d, w) -> {
                tab.startupCommands = "";
                saveTabsFromSessions();
                toast("Comandos limpos");
            })
            .setNegativeButton("Cancelar", null)
            .show();
    }

    interface TextCallback { void onText(String text); }

    private void textDialog(String title, String initial, int inputType, TextCallback callback) {
        EditText input = new EditText(activity);
        input.setText(initial == null ? "" : initial);
        input.setInputType(inputType | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Salvar", (d, w) -> callback.onText(input.getText().toString()))
            .setNegativeButton("Cancelar", null)
            .show();
    }

    // ----------------------------------------------------------- shortcut bar

    private void rebuildShortcutBar() {
        if (shortcutBar == null) return;
        shortcutBar.removeAllViews();
        ViewGroup.LayoutParams barLp = shortcutBar.getLayoutParams();
        if (barLp != null) {
            barLp.height = dp(store.getBarHeightDp());
            shortcutBar.setLayoutParams(barLp);
        }
        for (ModStore.Shortcut shortcut : shortcuts) {
            Button button = new Button(activity);
            String label = shortcut.label == null || shortcut.label.isEmpty()
                ? ("buffer".equals(shortcut.type)
                    ? ModStore.iconForBuffer(shortcut.value) : shortcut.value)
                : shortcut.label;
            button.setText(label);
            button.setAllCaps(false);
            button.setTextSize(14);
            boolean activeSelect = selecting && "buffer".equals(shortcut.type)
                && "SELECT".equalsIgnoreCase(shortcut.value);
            button.setTextColor(activeSelect ? Color.YELLOW : Color.WHITE);
            button.setBackgroundColor(activeSelect ? 0xFF37474F : 0xFF212121);
            button.setPadding(dp(4), 0, dp(4), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                dp(store.getBarButtonWidthDp()), ViewGroup.LayoutParams.MATCH_PARENT);
            lp.setMargins(dp(1), dp(2), dp(1), dp(2));
            button.setLayoutParams(lp);
            button.setOnClickListener(v -> executeShortcut(shortcut));
            button.setOnLongClickListener(v -> {
                showShortcutEditor();
                return true;
            });
            shortcutBar.addView(button);
        }
        Button edit = barButton("⚙", v -> showShortcutEditor());
        shortcutBar.addView(edit);
    }

    private TerminalSession currentSession() {
        return activity.getCurrentSession();
    }

    private void writeToSession(String text) {
        TerminalSession session = currentSession();
        if (session == null || text == null || text.isEmpty()) return;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.write(bytes, 0, bytes.length);
    }

    private void executeShortcut(ModStore.Shortcut shortcut) {
        if ("text".equals(shortcut.type)) {
            writeToSession(shortcut.value);
            return;
        }
        executeBuffer(shortcut.value == null ? "" : shortcut.value.trim().toUpperCase());
    }

    /**
     * Buffer/key actions. LEFT/RIGHT/UP/DOWN travel only through the typed
     * command text (UP/DOWN move one visual row within the text, clamped by
     * the shell line editor at start/end) and never call history; HIST_UP and
     * HIST_DOWN are the separate small history arrows. While selecting, the
     * arrows move the selection cursor over the whole terminal instead.
     */
    private void executeBuffer(String value) {
        TerminalSession session = currentSession();
        if (session == null) return;
        TerminalEmulator emulator = session.getEmulator();
        int columns = emulator == null ? 80 : emulator.mColumns;

        if (selecting && (value.equals("LEFT") || value.equals("RIGHT")
                || value.equals("UP") || value.equals("DOWN")
                || value.equals("HOME") || value.equals("END")
                || value.equals("PGUP") || value.equals("PGDN"))) {
            moveSelection(value);
            return;
        }

        switch (value) {
            case "ENTER": writeToSession("\r"); break;
            case "ESC": writeToSession("\u001B"); break;
            case "TAB": writeToSession("\t"); break;
            case "SPACE": writeToSession(" "); break;
            case "BACKSPACE": writeToSession("\u007F"); break;
            case "DELETE": writeToSession("\u001B[3~"); break;
            case "LEFT": writeToSession("\u001B[D"); break;
            case "RIGHT": writeToSession("\u001B[C"); break;
            case "UP": writeToSession(repeat("\u001B[D", columns)); break;
            case "DOWN": writeToSession(repeat("\u001B[C", columns)); break;
            case "HIST_UP": writeToSession("\u001B[A"); break;
            case "HIST_DOWN": writeToSession("\u001B[B"); break;
            case "HOME": writeToSession("\u0001"); break; // Ctrl-A
            case "END": writeToSession("\u0005"); break;  // Ctrl-E
            case "PGUP": writeToSession("\u001B[5~"); break;
            case "PGDN": writeToSession("\u001B[6~"); break;
            case "CLEAR_CMD": writeToSession("\u0015\u000B"); break; // Ctrl-U + Ctrl-K
            case "CLEAR_ALL": writeToSession("\u000C"); break;       // Ctrl-L
            case "SELECT": toggleSelection(); break;
            case "COPY": copySelection(); break;
            case "COPY_LAST": copyLastCommandAndOutput(); break;
            default:
                if (value.startsWith("CTRL_") && value.length() == 6) {
                    char c = value.charAt(5);
                    if (c >= 'A' && c <= 'Z') writeToSession(String.valueOf((char) (c - 'A' + 1)));
                    else if (c == '[') writeToSession("\u001B");
                    else toast("Buffer desconhecido: " + value);
                } else if (value.startsWith("ALT_") && value.length() > 4) {
                    writeToSession("\u001B" + value.substring(4).toLowerCase());
                } else {
                    toast("Buffer desconhecido: " + value);
                }
        }
    }

    private String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * Math.max(0, times));
        for (int i = 0; i < times; i++) sb.append(s);
        return sb.toString();
    }

    // --------------------------------------------------------------- selection

    private void toggleSelection() {
        TerminalSession session = currentSession();
        if (session == null || session.getEmulator() == null) return;
        selecting = !selecting;
        if (selecting) {
            selAnchorCol = selCol = session.getEmulator().getCursorCol();
            selAnchorRow = selRow = session.getEmulator().getCursorRow();
            toast("Selecao ligada: use as setas para selecionar, copiar para copiar");
        } else {
            toast("Selecao desligada");
        }
        updateSelectionStatus();
        rebuildShortcutBar();
    }

    private void moveSelection(String direction) {
        TerminalSession session = currentSession();
        if (session == null || session.getEmulator() == null) return;
        TerminalBuffer screen = session.getEmulator().getScreen();
        int minRow = -screen.getActiveTranscriptRows();
        int maxRow = screen.getActiveRows() - 1;
        int columns = session.getEmulator().mColumns;
        switch (direction) {
            case "LEFT":
                if (--selCol < 0) { selCol = columns - 1; selRow = Math.max(minRow, selRow - 1); }
                break;
            case "RIGHT":
                if (++selCol >= columns) { selCol = 0; selRow = Math.min(maxRow, selRow + 1); }
                break;
            case "UP": selRow = Math.max(minRow, selRow - 1); break;
            case "DOWN": selRow = Math.min(maxRow, selRow + 1); break;
            case "HOME": selCol = 0; break;
            case "END": selCol = columns - 1; break;
            case "PGUP": selRow = Math.max(minRow, selRow - session.getEmulator().mRows); break;
            case "PGDN": selRow = Math.min(maxRow, selRow + session.getEmulator().mRows); break;
        }
        updateSelectionStatus();
    }

    private void updateSelectionStatus() {
        if (selectionStatus == null) return;
        if (!selecting) {
            selectionStatus.setVisibility(View.GONE);
            return;
        }
        String text = selectedText();
        selectionStatus.setText("Selecionando: " + text.length() + " caracteres"
            + " (linha " + selRow + ", coluna " + selCol + ")");
        selectionStatus.setVisibility(View.VISIBLE);
    }

    private String selectedText() {
        TerminalSession session = currentSession();
        if (session == null || session.getEmulator() == null) return "";
        int x1 = selAnchorCol, y1 = selAnchorRow, x2 = selCol, y2 = selRow;
        if (y2 < y1 || (y2 == y1 && x2 < x1)) {
            int tx = x1, ty = y1; x1 = x2; y1 = y2; x2 = tx; y2 = ty;
        }
        return session.getEmulator().getScreen().getSelectedText(x1, y1, x2, y2, false);
    }

    private void copySelection() {
        if (!selecting) {
            toast("Ligue a selecao (⧉) e mova com as setas antes de copiar");
            return;
        }
        String text = selectedText();
        if (text.isEmpty()) {
            toast("Nada selecionado");
            return;
        }
        copyToClipboard(text);
        selecting = false;
        updateSelectionStatus();
        rebuildShortcutBar();
    }

    // ------------------------------------------------------ copy last command

    private void attachTracker(TerminalSession session) {
        if (session == null || trackers.containsKey(session.mHandle)) return;
        InputTracker tracker = new InputTracker();
        trackers.put(session.mHandle, tracker);
        session.setWriteListener((data, offset, count) -> {
            String text = new String(data, offset, count, StandardCharsets.UTF_8);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\r' || c == '\n') {
                    if (tracker.typed.length() > 0)
                        tracker.lastCommand = tracker.typed.toString();
                    tracker.typed.setLength(0);
                } else if (c == 0x7F || c == '\b') {
                    if (tracker.typed.length() > 0)
                        tracker.typed.deleteCharAt(tracker.typed.length() - 1);
                } else if (c == 0x15) { // Ctrl-U clears typed line
                    tracker.typed.setLength(0);
                } else if (c >= 0x20) {
                    tracker.typed.append(c);
                }
            }
        });
    }

    /**
     * Copies prompt (with current path) + last command + complete output as
     * plain running text, without differentiating command from output. The
     * session transcript is treated as text; the copy starts at the beginning
     * of the prompt line of the last submitted command and goes to the current
     * end, so an output still in progress is copied as it stands.
     */
    private void copyLastCommandAndOutput() {
        TerminalSession session = currentSession();
        if (session == null || session.getEmulator() == null) return;
        String transcript = session.getEmulator().getScreen()
            .getTranscriptTextWithoutJoinedLines();
        if (transcript == null || transcript.isEmpty()) {
            toast("Nada para copiar");
            return;
        }
        InputTracker tracker = trackers.get(session.mHandle);
        String lastCommand = tracker == null ? "" : tracker.lastCommand.trim();
        String[] lines = transcript.split("\n", -1);
        int startLine = -1;
        if (!lastCommand.isEmpty()) {
            for (int i = lines.length - 1; i >= 0; i--) {
                if (lines[i].contains(lastCommand)) { startLine = i; break; }
            }
        }
        if (startLine < 0) {
            // Fallback: last line that looks like a prompt (path + $/#/>).
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i];
                if (line.contains("$ ") || line.contains("# ") || line.contains("> ")
                        || line.trim().endsWith("$") || line.trim().endsWith("#")) {
                    startLine = i;
                    break;
                }
            }
        }
        if (startLine < 0) startLine = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = startLine; i < lines.length; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        String text = sb.toString().replaceAll("\\s+$", "");
        if (text.isEmpty()) {
            toast("Nada para copiar");
            return;
        }
        copyToClipboard(text);
    }

    /**
     * Copies through the Termux:API clipboard mechanism (termux-clipboard-set)
     * when present, falling back to the Android clipboard.
     */
    private void copyToClipboard(String text) {
        new Thread(() -> {
            boolean done = false;
            File apiScript = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "termux-clipboard-set");
            if (apiScript.exists()) {
                try {
                    ProcessBuilder builder = new ProcessBuilder(apiScript.getAbsolutePath());
                    builder.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                    builder.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                    builder.environment().put("PATH",
                        TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin");
                    Process process = builder.start();
                    try (OutputStream out = process.getOutputStream()) {
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                    done = process.waitFor() == 0;
                } catch (Exception ignored) {}
            }
            final boolean viaApi = done;
            handler.post(() -> {
                if (!viaApi) {
                    ClipboardManager clipboard = (ClipboardManager)
                        activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null)
                        clipboard.setPrimaryClip(ClipData.newPlainText("Termux", text));
                }
                toast("Copiado (" + text.length() + " caracteres"
                    + (viaApi ? ", via Termux:API" : "") + ")");
            });
        }, "termux-mod-clipboard").start();
    }

    // ------------------------------------------------------------ tap cursor

    /**
     * Tap on the typed command text moves the shell cursor to that point, like
     * a text box. Returns true if the tap was handled as cursor positioning.
     * The tapped cell is converted to a cell delta from the current cursor and
     * sent as Left/Right arrows; the shell line editor clamps at the start and
     * end of the command, so tapping the prompt or past the end is safe.
     */
    public boolean handleTap(MotionEvent event) {
        TerminalSession session = currentSession();
        TerminalView view = activity.getTerminalView();
        if (session == null || view == null || session.getEmulator() == null) return false;
        TerminalEmulator emulator = session.getEmulator();
        if (emulator.isMouseTrackingActive() || emulator.isAlternateBufferActive()) return false;
        int[] columnAndRow = view.getColumnAndRow(event, true);
        int tapCol = columnAndRow[0];
        int tapRow = columnAndRow[1];
        int cursorCol = emulator.getCursorCol();
        int cursorRow = emulator.getCursorRow();

        if (selecting) {
            selCol = Math.max(0, Math.min(emulator.mColumns - 1, tapCol));
            selRow = tapRow;
            updateSelectionStatus();
            return true;
        }

        // Only taps on the current input lines: from the first wrapped line of
        // the command being typed down to the cursor row.
        int inputStartRow = cursorRow;
        TerminalBuffer screen = emulator.getScreen();
        while (inputStartRow > 0 && screen.getLineWrap(inputStartRow - 1)) inputStartRow--;
        if (tapRow < inputStartRow || tapRow > cursorRow) return false;

        int delta = (tapRow - cursorRow) * emulator.mColumns + (tapCol - cursorCol);
        if (delta == 0) return true;
        int maxDelta = emulator.mColumns * 20;
        delta = Math.max(-maxDelta, Math.min(maxDelta, delta));
        writeToSession(repeat(delta < 0 ? "\u001B[D" : "\u001B[C", Math.abs(delta)));
        return true;
    }

    // ------------------------------------------------------------------- menu

    private void showModMenu() {
        String[] options = {
            "Exportar backup completo",
            "Importar backup completo",
            "Caminho padrao de aba nova",
            "Editar atalhos da barra",
            "Tamanho da barra de atalhos"
        };
        new AlertDialog.Builder(activity)
            .setTitle("Termux modificado")
            .setItems(options, (dialog, which) -> {
                switch (which) {
                    case 0: exportDialog(); break;
                    case 1: importDialog(); break;
                    case 2:
                        textDialog("Caminho padrao de aba nova (vazio = padrao do Termux)",
                            store.getDefaultCwd(),
                            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                            text -> {
                                store.setDefaultCwd(text.trim());
                                toast(text.trim().isEmpty()
                                    ? "Caminho padrao apagado: volta ao padrao do Termux"
                                    : "Aba nova vai abrir em " + text.trim());
                            });
                        break;
                    case 3: showShortcutEditor(); break;
                    case 4: barSizeDialog(); break;
                }
            })
            .show();
    }

    private void ensureStoragePermission(Runnable action) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && ContextCompat.checkSelfPermission(activity,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(activity,
                new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE}, 9103);
            toast("Conceda a permissao de armazenamento e tente de novo");
            return;
        }
        action.run();
    }

    private void exportDialog() {
        EditText input = new EditText(activity);
        input.setText(store.getExportPath());
        input.setHint("/storage/emulated/0/Download ou ftp://usuario:senha@host:porta/pasta");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(activity)
            .setTitle("Exportar backup completo")
            .setMessage("Pasta de destino (local ou FTP). Sera criado o arquivo "
                + BackupManager.BACKUP_FILE_NAME + " com home e usr inteiros.")
            .setView(input)
            .setPositiveButton("Exportar", (d, w) -> {
                String destination = input.getText().toString().trim();
                if (destination.isEmpty()) { toast("Informe a pasta de destino"); return; }
                store.setExportPath(destination);
                ensureStoragePermission(() -> {
                    toast("Exportando backup... progresso na notificacao");
                    backupManager.exportBackup(destination, new BackupManager.Callback() {
                        @Override public void onBeforeExtract() {}
                        @Override public void onDone(boolean success, String message) {
                            handler.post(() -> new AlertDialog.Builder(activity)
                                .setTitle(success ? "Backup exportado" : "Falha no backup")
                                .setMessage(message)
                                .setPositiveButton("OK", null).show());
                        }
                    });
                });
            })
            .setNegativeButton("Cancelar", null)
            .show();
    }

    private void importDialog() {
        EditText input = new EditText(activity);
        input.setText(store.getImportPath());
        input.setHint("/storage/emulated/0/Download/TERMUX-COMPLETO.tar ou ftp://usuario:senha@host:porta/caminho/TERMUX-COMPLETO.tar");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(activity)
            .setTitle("Importar backup completo")
            .setMessage("Caminho do arquivo .tar (local ou FTP). A restauracao substitui "
                + "home e usr atuais e fecha as sessoes abertas.")
            .setView(input)
            .setPositiveButton("Importar", (d, w) -> {
                String source = input.getText().toString().trim();
                if (source.isEmpty()) { toast("Informe o caminho do arquivo"); return; }
                store.setImportPath(source);
                new AlertDialog.Builder(activity)
                    .setTitle("Confirmar restauracao")
                    .setMessage("Isso vai fechar as sessoes e substituir home e usr pelo conteudo de:\n"
                        + source + "\n\nContinuar?")
                    .setPositiveButton("Restaurar", (d2, w2) -> ensureStoragePermission(() -> {
                        toast("Importando backup... progresso na notificacao");
                        backupManager.importBackup(source, new BackupManager.Callback() {
                            @Override public void onBeforeExtract() {
                                // Close sessions so no shell writes while usr is replaced.
                                handler.post(() -> {
                                    TermuxService service = activity.getTermuxService();
                                    if (service != null) {
                                        for (TermuxSession s : new ArrayList<>(service.getTermuxSessions())) {
                                            s.getTerminalSession().finishIfRunning();
                                            service.removeTermuxSession(s.getTerminalSession());
                                        }
                                    }
                                });
                                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                            }
                            @Override public void onDone(boolean success, String message) {
                                handler.post(() -> new AlertDialog.Builder(activity)
                                    .setTitle(success ? "Backup importado" : "Falha no backup")
                                    .setMessage(message + (success
                                        ? "\n\nFeche e reabra o Termux para usar o ambiente restaurado."
                                        : ""))
                                    .setPositiveButton("OK", null).show());
                            }
                        });
                    }))
                    .setNegativeButton("Cancelar", null)
                    .show();
            })
            .setNegativeButton("Cancelar", null)
            .show();
    }

    private void barSizeDialog() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(10), dp(20), dp(10));
        TextView heightLabel = new TextView(activity);
        SeekBar heightBar = new SeekBar(activity);
        heightBar.setMax(72 - 28);
        heightBar.setProgress(store.getBarHeightDp() - 28);
        TextView widthLabel = new TextView(activity);
        SeekBar widthBar = new SeekBar(activity);
        widthBar.setMax(96 - 32);
        widthBar.setProgress(store.getBarButtonWidthDp() - 32);
        Runnable updateLabels = () -> {
            heightLabel.setText("Altura da barra: " + (heightBar.getProgress() + 28) + "dp");
            widthLabel.setText("Largura dos botoes: " + (widthBar.getProgress() + 32) + "dp");
        };
        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                updateLabels.run();
                store.setBarHeightDp(heightBar.getProgress() + 28);
                store.setBarButtonWidthDp(widthBar.getProgress() + 32);
                rebuildShortcutBar();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        };
        heightBar.setOnSeekBarChangeListener(listener);
        widthBar.setOnSeekBarChangeListener(listener);
        updateLabels.run();
        layout.addView(heightLabel);
        layout.addView(heightBar);
        layout.addView(widthLabel);
        layout.addView(widthBar);
        new AlertDialog.Builder(activity)
            .setTitle("Tamanho da barra de atalhos")
            .setView(layout)
            .setPositiveButton("OK", null)
            .show();
    }

    // ---------------------------------------------------------- shortcut editor

    private void showShortcutEditor() {
        List<String> labels = new ArrayList<>();
        for (ModStore.Shortcut s : shortcuts) {
            labels.add(("text".equals(s.type) ? "TEXTO  " : "BUFFER ") + s.value
                + (s.label == null || s.label.isEmpty() ? "" : "   [" + s.label + "]"));
        }
        ListView listView = new ListView(activity);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity,
            android.R.layout.simple_list_item_1, labels);
        listView.setAdapter(adapter);
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle("Atalhos da barra (toque para editar)")
            .setView(listView)
            .setPositiveButton("Adicionar atalho", (d, w) -> editShortcut(-1))
            .setNeutralButton("Restaurar padrao", (d, w) -> {
                shortcuts = ModStore.defaultShortcuts();
                store.saveShortcuts(shortcuts);
                rebuildShortcutBar();
            })
            .setNegativeButton("Fechar", null)
            .create();
        listView.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            editShortcut(position);
        });
        dialog.show();
    }

    private void editShortcut(int index) {
        boolean isNew = index < 0;
        ModStore.Shortcut existing = isNew
            ? new ModStore.Shortcut("buffer", "ENTER", "") : shortcuts.get(index);

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(10), dp(20), dp(10));

        RadioGroup typeGroup = new RadioGroup(activity);
        typeGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton bufferRadio = new RadioButton(activity);
        bufferRadio.setText("Buffer/tecla");
        bufferRadio.setId(View.generateViewId());
        RadioButton textRadio = new RadioButton(activity);
        textRadio.setText("Texto literal");
        textRadio.setId(View.generateViewId());
        typeGroup.addView(bufferRadio);
        typeGroup.addView(textRadio);
        typeGroup.check("text".equals(existing.type) ? textRadio.getId() : bufferRadio.getId());

        TextView hint = new TextView(activity);
        hint.setText("Buffer: ENTER, ESC, TAB, LEFT, RIGHT, UP, DOWN, HIST_UP, HIST_DOWN, "
            + "HOME, END, PGUP, PGDN, BACKSPACE, DELETE, SPACE, CLEAR_CMD, CLEAR_ALL, "
            + "SELECT, COPY, COPY_LAST, CTRL_C (qualquer CTRL_letra), ALT_letra.\n"
            + "Texto: digita exatamente o que estiver escrito (ENTER vira o texto \"ENTER\").");
        hint.setTextSize(12);

        EditText valueInput = new EditText(activity);
        valueInput.setText(existing.value);
        valueInput.setHint("Valor do atalho");
        valueInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        EditText labelInput = new EditText(activity);
        labelInput.setText(existing.label);
        labelInput.setHint("Rotulo/icone (vazio = automatico)");
        labelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        layout.addView(typeGroup);
        layout.addView(hint);
        layout.addView(valueInput);
        layout.addView(labelInput);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(layout);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
            .setTitle(isNew ? "Adicionar atalho" : "Editar atalho")
            .setView(scroll)
            .setPositiveButton("Salvar", (d, w) -> {
                String type = typeGroup.getCheckedRadioButtonId() == textRadio.getId()
                    ? "text" : "buffer";
                String value = valueInput.getText().toString();
                if ("buffer".equals(type)) value = value.trim().toUpperCase();
                if (value.isEmpty()) { toast("Informe o valor do atalho"); return; }
                String label = labelInput.getText().toString();
                ModStore.Shortcut shortcut = new ModStore.Shortcut(type, value, label);
                if (isNew) shortcuts.add(shortcut);
                else shortcuts.set(index, shortcut);
                store.saveShortcuts(shortcuts);
                rebuildShortcutBar();
            })
            .setNegativeButton("Cancelar", null);
        if (!isNew) {
            builder.setNeutralButton("Apagar / Mover", (d, w) -> {
                String[] options = {"Mover para esquerda", "Mover para direita", "Apagar atalho"};
                new AlertDialog.Builder(activity)
                    .setTitle(existing.value)
                    .setItems(options, (d2, which) -> {
                        if (which == 0 && index > 0) {
                            ModStore.Shortcut s = shortcuts.remove(index);
                            shortcuts.add(index - 1, s);
                        } else if (which == 1 && index < shortcuts.size() - 1) {
                            ModStore.Shortcut s = shortcuts.remove(index);
                            shortcuts.add(index + 1, s);
                        } else if (which == 2) {
                            shortcuts.remove(index);
                        }
                        store.saveShortcuts(shortcuts);
                        rebuildShortcutBar();
                        showShortcutEditor();
                    })
                    .show();
            });
        }
        builder.show();
    }
}
