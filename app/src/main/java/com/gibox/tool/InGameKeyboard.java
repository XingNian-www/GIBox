package com.gibox.tool;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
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
        final boolean enabled;
        final Variants variants;
        final KeyBinds.KeySet keySet;
        final boolean hasMenu;
        LoadedMod(String name, boolean enabled, Variants variants, KeyBinds.KeySet keySet, boolean hasMenu) {
            this.hasMenu = hasMenu;
            this.name = name;
            this.enabled = enabled;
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
    private boolean logicCore;
    private boolean expanded;
    private int mode; // 0=Smart, 1=PC Keyboard, 2=Numpad
    private int heldMods;
    private boolean showFnRow;
    private final KeyboardSurface.Opacity opacity = new KeyboardSurface.Opacity();
    private String feedback = "点亮键帽即可实时切换游戏内款式";
    private String preferredMod = "";
    private int activeModIndex;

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

    private void syncControlAsync(final boolean reloadModels) {
        final String targetPkg = pkg;
        if (!resumed || targetPkg == null || targetPkg.isEmpty()) return;
        final int session = generation;
        final boolean scan = expanded;
        final String preferred = preferredMod;
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    File control = new File(Control.shared(targetPkg), "control.json");
                    JSONObject ctl = new JSONObject(new String(java.nio.file.Files.readAllBytes(control.toPath()), java.nio.charset.StandardCharsets.UTF_8));
                    final boolean wantOn = ctl.optBoolean("inGameKeyboard", false);
                    final JSONArray selectedNames = ctl.optJSONArray("selected");
                    main.post(() -> {
                        if (session != generation || !resumed) return;
                        enabledByControl = wantOn;
                        if (menu != null) {
                            boolean selectedNow = false;
                            if (selectedNames != null) for (int i=0; i<selectedNames.length(); i++)
                                if (menu.name.equals(selectedNames.optString(i))) selectedNow = true;
                            if (!selectedNow) menu.close();
                        }
                        if (!wantOn) {
                            expanded = false;
                            detachLocked(hostRef.get());
                            report("disabled: inGameKeyboard=false", null);
                        } else ensureAttached();
                    });
                    // A missing/broken MOD must never prevent the launcher from appearing.
                    if (!wantOn || !scan) return;
                    final boolean lc = ctl.optJSONObject("experiments") != null && ctl.optJSONObject("experiments").optBoolean("logicCore", false);
                    Set<String> selected = new LinkedHashSet<>();
                    JSONArray selArr = ctl.optJSONArray("selected");
                    if (selArr != null) {
                        for (int i = 0; i < selArr.length(); i++) {
                            String n = selArr.optString(i);
                            if (n != null && !n.isEmpty()) selected.add(n);
                        }
                    }
                    JSONObject varsObj = ctl.optJSONObject("variables");
                    File modelsDir = Control.models(targetPkg);
                    File[] dirs = modelsDir.listFiles();
                    if (dirs != null) Arrays.sort(dirs);
                    final List<LoadedMod> enabledList = new ArrayList<>();
                    final List<LoadedMod> otherList = new ArrayList<>();
                    final Map<String, Map<String, Integer>> varsMap = new HashMap<>();
                    if (dirs != null) {
                        for (File d : dirs) {
                            if (!d.isDirectory() || d.getName().startsWith(".") || !ModelManifest.exists(d)) continue;
                            String name = d.getName();
                            boolean isEn = selected.contains(name);
                            if (!isEn && !name.equals(preferred)) continue;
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
                            LoadedMod lm = new LoadedMod(name, isEn, variants, ks, new File(d, "menu2d/menu.json").isFile());
                            if (isEn) enabledList.add(lm); else otherList.add(lm);
                        }
                        if (enabledList.isEmpty() && otherList.isEmpty()) {
                            for (File d : dirs) {
                                if (!d.isDirectory() || d.getName().startsWith(".") || !ModelManifest.exists(d)) continue;
                                KeyBinds.KeySet ks = KeyBinds.load(d, null);
                                if (ks == null) ks = new KeyBinds.KeySet();
                                if (!ks.hasKeyboardKeys() && !new File(d, "menu2d/menu.json").isFile()) continue;
                                ModelManifest man = null;
                                try { man = ModelManifest.read(d); } catch (Throwable ignored) {}
                                Variants variants = man != null ? Variants.fromManifest(man) : null;
                                Map<String, Integer> cur = new LinkedHashMap<>();
                                if (variants != null) cur.putAll(variants.defaults);
                                varsMap.put(d.getName(), cur);
                                otherList.add(new LoadedMod(d.getName(), false, variants, ks, new File(d, "menu2d/menu.json").isFile()));
                                if (otherList.size() >= 8) break;
                            }
                        }
                    }
                    String hintModel = "";
                    try {
                        Control.Status st = Control.status(targetPkg);
                        if (st.loaded && st.model != null && !st.model.isEmpty()) hintModel = st.model;
                    } catch (Throwable ignored) {}
                    final List<LoadedMod> merged = new ArrayList<>(enabledList.size() + otherList.size());
                    merged.addAll(enabledList);
                    merged.addAll(otherList);
                    final String activeHint = hintModel;
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (session != generation || !resumed || !enabledByControl || !expanded) return;
                            boolean wasEmpty = loadedMods.isEmpty();
                            logicCore = lc;
                            loadedMods = merged;
                            currentVarsByMod.clear();
                            currentVarsByMod.putAll(varsMap);
                            String pick = (preferredMod != null && !preferredMod.isEmpty()) ? preferredMod : activeHint;
                            if (pick != null && !pick.isEmpty()) {
                                for (int i = 0; i < loadedMods.size(); i++) {
                                    if (loadedMods.get(i).name.equals(pick)) { activeModIndex = i; break; }
                                }
                            }
                            if (activeModIndex >= loadedMods.size()) activeModIndex = 0;
                            if (reloadModels || wasEmpty != loadedMods.isEmpty()) rebuildView();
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
        if (m.enabled && m.hasMenu && !m.keySet.match(code, mods).isEmpty()) {
            if (menu != null && menu.name.equals(m.name)) menu.press(code, mods);
            else openMenu(hostRef.get(), m, code, mods);
        }
        final KeyBinds.TriggerResult res = KeyBinds.trigger(
            m.keySet, code, mods, curVars, sRaw,
            m.variants != null ? m.variants.values : null,
            m.variants != null ? m.variants.defaults : null,
            cycles, holds);
        sRaw.clear();
        sRaw.putAll(res.rawState);
        curVars.putAll(res.modelUpdates);
        feedback = res.summary;
        if (res.handled()) {
            final String targetPkg = pkg;
            final String modelName = m.name;
            final boolean useLogic = logicCore;
            final Map<String, Integer> updates = new LinkedHashMap<>(res.modelUpdates);
            final List<KeyBinds.LogicAction> actions = new ArrayList<>(res.logicActions);
            worker.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (useLogic && !actions.isEmpty()) {
                            for (int i = 0; i < actions.size(); i++) {
                                KeyBinds.LogicAction act = actions.get(i);
                                Map<String, Integer> vw = (i == actions.size() - 1) ? updates : Collections.<String, Integer>emptyMap();
                                Control.keyInputWithVariables(targetPkg, modelName, act.file, act.section, act.back, act.select, act.hold, vw);
                            }
                        } else if (!updates.isEmpty()) {
                            Control.setVariables(targetPkg, modelName, updates);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }
        rebuildView();
    }

    private void toggleMenu(Activity act, LoadedMod mod) {
        if (menu != null) {
            boolean same = menu.name.equals(mod.name) && menu.visible();
            menu.close();
            if (same) { rebuildView(); return; }
        }
        if (!mod.enabled) { feedback = "请先启用此 MOD"; rebuildView(); return; }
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
                    if (expanded) rebuildView();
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
            panelX = dp(act, 12f);
            panelY = dp(act, 36f);
            posInitialized = true;
        }
        rebuildView();
    }

    private void detachLocked(Activity act) {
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
        panelX = clamp(panelX, 0, Math.max(0, sw - dp(act, 120f)));
        panelY = clamp(panelY, dp(act, 8f), Math.max(dp(act, 8f), sh - dp(act, 120f)));

        View content = expanded ? buildPanelView(act, sw) : buildBubbleView(act);
        int width = expanded ? Math.min(dp(act, 470f), Math.round(sw * 0.94f)) : dp(act, 46f);
        panelX = clamp(panelX, 0, Math.max(0, sw - width));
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

    private GradientDrawable roundedBg(Activity act, int fill, int stroke, float radiusDp, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(act, radiusDp));
        if (stroke != Color.TRANSPARENT) d.setStroke(dp(act, strokeDp), stroke);
        return d;
    }

    private View buildBubbleView(final Activity act) {
        final int size = dp(act, 46f);
        TextView tv = new TextView(act);
        tv.setText("\u2328");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(roundedBg(act, Color.argb(215, 24, 28, 38), Color.argb(200, 99, 179, 237), 23f, 1.5f));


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

    private View buildPanelView(final Activity act, int screenW) {
        final int accent = Color.rgb(96, 178, 255);
        final int accentFill = Color.argb(72, 96, 178, 255);
        final int cardBg = Color.argb(232, 18, 22, 30);
        final int keyBg = Color.argb(215, 36, 42, 56);
        final int borderMuted = Color.argb(120, 148, 163, 184);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(roundedBg(act, cardBg, Color.argb(160, 96, 178, 255), 14f, 1f));
        root.setPadding(dp(act, 8f), dp(act, 6f), dp(act, 8f), dp(act, 8f));

        // 1) Header bar
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(act, 2f), dp(act, 2f), dp(act, 2f), dp(act, 4f));

        TextView titleTv = new TextView(act);
        titleTv.setText("\u22ee \u865a\u62df\u952e\u76d8");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setPadding(dp(act, 4f), dp(act, 2f), dp(act, 6f), dp(act, 2f));
        header.addView(titleTv);
        attachDrag(act, header);

        String[] modeLabels = {"智能", "键盘", "小键盘"};
        for (int m = 0; m < modeLabels.length; m++) {
            final int targetMode = m;
            header.addView(pillButton(act, modeLabels[m], mode == m, accent, accentFill, keyBg, borderMuted, 0, new View.OnClickListener() {
                @Override public void onClick(View v) { mode = targetMode; rebuildView(); }
            }));
        }

        header.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1f));

        header.addView(pillButton(act, "刷", false, accent, accentFill, keyBg, borderMuted, 0, new View.OnClickListener() {
            @Override public void onClick(View v) { feedback = "已刷新启用 MOD 列表"; syncControlAsync(true); }
        }));
        header.addView(pillButton(act, "—", false, accent, accentFill, keyBg, borderMuted, 0, new View.OnClickListener() {
            @Override public void onClick(View v) { expanded = false; rebuildView(); }
        }));
        root.addView(header);
        opacity.addSlider(root, act);

        // 2) Active MOD strip
        if (!loadedMods.isEmpty()) {
            HorizontalScrollView hsv = new HorizontalScrollView(act);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout modRow = new LinearLayout(act);
            modRow.setOrientation(LinearLayout.HORIZONTAL);
            final LoadedMod target = activeMod();
            if (target != null && target.hasMenu) modRow.addView(pillButton(act, "2D 菜单", true, accent, accentFill, keyBg, borderMuted, 0,
                v -> toggleMenu(act, target)));
            for (int i = 0; i < loadedMods.size(); i++) {
                final int idx = i;
                final LoadedMod lm = loadedMods.get(i);
                String txt = lm.enabled ? lm.name : (lm.name + "(未启)");
                modRow.addView(pillButton(act, txt, idx == activeModIndex, accent, accentFill, keyBg, borderMuted, 14, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (menu != null && !menu.name.equals(lm.name)) menu.close();
                        activeModIndex = idx;
                        preferredMod = lm.name;
                        heldMods = 0;
                        feedback = "已切换目标：" + lm.name;
                        rebuildView();
                    }
                }));
            }
            hsv.addView(modRow);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(act, 4f);
            root.addView(hsv, hlp);
        }

        // 3) Status feedback line
        LoadedMod active = activeMod();
        TextView statusTv = new TextView(act);
        statusTv.setText(active == null ? "当前没有带 PC 按键的 MOD（请先导入或启用 MOD）" : feedback);
        statusTv.setTextColor(Color.rgb(186, 230, 253));
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        statusTv.setMaxLines(1);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusTv.setBackground(roundedBg(act, Color.argb(60, 56, 189, 248), Color.TRANSPARENT, 6f, 0f));
        statusTv.setPadding(dp(act, 8f), dp(act, 4f), dp(act, 8f), dp(act, 4f));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(act, 6f);
        root.addView(statusTv, slp);

        if (active == null) return root;

        KeyBinds.KeySet keySet = active.keySet;
        Set<String> boundForMods = keySet.boundKeysForMods(heldMods);
        int usedMods = keySet.usedModifierMask();

        if (mode == 0) {
            List<KeyBinds.SmartButton> buttons = keySet.smartButtons();
            Map<String, Integer> rawState = KeyBinds.buildRawState(keySet, currentVarsByMod.get(active.name), sessionRawByMod.get(active.name));
            Map<String, Integer> cycles = cycleIndicesByMod.get(active.name);
            Set<String> holds = activeHoldsByMod.get(active.name);
            int cols = screenW >= dp(act, 600f) ? 4 : 3;
            LinearLayout grid = new LinearLayout(act);
            grid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout rowLayout = null;
            for (int i = 0; i < buttons.size(); i++) {
                final KeyBinds.SmartButton btn = buttons.get(i);
                if (i % cols == 0) {
                    rowLayout = new LinearLayout(act);
                    rowLayout.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.bottomMargin = dp(act, 4f);
                    grid.addView(rowLayout, rlp);
                }
                String step = "";
                String secLow = btn.primary.stateKey();
                if ("cycle".equals(btn.primary.type) && !btn.primary.presets.isEmpty()) {
                    Integer rem = cycles != null ? cycles.get(secLow) : null;
                    int idx = KeyBinds.currentCycleIndex(btn.primary, rawState, keySet.defaults, rem);
                    if (idx >= 0) step = " " + (idx + 1) + "/" + btn.primary.presets.size();
                } else if ("hold".equals(btn.primary.type)) {
                    if (holds != null && holds.contains(secLow)) step = " [按住]";
                }
                LinearLayout cell = new LinearLayout(act);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setBackground(roundedBg(act, keyBg, Color.argb(150, 96, 178, 255), 8f, 1f));
                cell.setPadding(dp(act, 6f), dp(act, 5f), dp(act, 6f), dp(act, 5f));
                cell.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { fireKey(btn.chord.key, btn.chord.reqMods); }
                });

                TextView topTv = new TextView(act);
                topTv.setText(btn.chord.label() + step);
                topTv.setTextColor(accent);
                topTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                topTv.setTypeface(null, Typeface.BOLD);
                topTv.setMaxLines(1);
                topTv.setEllipsize(TextUtils.TruncateAt.END);
                cell.addView(topTv);

                TextView botTv = new TextView(act);
                botTv.setText(btn.label);
                botTv.setTextColor(Color.WHITE);
                botTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                botTv.setMaxLines(1);
                botTv.setEllipsize(TextUtils.TruncateAt.END);
                cell.addView(botTv);

                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i % cols != cols - 1) clp.rightMargin = dp(act, 4f);
                rowLayout.addView(cell, clp);
            }
            int rem = buttons.size() % cols;
            if (rem != 0 && rowLayout != null) {
                for (int k = 0; k < cols - rem; k++) rowLayout.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1f));
            }
            ScrollView scroll = new ScrollView(act);
            scroll.setVerticalScrollBarEnabled(true);
            scroll.addView(grid);
            LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                buttons.size() > cols * 3 ? dp(act, 185f) : ViewGroup.LayoutParams.WRAP_CONTENT);
            root.addView(scroll, sclp);
        } else if (mode == 1) {
            root.addView(buildModRow(act, usedMods, true, accent, accentFill, keyBg, borderMuted));
            if (showFnRow) root.addView(buildKeyRow(act, KeyBinds.ROW_FN, boundForMods, accent, accentFill, keyBg, borderMuted, false));
            root.addView(buildKeyRow(act, KeyBinds.ROW_NUM, boundForMods, accent, accentFill, keyBg, borderMuted, false));
            root.addView(buildKeyRow(act, KeyBinds.ROW_TOP, boundForMods, accent, accentFill, keyBg, borderMuted, false));
            root.addView(buildKeyRow(act, KeyBinds.ROW_MID, boundForMods, accent, accentFill, keyBg, borderMuted, false));
            root.addView(buildKeyRow(act, KeyBinds.ROW_BOT, boundForMods, accent, accentFill, keyBg, borderMuted, false));
            root.addView(buildKeyRow(act, KeyBinds.ROW_NAV, boundForMods, accent, accentFill, keyBg, borderMuted, false));
        } else {
            root.addView(buildModRow(act, usedMods, false, accent, accentFill, keyBg, borderMuted));
            for (String[] row : KeyBinds.ROWS_NUMPAD) {
                root.addView(buildKeyRow(act, row, boundForMods, accent, accentFill, keyBg, borderMuted, true));
            }
        }
        return root;
    }

    private LinearLayout buildModRow(final Activity act, int usedMods, boolean showFnToggle, int accent, int accentFill, int keyBg, int borderMuted) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int[] bits = {KeyBinds.MOD_CTRL, KeyBinds.MOD_ALT, KeyBinds.MOD_SHIFT};
        String[] labels = {"CTRL", "ALT", "SHIFT"};
        for (int i = 0; i < bits.length; i++) {
            final int bit = bits[i];
            boolean latched = (heldMods & bit) != 0;
            boolean used = (usedMods & bit) != 0;
            TextView tv = new TextView(act);
            tv.setText(used && !latched ? (labels[i] + " •") : labels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextColor(latched ? Color.BLACK : (used ? accent : Color.WHITE));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            tv.setTypeface(null, Typeface.BOLD);
            tv.setBackground(roundedBg(act, latched ? accent : (used ? accentFill : keyBg), (latched || used) ? accent : borderMuted, 6f, 1f));
            tv.setPadding(dp(act, 4f), dp(act, 5f), dp(act, 4f), dp(act, 5f));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { heldMods ^= bit; rebuildView(); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(act, 4f);
            row.addView(tv, lp);
        }
        if (showFnToggle) {
            TextView fnTv = new TextView(act);
            fnTv.setText("F1-12");
            fnTv.setGravity(Gravity.CENTER);
            fnTv.setTextColor(showFnRow ? accent : Color.LTGRAY);
            fnTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            fnTv.setBackground(roundedBg(act, showFnRow ? accentFill : keyBg, showFnRow ? accent : borderMuted, 6f, 1f));
            fnTv.setPadding(dp(act, 8f), dp(act, 5f), dp(act, 8f), dp(act, 5f));
            fnTv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showFnRow = !showFnRow; rebuildView(); }
            });
            row.addView(fnTv);
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(act, 4f);
        row.setLayoutParams(rlp);
        return row;
    }

    private LinearLayout buildKeyRow(final Activity act, String[] keys, Set<String> bound, int accent, int accentFill, int keyBg, int borderMuted, boolean tall) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < keys.length; i++) {
            final String code = keys[i];
            boolean hit = bound.contains(code);
            TextView tv = new TextView(act);
            tv.setText(KeyBinds.KeyChord.prettyKey(code).replace("NUM ", "N"));
            tv.setGravity(Gravity.CENTER);
            tv.setMaxLines(1);
            tv.setTextColor(hit ? accent : Color.argb(200, 226, 232, 240));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, (code.length() > 3 && !tall) ? 9f : 11f);
            tv.setTypeface(null, hit ? Typeface.BOLD : Typeface.NORMAL);
            tv.setBackground(roundedBg(act, hit ? accentFill : keyBg, hit ? accent : borderMuted, 6f, 1f));
            tv.setPadding(dp(act, 1f), dp(act, tall ? 8f : 6f), dp(act, 1f), dp(act, tall ? 8f : 6f));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { fireKey(code, heldMods); }
            });
            float w = "SPACE".equals(code) ? 1.8f : ((code.length() > 3 && !tall) ? 1.25f : 1f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
            if (i < keys.length - 1) lp.rightMargin = dp(act, 3f);
            row.addView(tv, lp);
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(act, 3f);
        row.setLayoutParams(rlp);
        return row;
    }

    private TextView pillButton(Activity act, String text, boolean active, int accent, int accentFill, int idleBg, int border, int maxChars, View.OnClickListener click) {
        String shown = (maxChars > 0 && text.length() > maxChars) ? (text.substring(0, maxChars - 1) + "…") : text;
        TextView tv = new TextView(act);
        tv.setText(shown);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(active ? accent : Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        tv.setBackground(roundedBg(act, active ? accentFill : idleBg, active ? accent : border, 7f, 1f));
        tv.setPadding(dp(act, 7f), dp(act, 4f), dp(act, 7f), dp(act, 4f));
        tv.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(act, 4f);
        tv.setLayoutParams(lp);
        return tv;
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
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE && wm != null && rootView != null) {
                    DisplayMetrics dm = act.getResources().getDisplayMetrics();
                    int dx = Math.round(ev.getRawX() - down[0]);
                    int dy = Math.round(ev.getRawY() - down[1]);
                    lp.x = clamp(start[0] + dx, 0, Math.max(0, dm.widthPixels - dp(act, 80f)));
                    lp.y = clamp(start[1] + dy, dp(act, 8f), Math.max(dp(act, 8f), dm.heightPixels - dp(act, 80f)));
                    panelX = lp.x; panelY = lp.y;
                    try { wm.updateViewLayout(rootView, lp); } catch (Throwable ignored) {}
                    return true;
                }
                return false;
            }
        });
    }
}
