package com.gibox.tool;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Resource-free panel shared by the app overlay and the game window. */
final class KeyboardPanel {
    // Mirror CouiPresets without loading Compose inside the game process.
    static final class Palette {
        final int accent, surface, card, text, secondary, outline, tint, pressed;
        Palette(Context context) {
            android.content.res.Configuration cfg = context.getResources().getConfiguration();
            boolean dark = (cfg.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            accent = dark ? 0xff5c9dff : 0xff006bd6;
            surface = dark ? 0xff1e1e1e : 0xfff0f1f2;
            card = dark ? 0xff333333 : 0xffffffff;
            text = dark ? 0xffeeeeee : 0xff191919;
            secondary = dark ? 0xffbbbbbb : 0xff58595c;
            outline = dark ? 0x29ffffff : 0x18000000;
            tint = dark ? 0xff243752 : 0xffdcecff;
            pressed = dark ? 0xff36557f : 0xffc4dfff;
        }
    }
    private final Palette colors;
    interface Fire { void send(String key, int mods); }
    static final class State {
        int mode, held, y, page;
        boolean fn, settings;
        String target = "";
        int width(Context context, int screen) {
            return Math.min(dp(context, mode == 2 ? 316 : mode == 1 ? 504 : 392), Math.round(screen * .94f));
        }
        void select(String name) {
            if (!name.equals(target)) { target = name; held = 0; y = 0; page = 0; }
        }
    }
    private final Context context;
    private final State state;
    private final Runnable refresh;
    private KeyboardDiagnostics diagnostics;
    private KeyboardDiagnostics.Page page;
    private TextView settingsTitle;
    private final KeyboardSurface.Opacity opacity;
    private final Runnable reload;
    final LinearLayout root, header, strip, keys, tools, pages, settingsBox;
    private final HorizontalScrollView mods;
    private final int width;
    private final ScrollView scroll;

