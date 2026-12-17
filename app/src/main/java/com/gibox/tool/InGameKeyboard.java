package com.gibox.tool;

import android.app.Activity;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Zero-permission in-game PC virtual keyboard attached via Xposed as an application sub-window
 * (TYPE_APPLICATION_PANEL) bound to the game Activity's window token.
 *
 * Benefits:
 * - No SYSTEM_ALERT_WINDOW permission, no foreground service, never killed in background.
 * - Does not add views into the game's DecorView hierarchy; auto-hides when leaving the game.
 * - Pure Java (no Kotlin/Compose runtime in the game process, safe for Xposed API 82 & 102).
 * - Sends commands via control.json and records bounded window diagnostics in keyboard.txt.
 */
final class InGameKeyboard {
    private static final InGameKeyboard INSTANCE = new InGameKeyboard();
    private static final long POLL_MS = 1200L;
    private static boolean registered;

    // Also observe the public lifecycle: framework hooks on Activity.onResume may not
    // fire on every runtime. Duplicate notifications for the same host are harmless.
    static synchronized void register(android.app.Application app) {
        if (registered || app == null || !Control.supported(app.getPackageName())) return;
        try {
            app.registerActivityLifecycleCallbacks(new android.app.Application.ActivityLifecycleCallbacks() {
                public void onActivityCreated(Activity a, android.os.Bundle b) {}
                public void onActivityStarted(Activity a) {}
                public void onActivityResumed(Activity a) { InGameKeyboard.onActivityResumed(a); }
                public void onActivityPaused(Activity a) { InGameKeyboard.onActivityPaused(a); }
                public void onActivityStopped(Activity a) { InGameKeyboard.onActivityPaused(a); }
                public void onActivitySaveInstanceState(Activity a, android.os.Bundle b) {}
                public void onActivityDestroyed(Activity a) { InGameKeyboard.onActivityDestroyed(a); }
            });
            registered = true;
            android.util.Log.i("GIBox", "keyboard: lifecycle registered");
        } catch (Throwable e) { android.util.Log.e("GIBox", "keyboard: lifecycle registration failed", e); }
    }

    static void onActivityResumed(final Activity activity) {
        if (activity == null || !Control.supported(activity.getPackageName())) return;
        INSTANCE.resume(activity);
    }

    static void onActivityPaused(final Activity activity) {
        if (activity == null) return;
        INSTANCE.pause(activity);
    }

    static void onActivityDestroyed(final Activity activity) {
        if (activity == null) return;
        INSTANCE.destroy(activity);
    }