    static int fit(View view, int width, int screenHeight, int y, int margin) {
        int limit = Math.max(1, screenHeight - margin * 2);
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST));
        return Math.max(margin, Math.min(y, screenHeight - margin - view.getMeasuredHeight()));
    }
    static int dp(Context context, int n) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, n, context.getResources().getDisplayMetrics()));
    }
    private int dp(int n) { return dp(context, n); }
    static GradientDrawable shape(Context context, int fill, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill); bg.setCornerRadius(dp(context, radius));
        return bg;
    }
    static TextView bubble(Context c) {
        Palette colors = new Palette(c);
        TextView v = new TextView(c);
        v.setText("⌨"); v.setTextColor(colors.accent); v.setGravity(Gravity.CENTER);
        v.setContentDescription("展开虚拟键盘，拖动可移动");
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        GradientDrawable bg = shape(c, colors.card, 23);
        bg.setStroke(dp(c, 1), colors.outline); v.setBackground(bg);
        return v;
    }
    private LinearLayout group(boolean vertical) {
        LinearLayout l = new LinearLayout(context);
        l.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    private TextView label(String text, int color, float size, boolean bold) {
        TextView v = new TextView(context);
        v.setText(text); v.setTextColor(color); v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        if (bold) v.setTypeface(null, Typeface.BOLD);
        v.setIncludeFontPadding(false); v.setMaxLines(1); v.setEllipsize(TextUtils.TruncateAt.END); v.setGravity(Gravity.CENTER);
        return v;
    }
    private void press(View view, boolean active, boolean bound, int radius, Runnable click) {
        StateListDrawable states = new StateListDrawable();
        GradientDrawable base = shape(context, active || bound ? colors.tint : colors.card, radius);
        base.setStroke(dp(1), active ? colors.accent : bound ? (colors.accent & 0xffffff) | 0x70000000 : colors.outline);
        states.addState(new int[]{android.R.attr.state_pressed}, shape(context, colors.pressed, radius));
        states.addState(new int[0], base);
        view.setBackground(states); view.setOnClickListener(v -> click.run());
    }
    private TextView button(String text, boolean selected, boolean bound, Runnable click) {
        TextView v = label(text, selected || bound ? colors.accent : colors.text, 12, selected || bound);
        v.setMinimumHeight(dp(32)); v.setSelected(selected);
        press(v, selected, bound, 10, click);
        return v;
    }
    private void add(LinearLayout row, View v, float weight, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(weight == 0 ? WRAP_CONTENT : 0, WRAP_CONTENT, weight);
        lp.rightMargin = dp(gap); row.addView(v, lp);
    }
    private void line(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        lp.bottomMargin = dp(gap); parent.addView(child, lp);
    }
    KeyboardPanel(Context c, State s, int width, KeyboardSurface.Opacity opacity, Runnable refresh, Runnable reload, Runnable close) {
        context = c; colors = new Palette(c); state = s; this.width = width; this.refresh = refresh;
        this.opacity = opacity; this.reload = reload;
        root = group(true); header = group(false); strip = group(false); keys = group(true);
        GradientDrawable card = shape(c, colors.surface, 20); card.setStroke(dp(1), colors.outline);
        root.setBackground(card); root.setPadding(dp(9), dp(8), dp(9), dp(6));
        TextView handle = label("⠿", colors.secondary, 14, true);
        handle.setContentDescription("拖动键盘"); handle.setMinimumWidth(dp(30));
        handle.setMinimumHeight(dp(34)); add(header, handle, 0, 4);
        if (s.settings) {
            add(header, button("返回", false, false, () -> {
                if (page != null && diagnostics.materialPage) { page.leaveMaterial(); return; }
                if (diagnostics != null) diagnostics.cancel();
                s.settings = false; refresh.run();
            }), 1, 5);
            settingsTitle = label("设置与诊断", colors.text, 13, true);
            add(header, settingsTitle, 2, 5);
        } else {
            String[] tabs = width >= dp(360) ? new String[]{"智能键位", "PC 键盘", "小键盘"} : new String[]{"智能", "全键", "数字"};
            for (int i = 0; i < tabs.length; i++) {
                final int mode = i;
                add(header, button(tabs[i], s.mode == i, false, () -> {
                    if (s.mode != mode) { s.mode = mode; s.y = 0; refresh.run(); }
                }), 1, 5);
            }
            add(header, button("设置", false, false, () -> { s.settings = true; refresh.run(); }), .72f, 5);
        }
        TextView minimize = button("—", false, false, () -> {
            if (diagnostics != null) diagnostics.cancel();
            close.run();
        });
        minimize.setContentDescription("收起键盘"); minimize.setMinimumWidth(dp(36)); add(header, minimize, 0, 0);
        line(root, header, 6);
        settingsBox = group(true);
        mods = new HorizontalScrollView(c); mods.setHorizontalScrollBarEnabled(false); mods.addView(strip);
        tools = group(false); pages = group(false);
        final boolean settingsPage = s.settings;
        final int maxKeysHeight = dp(settingsPage ? 310 : s.mode == 0 ? 3 * 47 : 270);
        scroll = new ScrollView(c) {
            @Override protected void onMeasure(int w, int h) {
                int limit = MeasureSpec.getMode(h) == MeasureSpec.UNSPECIFIED ? maxKeysHeight
                    : Math.min(maxKeysHeight, MeasureSpec.getSize(h));
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
            @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
                super.onScrollChanged(x,y,oldX,oldY);
                if (!settingsPage) s.y = y;
            }
        };
    }
    View settings(KeyboardDiagnostics diagnostics, String pkg, java.util.concurrent.Executor worker,
                  android.os.Handler main, java.util.function.BooleanSupplier visible) {
        this.diagnostics = diagnostics;
        diagnostics.bind(pkg);
        page = diagnostics.new Page(context, pkg, worker, main, visible, refresh);
        if (!diagnostics.materialPage) opacity.addSlider(root, context);
        scroll.addView(settingsBox);
        line(root, scroll, 0);
        if (diagnostics.materialPage) {
            settingsTitle.setText("材质诊断");
            page.onMaterialPage();
            TextView part = label(diagnostics.selection(), colors.text, 12, true);
            part.setMaxLines(3);
            line(settingsBox, part, 5);
            settingRow(new String[]{"上一部件", "下一部件", "刷新"}, null, new Runnable[]{
                () -> page.choose(-1), () -> page.choose(1), () -> page.loadMaterial(false)});
            settingRow(new String[]{"原版法线", "原版光照"}, null, new Runnable[]{() -> page.apply(1), () -> page.apply(2)});
            settingRow(new String[]{"原版法线＋光照", "原版颜色"}, null, new Runnable[]{() -> page.apply(3), () -> page.apply(5)});
            settingRow(new String[]{"隐藏该段", "恢复"}, null, new Runnable[]{() -> page.apply(4), () -> page.apply(0)});
            settingRow(new String[]{"复制材质报告", "三张原版贴图"}, null, new Runnable[]{() -> page.loadMaterial(true), () -> page.apply(6)});
            settingPreview(diagnostics.message, null);
            settingPreview(diagnostics.materialStatus(), null);
            line(settingsBox, label("收起观察 · 返回恢复 · 60 秒自动过期", colors.secondary, 11, false), 4);
            return root;
        }
        add(tools, button("刷新列表", false, false, reload), 1, 5);
        line(settingsBox, tools, 5);
        add(tools, button("复制性能", false, false,
            () -> page.report("性能报告", () -> PerformanceReport.all(pkg))), 1, 0);
        settingRow(new String[]{"抓取并复制 LOD", "复制上次 LOD"},
            new boolean[]{false, !diagnostics.snapshot.isEmpty()}, new Runnable[]{page::capture, page::copyLast});
        line(settingsBox, label("近期日志 · 点按复制", colors.secondary, 11, true), 5);
        settingRow(new String[]{"渲染", "导入转换"}, null, new Runnable[]{
            () -> page.report("渲染日志", () -> PerformanceReport.logs(pkg, "render")),
            () -> page.report("导入转换日志", () -> PerformanceReport.logs(pkg, "import"))});
        settingRow(new String[]{"键盘菜单", "异常"}, null, new Runnable[]{
            () -> page.report("键盘菜单日志", () -> PerformanceReport.logs(pkg, "input")),
            () -> page.report("异常日志", () -> PerformanceReport.logs(pkg, "error"))});
        settingRow(new String[]{"材质诊断  ›"}, null, new Runnable[]{page::openMaterial});
        settingPreview(diagnostics.message, null);
        if (!diagnostics.snapshot.isEmpty()) settingPreview(diagnostics.snapshot.substring(0,
            Math.min(320, diagnostics.snapshot.length())), page::copyLast);
        return root;
    }
    void action(String name, Runnable click) {
        TextView v = button(name, false, false, click);
        v.setPadding(dp(10), 0, dp(10), 0);
        add(tools, v, 0, 5);
    }
    void settingRow(String[] labels, boolean[] active, Runnable[] clicks) {
        if (!state.settings || labels == null || labels.length == 0) return;
        LinearLayout row = group(false);
        for (int i = 0; i < labels.length; i++) {
            boolean on = active != null && i < active.length && active[i];
            Runnable cb = clicks != null && i < clicks.length ? clicks[i] : () -> {};
            TextView btn = button(labels[i], on, false, cb);
            btn.setPadding(dp(6), 0, dp(6), 0);
            add(row, btn, 1f, i + 1 < labels.length ? 5 : 0);
        }
        line(settingsBox, row, 5);
    }
    void settingPreview(String text, Runnable click) {
        if (!state.settings || text == null || text.isEmpty()) return;
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextColor(colors.secondary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setMaxLines(6);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable bg = shape(context, colors.card, 10);
        bg.setStroke(dp(1), colors.outline);
        tv.setBackground(bg);
        if (click != null) tv.setOnClickListener(v -> click.run());
        line(settingsBox, tv, 4);
    }
    void chip(String name, boolean active, Runnable click) {
        TextView v = button(shortName(name), active, false, click);
        v.setContentDescription(name); v.setMaxWidth(width - dp(28)); v.setPadding(dp(10), 0, dp(10), 0);
        if (active) {
            v.setSelected(true); v.setTypeface(null, Typeface.BOLD);
            mods.post(() -> mods.scrollTo(Math.max(0, v.getLeft() - (mods.getWidth() - v.getWidth()) / 2), 0));
        }
        add(strip, v, 0, 5);
    }
    View finish(String status, KeyBinds.KeySet set, Set<String> holds, Fire fire) {
        if (state.settings) return root;
        if (strip.getChildCount() > 0) add(tools, mods, 1, 0);
        if (tools.getChildCount() > 0) line(root, tools, 5);
        TextView message = label(set == null ? "暂无快捷键，请启用带按键的 MOD" : status, colors.secondary, 11, false);
        message.setMinimumHeight(dp(20)); message.setBackground(shape(context, colors.tint, 8)); message.setTextColor(colors.accent); message.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        message.setPadding(dp(8), 0, dp(8), 0); line(root, message, 5);
        if (set == null) return root;
        if (state.mode == 0) smart(set, holds, fire);
        else keyboard(set, fire);
        if (pages.getChildCount() > 0) {
            HorizontalScrollView bar = new HorizontalScrollView(context);
            bar.setHorizontalScrollBarEnabled(false);
            bar.addView(pages);
            line(root, bar, 5);
            View current = pages.getChildAt(state.page);
            bar.post(() -> bar.scrollTo(Math.max(0, current.getLeft() - (bar.getWidth() - current.getWidth()) / 2), 0));
        }
        scroll.addView(keys); line(root, scroll, 0);
        final int offset = state.y;
        if (offset > 0) scroll.post(() -> scroll.scrollTo(0, offset));
        return root;
    }
    static String shortName(String name) {
        String shortName = name.replaceFirst("(?i)[-_ ]GIBox[-_ ]fixed$", "");
        return shortName.isEmpty() ? name : shortName;
    }
    static int columns(int count, int widthDp) {
        return Math.min(count, widthDp >= 380 ? 5 : widthDp >= 316 ? 4 : widthDp >= 250 ? 3 : 2);
    }
    static String keyTitle(KeyBinds.KeyChord chord) {
        StringBuilder title = new StringBuilder();
        if ((chord.reqMods & KeyBinds.MOD_CTRL) != 0) title.append("Ctrl + ");
        if ((chord.reqMods & KeyBinds.MOD_ALT) != 0) title.append("Alt + ");
        if ((chord.reqMods & KeyBinds.MOD_SHIFT) != 0) title.append("Shift + ");
        return title.append(KeyBinds.KeyChord.prettyKey(chord.key)).toString();
    }
    private void smart(KeyBinds.KeySet set, Set<String> holds, Fire fire) {
        // Keep alternative and reverse bindings, with one button per physical chord.
        LinkedHashMap<String, KeyBinds.KeyChord> unique = new LinkedHashMap<>();
        java.util.Set<String> pressed = new java.util.HashSet<>();
        for (KeyBinds.Entry entry : set.entries) {
            boolean active = holds != null && holds.contains(entry.stateKey());
            for (List<KeyBinds.KeyChord> group : java.util.Arrays.asList(entry.binds, entry.backBinds)) {
                for (KeyBinds.KeyChord chord : group) {
                    if (chord.mouse || chord.key.isEmpty()) continue;
                    unique.putIfAbsent(chord.signature(), chord);
                    if (active) pressed.add(chord.signature());
                }
            }
        }
        List<KeyBinds.KeyChord> buttons = new ArrayList<>(unique.values());
        if (buttons.isEmpty()) {
            line(keys, button("暂无智能按键，打开全键盘", false, true, () -> { state.mode = 1; refresh.run(); }), 4);
            return;
        }
        int cols = columns(buttons.size(), Math.round(width * 100f / dp(100)));
        int capacity = cols * 3;
        int count = (buttons.size() + capacity - 1) / capacity;
        state.page = Math.min(state.page, count - 1);
        if (count > 1) {
            for (int i = 0; i < count; i++) {
                final int page = i;
                TextView tab = button(String.valueOf(i + 1), i == state.page, false, () -> {
                    if (page == state.page) return;
                    state.page = page;
                    state.y = 0;
                    refresh.run();
                });
                tab.setMinimumWidth(dp(36));
                tab.setContentDescription("第 " + (i + 1) + " 页，共 " + count + " 页");
                add(pages, tab, 0, 5);
            }
            add(pages, label("共 " + buttons.size() + " 键", colors.secondary, 11, false), 0, 0);
        }
        int first = state.page * capacity;
        int limit = count > 1 ? first + capacity : buttons.size();
        for (int start = first; start < limit; start += cols) {
            LinearLayout row = group(false); line(keys, row, 5);
            for (int j = 0; j < cols; j++) {
                int gap = j == cols-1 ? 0 : 5;
                if (start+j >= buttons.size()) {
                    View spacer = new View(context);
                    spacer.setMinimumHeight(dp(42));
                    add(row, spacer, 1, gap);
                    continue;
                }
                KeyBinds.KeyChord chord = buttons.get(start+j);
                String title = keyTitle(chord);
                boolean held = pressed.contains(chord.signature());
                TextView key = button(title, held, false, () -> fire.send(chord.key, chord.reqMods));
                key.setContentDescription(title);
                key.setMinimumHeight(dp(42));
                key.setTextSize(TypedValue.COMPLEX_UNIT_SP, title.length() <= 2 ? 17 : title.length() <= 9 ? 12 : 10);
                key.setTypeface(null, Typeface.BOLD);
                if (title.length() > 9) key.setMaxLines(2);
                add(row, key, 1, gap);
            }
        }
    }
    private void keyboard(KeyBinds.KeySet set, Fire fire) {
        boolean pad = state.mode == 2;
        LinearLayout modifiers = group(false); line(keys, modifiers, 4);
        int[] bits = {KeyBinds.MOD_CTRL, KeyBinds.MOD_ALT, KeyBinds.MOD_SHIFT};
        String[] names = {"Ctrl", "Alt", "Shift"};
        for (int i=0; i<bits.length; i++) {
            int bit = bits[i];
            add(modifiers, button(names[i], (state.held & bit) != 0, (set.usedModifierMask() & bit) != 0,
                () -> { state.held ^= bit; refresh.run(); }), 1, pad && i == 2 ? 0 : 4);
        }
        if (!pad) add(modifiers, button("F1–12", state.fn, false, () -> { state.fn = !state.fn; refresh.run(); }), 1, 0);
        Set<String> bound = set.boundKeysForMods(state.held);
        String[][] rows = pad ? KeyBinds.ROWS_NUMPAD : new String[][]{KeyBinds.ROW_FN, KeyBinds.ROW_NUM,
            KeyBinds.ROW_TOP, KeyBinds.ROW_MID, KeyBinds.ROW_BOT, KeyBinds.ROW_NAV};
        for (String[] codes : rows) {
            if (!state.fn && codes == KeyBinds.ROW_FN) continue;
            LinearLayout row = group(false); line(keys, row, 3);
            for (int i=0; i<codes.length; i++) {
                String code = codes[i];
                String text = pad && code.startsWith("NUM") ? code.substring(3) : KeyBinds.KeyChord.prettyKey(code);
                TextView v = button(text, false, bound.contains(code), () -> fire.send(code, state.held));
                v.setMinimumHeight(dp(pad ? 39 : 33));
                if (text.length() > 2 && !pad) v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                add(row, v, "SPACE".equals(code) ? 1.7f : 1, i == codes.length-1 ? 0 : 3);
            }
        }
    }
}