    private static final class LoadedMod {
        final String name;
        final Variants variants;
        final KeyBinds.KeySet keySet;
        final boolean hasMenu;
        LoadedMod(String name, Variants variants, KeyBinds.KeySet keySet, boolean hasMenu) {
            this.hasMenu = hasMenu;
            this.name = name;
            this.variants = variants;
            this.keySet = keySet;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private WeakReference<Activity> hostRef = new WeakReference<>(null);
    private String pkg = "";
    private boolean resumed;
    private boolean enabledByControl;
    private boolean expanded;
    private boolean dragging;
    private final KeyboardDiagnostics diagnostics = new KeyboardDiagnostics();
    private final KeyboardPanel.State panel = new KeyboardPanel.State();
    private final KeyboardSurface.Opacity opacity = new KeyboardSurface.Opacity();
    private String feedback = "点击按键切换款式 · 拖动左上角移动键盘";
    private String preferredMod = "", lastHint = "";
    private int activeModIndex;

    private KeyboardModLabels modLabels = new KeyboardModLabels();
    private List<LoadedMod> loadedMods = Collections.emptyList();
    private final Map<String, Map<String, Integer>> currentVarsByMod = new HashMap<>();
    private final Map<String, Map<String, Integer>> sessionRawByMod = new HashMap<>();
    private final Map<String, Map<String, Integer>> cycleIndicesByMod = new HashMap<>();
    private final Map<String, Set<String>> activeHoldsByMod = new HashMap<>();

    private InGameMenu menu;
    private KeyboardSurface rootView;
    private WindowManager.LayoutParams layoutParams;
    private boolean posInitialized;
    private int bubbleX = 16;
    private int bubbleY = 220;
    private int panelX = 24;
    private int panelY = 96;
    private int attachRetries;
    private int generation;
    private int windowWidth, windowHeight;
    private String lastEvent = "";
    private final Runnable retryAttach = this::ensureAttached;

    private void report(String message, Throwable error) {
        final String event = message + (error == null ? "" : ": " + error);
        if (event.equals(lastEvent)) return;
        lastEvent = event;
        final String target = pkg;
        if (error == null) android.util.Log.i("GIBox", "keyboard: " + event);
        else android.util.Log.e("GIBox", "keyboard: " + message, error);
        if (!Control.supported(target)) return;
        worker.execute(() -> {
            try {
                File folder = Control.shared(target);
                if (!folder.isDirectory()) return;
                File log = new File(folder, "keyboard.txt");
                try (java.io.FileOutputStream output = new java.io.FileOutputStream(log, log.length() < 32768)) {
                    output.write((System.currentTimeMillis() + " " + event + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {}
        });
    }

    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            syncControlAsync(false);
            main.postDelayed(this, POLL_MS);
        }
    };

    private InGameKeyboard() {}

    private void resume(final Activity activity) {
        main.post(new Runnable() {
            @Override public void run() {
                Activity prev = hostRef.get();
                if (resumed && prev == activity) return;
                generation++;
                if (prev != null && prev != activity) detachLocked(prev);
                hostRef = new WeakReference<>(activity);
                pkg = activity.getPackageName();
                panel.dock.bind(pkg, worker, main, () -> {
                    if (resumed && expanded && !dragging) rebuildView();
                });
                resumed = true;
                report("resumed " + activity.getClass().getName(), null);
                attachRetries = 0;
                main.removeCallbacks(pollTask);
                syncControlAsync(true);
                main.postDelayed(pollTask, POLL_MS);
            }
        });
    }

    private void pause(final Activity activity) {
        main.post(new Runnable() {
            @Override public void run() {
                if (!resumed || hostRef.get() != activity) return;
                generation++;
                resumed = false;
                main.removeCallbacks(pollTask);
                detachLocked(activity);
            }
        });
    }

    private void destroy(final Activity activity) {
        main.post(new Runnable() {
            @Override public void run() {
                if (hostRef.get() == activity) {
                    generation++;
                    resumed = false;
                    main.removeCallbacks(pollTask);
                    detachLocked(activity);
                    hostRef = new WeakReference<>(null);
                }
            }
        });
    }

    // Worker-owned. Keep checking the active character even when the library hasn't changed.
    private String scannedControl;
    private long nextLibraryScan;
    private void syncControlAsync(final boolean reloadModels) {
        final String targetPkg = pkg;
        if (!resumed || targetPkg == null || targetPkg.isEmpty()) return;
        final int session = generation;
        final boolean scan = expanded;
        final KeyboardModLabels previousLabels = modLabels;
        final boolean reuseList = !reloadModels && !loadedMods.isEmpty();
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    File control = new File(Control.shared(targetPkg), "control.json");
                    String raw = new String(java.nio.file.Files.readAllBytes(control.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                    long now = System.nanoTime();
                    if (scan && reuseList && raw.equals(scannedControl) && now < nextLibraryScan) {
                        Control.Status status = Control.keyboardStatus(targetPkg);
                        main.post(() -> {
                            if (session != generation || !resumed || !expanded || !enabledByControl || previousLabels != modLabels) return;
                            String hint = previousLabels.match(status);
                            boolean changedKeys = panel.syncKeys(status.keys);
                            if (hint.equals(lastHint)) {
                                if (changedKeys && !panel.settings && !dragging) rebuildView();
                                return;
                            }
                            lastHint = hint;
                            if (!hint.isEmpty()) {
                                preferredMod = "";
                                for (int i = 0; i < loadedMods.size(); i++) {
                                    if (loadedMods.get(i).name.equals(hint)) { activeModIndex = i; break; }
                                }
                            }
                            LoadedMod current = activeMod();
                            if (current != null) feedback = current.name.equals(hint) ? modLabels.status(hint) : "手动 · " + modLabels.title(current.name);
                            if (!panel.settings && !dragging) rebuildView();
                        });
                        return;
                    }
                    JSONObject ctl = new JSONObject(raw);
                    final boolean wantOn = ctl.optBoolean("inGameKeyboard", false);
                    final Set<String> selected = Control.activeMods(ctl);
                    main.post(() -> {
                        if (session != generation || !resumed) return;
                        enabledByControl = wantOn;
                        if (menu != null && !selected.contains(menu.name)) menu.close();
                        if (!wantOn) {
                            expanded = false;
                            detachLocked(hostRef.get());
                            report("disabled: inGameKeyboard=false", null);
                        } else {
                            ensureAttached();
                        }
                    });
                    // A missing/broken MOD must never prevent the launcher from appearing.
                    if (!wantOn || !scan) return;
                    JSONObject varsObj = ctl.optJSONObject("variables");
                    File modelsDir = Control.models(targetPkg);
                    File[] dirs = modelsDir.listFiles();
                    if (dirs != null) Arrays.sort(dirs);
                    final KeyboardModLabels labels = new KeyboardModLabels();
                    final List<LoadedMod> enabledList = new ArrayList<>();
                    final Map<String, Map<String, Integer>> varsMap = new HashMap<>();
                    if (dirs != null) {
                        for (File d : dirs) {
                            if (!d.isDirectory() || d.getName().startsWith(".") || !ModelManifest.exists(d)) continue;
                            String name = d.getName();
                            if (!selected.contains(name)) continue;
                            KeyBinds.KeySet ks = KeyBinds.load(d, null);
                            if (ks == null) ks = new KeyBinds.KeySet();
                            if (!ks.hasKeyboardKeys() && !new File(d, "menu2d/menu.json").isFile()) continue;
                            ModelManifest man = null;
                            try { man = ModelManifest.read(d); } catch (Throwable ignored) {}
                            Variants variants = man != null ? Variants.fromManifest(man) : null;
                            Map<String, Integer> cur = new LinkedHashMap<>();
                            if (variants != null) cur.putAll(variants.defaults);
                            JSONObject mv = varsObj != null ? varsObj.optJSONObject(name) : null;
                            if (mv != null) {
                                Iterator<String> it = mv.keys();
                                while (it.hasNext()) {
                                    String k = it.next();
                                    cur.put(k, mv.optInt(k, cur.containsKey(k) ? cur.get(k) : 0));
                                }
                            }
                            varsMap.put(name, cur);
                            labels.add(name, man, null);
                            enabledList.add(new LoadedMod(name, variants, ks, new File(d, "menu2d/menu.json").isFile()));
                        }
                    }
                    labels.finish();
                    scannedControl = raw;
                    nextLibraryScan = now + 6_000_000_000L;
                    final Control.Status status = Control.keyboardStatus(targetPkg);
                    final String activeHint = labels.match(status);
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (session != generation || !resumed || !enabledByControl || !expanded) return;
                            String previous = activeMod() == null ? "" : activeMod().name;
                            boolean changed = !modLabels.sameAs(labels);
                            modLabels = labels;
                            loadedMods = enabledList;
                            currentVarsByMod.clear();
                            currentVarsByMod.putAll(varsMap);
                            sessionRawByMod.keySet().retainAll(varsMap.keySet());
                            cycleIndicesByMod.keySet().retainAll(varsMap.keySet());
                            activeHoldsByMod.keySet().retainAll(varsMap.keySet());
                            if (!activeHint.isEmpty() && !lastHint.equals(activeHint)) preferredMod = "";
                            changed |= !lastHint.equals(activeHint);
                            lastHint = activeHint;
                            if (!varsMap.containsKey(preferredMod)) preferredMod = "";
                            String pick = !preferredMod.isEmpty() ? preferredMod : activeHint.isEmpty() ? previous : activeHint;
                            activeModIndex = 0;
                            for (int i = 0; i < loadedMods.size(); i++) {
                                if (loadedMods.get(i).name.equals(pick)) { activeModIndex = i; break; }
                            }
                            String next = activeMod() == null ? "" : activeMod().name;
                            if (changed || !previous.equals(next)) feedback = next.isEmpty() ? "" : next.equals(activeHint) ? modLabels.status(next) : "手动 · " + modLabels.title(next);
                            changed |= panel.syncKeys(status.keys);
                            if (!dragging && !panel.settings && (reloadModels || changed || !previous.equals(next))) rebuildView();
                        }
                    });
                } catch (Throwable e) {
                    main.post(() -> { if (session == generation && resumed) report("control or MOD read failed", e); });
                }
            }
        });
    }

    private LoadedMod activeMod() {
        return activeModIndex >= 0 && activeModIndex < loadedMods.size() ? loadedMods.get(activeModIndex) : null;
    }

    private final Runnable refreshKeys = () -> {
        if (!expanded || !resumed || !enabledByControl) return;
        final int session = generation;
        final String client = pkg;
        worker.execute(() -> {
            Control.Status status = Control.keyboardStatus(client);
            main.post(() -> {
                if (session == generation && resumed && expanded && enabledByControl
                    && panel.syncKeys(status.keys) && !panel.settings && !dragging) rebuildView();
            });
        });
    };
    private void requestKeys() {
        main.removeCallbacks(refreshKeys);
        main.postDelayed(refreshKeys, 180L);
    }

    private void fireKey(String code, int mods) {
        final LoadedMod m = activeMod();
        if (m == null) return;
        Map<String, Integer> curVars = currentVarsByMod.get(m.name);
        if (curVars == null) { curVars = new LinkedHashMap<>(); currentVarsByMod.put(m.name, curVars); }
        Map<String, Integer> sRaw = sessionRawByMod.get(m.name);
        if (sRaw == null) { sRaw = new LinkedHashMap<>(); sessionRawByMod.put(m.name, sRaw); }
        Map<String, Integer> cycles = cycleIndicesByMod.get(m.name);
        if (cycles == null) { cycles = new HashMap<>(); cycleIndicesByMod.put(m.name, cycles); }
        Set<String> holds = activeHoldsByMod.get(m.name);
        if (holds == null) { holds = new HashSet<>(); activeHoldsByMod.put(m.name, holds); }

        // Deliver the original chord even when its variables are not model variants, or a
        // condition depends on an INI-only value unavailable to the Java approximation.
        if (m.hasMenu && !m.keySet.match(code, mods).isEmpty()) {
            if (menu != null && menu.name.equals(m.name)) menu.press(code, mods);
            else openMenu(hostRef.get(), m, code, mods);
        }
        final KeyBinds.TriggerResult res = KeyBinds.trigger(
            m.keySet, code, mods, curVars, sRaw,
            m.variants != null ? m.variants.values : null,
            m.variants != null ? m.variants.defaults : null,
            cycles, holds, true);
        sRaw.clear();
        sRaw.putAll(res.rawState);
        curVars.putAll(res.modelUpdates);
        feedback = KeyboardPanel.keyTitle(new KeyBinds.KeyChord(code, mods, 0, false, ""));
        if (res.handled()) {
            final String targetPkg = pkg;
            final String modelName = m.name;
            final Map<String, Integer> updates = new LinkedHashMap<>(res.modelUpdates);
            final List<KeyBinds.LogicAction> actions = new ArrayList<>(res.logicActions);
            worker.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (!actions.isEmpty()) {
                            for (int i = 0; i < actions.size(); i++) {
                                KeyBinds.LogicAction act = actions.get(i);
                                Map<String, Integer> vw = (i == actions.size() - 1) ? updates : Collections.<String, Integer>emptyMap();
                                Control.overlayKey(targetPkg, modelName, act, vw);
                            }
                        } else if (!updates.isEmpty()) {
                            Control.overlayVariables(targetPkg, modelName, updates);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }
        requestKeys();
        rebuildView();
    }

    private void toggleMenu(Activity act, LoadedMod mod) {
        if (menu != null) {
            boolean same = menu.name.equals(mod.name) && menu.visible();
            menu.close();
            if (same) { rebuildView(); return; }
        }
        openMenu(act, mod, null, 0);
        rebuildView();
    }

    private void openMenu(Activity act, LoadedMod mod, String code, int mods) {
        if (act == null || !resumed) return;
        if (menu != null) menu.close();
        try {
            preferredMod = mod.name;
            menu = new InGameMenu(act, pkg, mod.name, main, worker, new InGameMenu.Listener() {
                @Override public void changed(Map<String,Integer> updates) {
                    Map<String,Integer> values = currentVarsByMod.get(mod.name);
                    if (values != null) values.putAll(updates);
                    feedback = "2D 菜单：" + updates;
                    if (expanded) requestKeys();
                    if (expanded && !dragging && !panel.settings) rebuildView();
                }
                @Override public void dismissed() { menu = null; }
            });
            menu.open(mod.keySet, mod.variants, new LinkedHashMap<>(currentVarsByMod.get(mod.name)), code, mods);
            if (code == null) expanded = false;
        } catch (Throwable e) {
            if (menu != null) menu.close();
            feedback = "无法打开菜单：" + e.getMessage(); report("menu open failed", e);
        }
    }

    // ---------------------------------------------------------------- Window Management

    private void ensureAttached() {
        final Activity act = hostRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || !resumed || !enabledByControl) return;
        Window win = act.getWindow();
        View decor = win == null ? null : win.getDecorView();
        IBinder token = decor == null ? null : decor.getWindowToken();
        main.removeCallbacks(retryAttach);
        if (token == null) {
            report("waiting for activity window token", null);
            if (rootView != null) detachLocked(act);
            if (++attachRetries <= 12) main.postDelayed(retryAttach, 200L);
            return;
        }
        attachRetries = 0;
        DisplayMetrics metrics = act.getResources().getDisplayMetrics();
        boolean resized = windowWidth != metrics.widthPixels || windowHeight != metrics.heightPixels;
        if (rootView != null && rootView.isAttachedToWindow() && layoutParams != null
                && layoutParams.token == token && !resized) return;
        if (resized && menu != null) menu.close();
        if (resized) posInitialized = false;
        if (!posInitialized) {
            DisplayMetrics dm = act.getResources().getDisplayMetrics();
            bubbleX = Math.max(0, dm.widthPixels - dp(act, 56f));
            bubbleY = Math.round(dm.heightPixels * 0.28f);
            posInitialized = true;
        }
        rebuildView();
    }

    private void detachLocked(Activity act) {
        dragging = false;
        main.removeCallbacks(refreshKeys);
        main.removeCallbacks(retryAttach);
        if (menu != null) menu.close();
        if (rootView != null && act != null) {
            try {
                WindowManager wm = act.getWindowManager();
                if (wm != null) wm.removeViewImmediate(rootView);
            } catch (Throwable ignored) {
                try {
                    WindowManager wm = act.getWindowManager();
                    if (wm != null) wm.removeView(rootView);
                } catch (Throwable ignored2) {}
            }
        }
        rootView = null;
        layoutParams = null;
    }

    private void rebuildView() {
        try { mountView(); }
        catch (Throwable error) {
            report("window construction failed", error);
            expanded = false;
        }
    }

    private void mountView() {
        Activity act = hostRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || !resumed || !enabledByControl) return;
        Window win = act.getWindow();
        if (win == null) return;
        View decor = win.getDecorView();
        if (decor == null) return;
        IBinder token = decor.getWindowToken();
        if (token == null) { ensureAttached(); return; }
        WindowManager wm = act.getWindowManager();
        if (wm == null) { report("missing WindowManager", null); return; }

        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int sw = dm.widthPixels;
        int sh = dm.heightPixels;
        windowWidth = sw;
        windowHeight = sh;
        bubbleX = clamp(bubbleX, 0, Math.max(0, sw - dp(act, 48f)));
        bubbleY = clamp(bubbleY, dp(act, 16f), Math.max(dp(act, 16f), sh - dp(act, 60f)));
        int width = expanded ? panel.width(act, sw) : dp(act, 46f);
        View content = expanded ? buildPanelView(act, width) : buildBubbleView(act);
        if (expanded) {
            panelX = panel.dock.x(sw, width, dp(act, 8));
            panelY = KeyboardPanel.fit(content, width, sh, panel.dock.y(sh, dp(act, 36)), dp(act, 8));
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
            width,
            expanded ? WindowManager.LayoutParams.WRAP_CONTENT : width,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        lp.token = token;
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = expanded ? panelX : bubbleX;
        lp.y = expanded ? panelY : bubbleY;

        if (rootView != null && rootView.isAttachedToWindow() && layoutParams != null && layoutParams.token == token) {
            rootView.replace(content, expanded, opacity);
            rootView.resize(wm, layoutParams, lp);
            return;
        }
        detachLocked(act);
        KeyboardSurface newView = new KeyboardSurface(act);
        newView.replace(content, expanded, opacity);
        rootView = newView;
        layoutParams = lp;
        try {
            wm.addView(newView, lp);
            main.postDelayed(() -> {
                if (rootView != newView || !resumed) return;
                report((expanded ? "panel" : "bubble") + " attached=" + newView.isAttachedToWindow()
                    + " shown=" + newView.isShown() + " size=" + newView.getWidth() + "x" + newView.getHeight()
                    + " at=" + lp.x + "," + lp.y, null);
            }, 350L);
        } catch (Throwable e) {
            report("WindowManager.addView failed", e);
            expanded = false;
            rootView = null;
            layoutParams = null;
        }
    }

    // ---------------------------------------------------------------- UI Builders

    private int dp(Activity act, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.getResources().getDisplayMetrics()));
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    private View buildBubbleView(final Activity act) {
        final int size = dp(act, 46f);
        TextView tv = KeyboardPanel.bubble(act);
        final float[] down = new float[2];
        final int[] start = new int[2];
        final boolean[] moved = new boolean[1];
        tv.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                WindowManager.LayoutParams lp = layoutParams;
                if (lp == null) return false;
                WindowManager wm = act.getWindowManager();
                int action = ev.getAction();
                if (action == MotionEvent.ACTION_DOWN) {
                    down[0] = ev.getRawX(); down[1] = ev.getRawY();
                    start[0] = lp.x; start[1] = lp.y;
                    moved[0] = false;
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    int dx = Math.round(ev.getRawX() - down[0]);
                    int dy = Math.round(ev.getRawY() - down[1]);
                    if (Math.abs(dx) > dp(act, 5f) || Math.abs(dy) > dp(act, 5f)) moved[0] = true;
                    if (moved[0] && wm != null && rootView != null) {
                        DisplayMetrics dm = act.getResources().getDisplayMetrics();
                        lp.x = clamp(start[0] + dx, 0, Math.max(0, dm.widthPixels - size));
                        lp.y = clamp(start[1] + dy, dp(act, 16f), Math.max(dp(act, 16f), dm.heightPixels - size - dp(act, 16f)));
                        bubbleX = lp.x; bubbleY = lp.y;
                        try { wm.updateViewLayout(rootView, lp); } catch (Throwable ignored) {}
                    }
                    return true;
                } else if (action == MotionEvent.ACTION_UP) {
                    if (!moved[0]) {
                        loadedMods = Collections.emptyList();
                        expanded = true;
                        syncControlAsync(true);
                        rebuildView();
                    } else if (wm != null && rootView != null) {
                        DisplayMetrics dm = act.getResources().getDisplayMetrics();
                        lp.x = (lp.x + size / 2 < dm.widthPixels / 2) ? dp(act, 8f) : Math.max(0, dm.widthPixels - size - dp(act, 8f));
                        bubbleX = lp.x;
                        try { wm.updateViewLayout(rootView, lp); } catch (Throwable ignored) {}
                    }
                    return true;
                }
                return false;
            }
        });
        return tv;
    }

    private View buildPanelView(Activity act, int width) {
        LoadedMod active = activeMod();
        panel.select(active == null ? "" : active.name);
        KeyboardPanel ui = new KeyboardPanel(act, panel, width, opacity, this::rebuildView,
            () -> { feedback = "刷新 MOD 列表"; syncControlAsync(true); },
            () -> { expanded = false; rebuildView(); });
        attachDrag(act, ui.header);
        if (panel.settings) {
            final int session = generation;
            return ui.settings(diagnostics, pkg, worker, main,
                () -> session == generation && resumed && enabledByControl && expanded && panel.settings);
        }
        if (active != null && active.hasMenu) ui.action("2D 菜单", () -> toggleMenu(act, active));
        for (int i = 0; i < loadedMods.size(); i++) {
            final int index = i;
            LoadedMod mod = loadedMods.get(i);
            ui.chip(modLabels.title(mod.name), index == activeModIndex, () -> {
                if (menu != null && !menu.name.equals(mod.name)) menu.close();
                activeModIndex = index;
                preferredMod = mod.name;
                feedback = modLabels.status(mod.name);
                rebuildView();
            });
        }
        String name = panel.target;
        return ui.finish(feedback, active == null ? null : active.keySet,
            activeHoldsByMod.get(name), this::fireKey);
    }

    private void attachDrag(final Activity act, View handle) {
        final float[] down = new float[2];
        final int[] start = new int[2];
        handle.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                WindowManager.LayoutParams lp = layoutParams;
                if (lp == null) return false;
                WindowManager wm = act.getWindowManager();
                int action = ev.getAction();
                if (action == MotionEvent.ACTION_DOWN) {
                    down[0] = ev.getRawX(); down[1] = ev.getRawY();
                    start[0] = lp.x; start[1] = lp.y;
                    dragging = true;
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE && wm != null && rootView != null) {
                    DisplayMetrics dm = act.getResources().getDisplayMetrics();
                    int dx = Math.round(ev.getRawX() - down[0]);
                    int dy = Math.round(ev.getRawY() - down[1]);
                    lp.x = clamp(start[0] + dx, 0, Math.max(0, dm.widthPixels - lp.width));
                    lp.y = clamp(start[1] + dy, dp(act, 8f), Math.max(dp(act, 8f), dm.heightPixels - rootView.getHeight() - dp(act, 8f)));
                    try { wm.updateViewLayout(rootView, lp); } catch (Throwable ignored) {}
                    return true;
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    dragging = false;
                    if (action == MotionEvent.ACTION_UP && (start[0]!=lp.x || start[1]!=lp.y)) {
                        DisplayMetrics dm = act.getResources().getDisplayMetrics();
                        panel.dock.moved(lp.x, lp.y, lp.width, dm.widthPixels, dm.heightPixels);
                    }
                    rebuildView();
                    return true;
                }
                return false;
            }
        });
    }
}
