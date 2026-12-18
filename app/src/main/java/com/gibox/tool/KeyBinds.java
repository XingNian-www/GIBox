package com.gibox.tool;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Universal PC [Key*] metadata loader, chord parser/matcher, and local executor for GIBox's
 * in-app and in-game floating PC virtual keyboard.
 *
 * Works for all converted models (standard, PerDrawPlan, 2D-menu, and legacy already-converted
 * folders via live fallback to model.json logic.keys or source INIs) with zero extra game hooks.
 */
public final class KeyBinds {
    public static final String FILE = "keys.json";
    public static final int FORMAT_VERSION = 4;
    public static final int MOD_CTRL = 1;
    public static final int MOD_ALT = 2;
    public static final int MOD_SHIFT = 4;

    public static final String[] ROW_FN = {"F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12"};
    public static final String[] ROW_NUM = {"`", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "-", "="};
    public static final String[] ROW_TOP = {"Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P", "[", "]"};
    public static final String[] ROW_MID = {"A", "S", "D", "F", "G", "H", "J", "K", "L", ";", "'"};
    public static final String[] ROW_BOT = {"Z", "X", "C", "V", "B", "N", "M", ",", ".", "/"};
    public static final String[] ROW_NAV = {"TAB", "SPACE", "LEFT", "UP", "DOWN", "RIGHT", "PGUP", "PGDN"};
    public static final String[][] ROWS_NUMPAD = {
        {"NUM7", "NUM8", "NUM9", "NUM/"},
        {"NUM4", "NUM5", "NUM6", "NUM*"},
        {"NUM1", "NUM2", "NUM3", "NUM-"},
        {"NUM0", "NUM.", "NUM+", "ENTER"},
        {"LEFT", "UP", "DOWN", "RIGHT"},
    };

    private static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }

    public static final class KeyChord {
        public final String key;
        public final int reqMods;
        public final int forbidMods;
        public final boolean mouse;
        public final String raw;

        public KeyChord(String key, int reqMods, int forbidMods, boolean mouse, String raw) {
            this.key = key;
            this.reqMods = reqMods;
            this.forbidMods = forbidMods;
            this.mouse = mouse;
            this.raw = raw == null ? "" : raw;
        }

        public boolean matches(String pressedKey, int heldMods) {
            if (mouse || key.isEmpty() || pressedKey == null) return false;
            return key.equals(pressedKey)
                && (heldMods & reqMods) == reqMods
                && (heldMods & forbidMods) == 0;
        }

        public String label() {
            StringBuilder sb = new StringBuilder();
            if ((reqMods & MOD_CTRL) != 0) sb.append("CTRL+");
            if ((reqMods & MOD_ALT) != 0) sb.append("ALT+");
            if ((reqMods & MOD_SHIFT) != 0) sb.append("SHIFT+");
            sb.append(prettyKey(key));
            return sb.toString();
        }

        public String compactKeyLabel() { return prettyKey(key); }

        public String signature() { return reqMods + ":" + key; }

        public static String prettyKey(String code) {
            if (code == null) return "";
            switch (code) {
                case "UP": return "↑";
                case "DOWN": return "↓";
                case "LEFT": return "←";
                case "RIGHT": return "→";
                case "SPACE": return "SPACE";
                case "ENTER": return "ENT";
                case "BACK": return "BS";
                case "PGUP": return "PGUP";
                case "PGDN": return "PGDN";
                case "NUM+": return "NUM+";
                case "NUM-": return "NUM-";
                case "NUM*": return "NUM*";
                case "NUM/": return "NUM/";
                case "NUM.": return "NUM.";
                default:
                    if (code.startsWith("NUM") && code.length() == 4) return "NUM " + code.charAt(3);
                    return code;
            }
        }

        public static KeyChord parse(String raw) {
            if (raw == null) return null;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return null;
            // Split '+' only when used as a chord separator (e.g. ctrl+a, alt+;), preserving literal '+' / 'num+'.
            String normalized = trimmed.replaceAll("(?<=\\S)\\+(?=\\S)", " ");
            String[] tokens = normalized.split("\\s+");
            int req = 0, forbid = 0;
            String mainKey = "";
            boolean mouse = false;
            for (String tokRaw : tokens) {
                String t = lower(tokRaw.trim());
                if (t.isEmpty()) continue;
                if (t.equals("no_modifiers")) { forbid |= MOD_CTRL | MOD_ALT | MOD_SHIFT; continue; }
                if (t.equals("no_ctrl") || t.equals("no_control") || t.equals("no_lctrl") || t.equals("no_rctrl")) { forbid |= MOD_CTRL; continue; }
                if (t.equals("no_alt") || t.equals("no_menu") || t.equals("no_lalt") || t.equals("no_ralt")) { forbid |= MOD_ALT; continue; }
                if (t.equals("no_shift") || t.equals("no_lshift") || t.equals("no_rshift")) { forbid |= MOD_SHIFT; continue; }
                if (t.equals("no_win") || t.equals("no_windows") || t.equals("no_lwin") || t.equals("no_rwin")) continue;
                if (t.equals("ctrl") || t.equals("control") || t.equals("lctrl") || t.equals("rctrl")
                    || t.equals("vk_control") || t.equals("vk_lcontrol") || t.equals("vk_rcontrol")) { req |= MOD_CTRL; continue; }
                if (t.equals("alt") || t.equals("menu") || t.equals("lalt") || t.equals("ralt")
                    || t.equals("vk_menu") || t.equals("vk_lmenu") || t.equals("vk_rmenu")) { req |= MOD_ALT; continue; }
                if (t.equals("shift") || t.equals("lshift") || t.equals("rshift")
                    || t.equals("vk_shift") || t.equals("vk_lshift") || t.equals("vk_rshift")) { req |= MOD_SHIFT; continue; }
                String canon = canonicalKey(t);
                if (!canon.isEmpty()) {
                    mainKey = canon;
                    mouse = canon.endsWith("BUTTON");
                }
            }
            if (mainKey.isEmpty()) return null;
            return new KeyChord(mainKey, req, forbid, mouse, trimmed);
        }

        public static String canonicalKey(String token) {
            if (token == null || token.isEmpty()) return "";
            String t = lower(token);
            if (t.startsWith("vk_")) t = t.substring(3);
            if (t.length() == 1) {
                char c = t.charAt(0);
                if (c >= 'a' && c <= 'z') return String.valueOf(Character.toUpperCase(c));
                if (c >= '0' && c <= '9') return String.valueOf(c);
                if ("`-=[]\\;',./".indexOf(c) >= 0) return String.valueOf(c);
                if (c == '+') return "NUM+";
                if (c == '*') return "NUM*";
            }
            if (t.matches("f([1-9]|1[0-2])")) return t.toUpperCase(Locale.ROOT);
            if (t.matches("(?:numpad|num|kp_?)[0-9]")) return "NUM" + t.charAt(t.length() - 1);
            switch (t) {
                case "up": case "arrow_up": return "UP";
                case "down": case "arrow_down": return "DOWN";
                case "left": case "arrow_left": return "LEFT";
                case "right": case "arrow_right": return "RIGHT";
                case "home": return "HOME";
                case "end": return "END";
                case "prior": case "pageup": case "pgup": case "page_up": return "PGUP";
                case "next": case "pagedown": case "pgdn": case "page_down": return "PGDN";
                case "insert": case "ins": return "INS";
                case "delete": case "del": return "DEL";
                case "tab": return "TAB";
                case "space": case "spacebar": return "SPACE";
                case "return": case "enter": return "ENTER";
                case "back": case "backspace": return "BACK";
                case "escape": case "esc": return "ESC";
                case "capital": case "capslock": case "caps_lock": case "caps": return "CAPSLOCK";
                case "add": case "numpadadd": case "kp_add": return "NUM+";
                case "subtract": case "numpadsubtract": case "kp_subtract": return "NUM-";
                case "multiply": case "numpadmultiply": case "kp_multiply": return "NUM*";
                case "divide": case "numpaddivide": case "kp_divide": return "NUM/";
                case "decimal": case "numpaddecimal": case "kp_decimal": return "NUM.";
                case "oem_3": case "grave": case "tilde": return "`";
                case "oem_minus": case "minus": return "-";
                case "oem_plus": case "plus": case "equals": return "=";
                case "oem_4": case "lbracket": return "[";
                case "oem_6": case "rbracket": return "]";
                case "oem_5": case "backslash": return "\\";
                case "oem_1": case "semicolon": return ";";
                case "oem_7": case "apostrophe": case "quote": return "'";
                case "oem_comma": case "comma": return ",";
                case "oem_period": case "period": return ".";
                case "oem_2": case "slash": return "/";
                case "lbutton": case "mouse1": return "LBUTTON";
                case "rbutton": case "mouse2": return "RBUTTON";
                case "mbutton": case "mouse3": return "MBUTTON";
                case "xbutton1": case "mouse4": return "XBUTTON1";
                case "xbutton2": case "mouse5": return "XBUTTON2";
                // Common Windows VK names and spellings seen in PC [Key] sections.
                case "apps": case "application": return "APPS";
                case "sleep": return "SLEEP";
                case "oem_8": case "oem8": return "OEM_8";
                case "snapshot": case "printscreen": case "print_screen": case "prtsc": case "sysrq": return "SNAPSHOT";
                case "scroll": case "scrolllock": case "scroll_lock": return "SCROLL";
                case "pause": case "pause_break": return "PAUSE";
                case "numlock": case "num_lock": return "NUMLOCK";
                case "volume_mute": case "volumemute": case "mute": return "VOLUME_MUTE";
                case "volume_down": case "volumedown": return "VOLUME_DOWN";
                case "volume_up": case "volumeup": return "VOLUME_UP";
                case "media_next_track": case "medianexttrack": case "nexttrack": return "MEDIA_NEXT_TRACK";
                case "media_prev_track": case "mediaprevtrack": case "prevtrack": return "MEDIA_PREV_TRACK";
                case "media_stop": case "mediastop": return "MEDIA_STOP";
                case "media_play_pause": case "mediaplaypause": case "playpause": return "MEDIA_PLAY_PAUSE";
                default:
                    if (t.matches("[a-z0-9_]{1,16}")) return t.toUpperCase(Locale.ROOT);
                    return "";
            }
        }
    }

    public static final class Preset {
        public final Map<String, Integer> values = new LinkedHashMap<>();
        public boolean special;
    }

    public static final class Entry {
        public int file = -1;
        public String section = "";
        public String type = "activate";
        public String condition = "";
        public boolean smart = true, wrap = true;
        public String stateKey() { return file + ":" + lower(section); }
        public boolean hasLogicKey;
        public final List<KeyChord> binds = new ArrayList<>();
        public final List<KeyChord> backBinds = new ArrayList<>();
        public final List<Preset> presets = new ArrayList<>();

        public boolean hasBack() { return !backBinds.isEmpty(); }

        public boolean hasKeyboardChord() {
            for (KeyChord c : binds) if (!c.mouse) return true;
            for (KeyChord c : backBinds) if (!c.mouse) return true;
            return false;
        }

        public String displayName() {
            String s = section;
            if (lower(s).startsWith("key")) s = s.substring(3);
            s = s.replaceFirst("^[_\\s.-]+", "").trim();
            if (!s.isEmpty() && !s.matches("\\d+")) return s;
            Set<String> vars = new LinkedHashSet<>();
            for (Preset p : presets) vars.addAll(p.values.keySet());
            if (!vars.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                int count = 0;
                for (String v : vars) {
                    if (count++ > 0) sb.append("/");
                    sb.append(v.startsWith("$") ? v.substring(1) : v);
                    if (count >= 2) break;
                }
                return sb.toString();
            }
            return section;
        }
    }

    public static final class Bundle {
        public final String name;
        public final List<String> members;
        public final List<List<Integer>> presets;

        public Bundle(String name, List<String> members, List<List<Integer>> presets) {
            this.name = name;
            this.members = members;
            this.presets = presets;
        }
    }

    public static final class Match {
        public final Entry entry;
        public final boolean back;
        public final KeyChord chord;

        public Match(Entry entry, boolean back, KeyChord chord) {
            this.entry = entry;
            this.back = back;
            this.chord = chord;
        }
    }

    public static final class SmartButton {
        public final KeyChord chord;
        public final Entry primary;
        public final boolean back;
        public final String label;
        public final int count;

        public SmartButton(KeyChord chord, Entry primary, boolean back, String label, int count) {
            this.chord = chord;
            this.primary = primary;
            this.back = back;
            this.label = label;
            this.count = count;
        }
    }

    public static final class KeySet {
        public int version = FORMAT_VERSION;
        public final List<Entry> entries = new ArrayList<>();
        public final Map<String, Bundle> bundles = new LinkedHashMap<>();
        public final Map<String, Integer> defaults = new LinkedHashMap<>();

        public boolean isEmpty() { return entries.isEmpty(); }

        public boolean hasKeyboardKeys() {
            for (Entry e : entries) if (e.hasKeyboardChord()) return true;
            return false;
        }

        public List<Match> match(String pressedKey, int heldMods) {
            List<Match> out = new ArrayList<>();
            for (Entry e : entries) {
                KeyChord best = null;
                boolean bestBack = false;
                int bestSpec = -1;
                for (KeyChord c : e.binds) {
                    if (c.matches(pressedKey, heldMods)) {
                        int spec = Integer.bitCount(c.reqMods);
                        if (spec > bestSpec) { best = c; bestBack = false; bestSpec = spec; }
                    }
                }
                for (KeyChord c : e.backBinds) {
                    if (c.matches(pressedKey, heldMods)) {
                        int spec = Integer.bitCount(c.reqMods);
                        if (spec > bestSpec) { best = c; bestBack = true; bestSpec = spec; }
                    }
                }
                if (best != null) out.add(new Match(e, bestBack, best));
            }
            return out;
        }

        public Set<String> boundKeysForMods(int heldMods) {
            Set<String> out = new LinkedHashSet<>();
            for (Entry e : entries) {
                for (KeyChord c : e.binds) if (!c.mouse && (heldMods & c.reqMods) == c.reqMods && (heldMods & c.forbidMods) == 0 && c.reqMods == heldMods) out.add(c.key);
                for (KeyChord c : e.backBinds) if (!c.mouse && (heldMods & c.reqMods) == c.reqMods && (heldMods & c.forbidMods) == 0 && c.reqMods == heldMods) out.add(c.key);
            }
            // Also include unrestricted keys (no_modifiers not blocking heldMods) when heldMods == 0.
            if (heldMods == 0) {
                for (Entry e : entries) {
                    for (KeyChord c : e.binds) if (!c.mouse && c.reqMods == 0) out.add(c.key);
                    for (KeyChord c : e.backBinds) if (!c.mouse && c.reqMods == 0) out.add(c.key);
                }
            }
            return out;
        }

        public int usedModifierMask() {
            int mask = 0;
            for (Entry e : entries) {
                for (KeyChord c : e.binds) if (!c.mouse) mask |= c.reqMods;
                for (KeyChord c : e.backBinds) if (!c.mouse) mask |= c.reqMods;
            }
            return mask;
        }

        public List<SmartButton> smartButtons() {
            Map<String, List<Match>> grouped = new LinkedHashMap<>();
            for (Entry e : entries) {
                for (KeyChord c : e.binds) {
                    if (c.mouse) continue;
                    grouped.computeIfAbsent(c.signature(), k -> new ArrayList<>()).add(new Match(e, false, c));
                    break; // One primary chord per entry to avoid cluttered duplicates
                }
                for (KeyChord c : e.backBinds) {
                    if (c.mouse) continue;
                    grouped.computeIfAbsent(c.signature(), k -> new ArrayList<>()).add(new Match(e, true, c));
                    break;
                }
            }
            List<SmartButton> out = new ArrayList<>(grouped.size());
            for (List<Match> ms : grouped.values()) {
                Match first = ms.get(0);
                String name = first.entry.displayName();
                if (first.back) name = name + " (退)";
                if (ms.size() > 1) name = name + " +" + (ms.size() - 1);
                out.add(new SmartButton(first.chord, first.entry, first.back, name, ms.size()));
            }
            return out;
        }
    }

    public static final class LogicAction {
        public final int file;
        public final String section;
        public final boolean back;
        public final int select;
        public final String hold;

        public LogicAction(int file, String section, boolean back, int select, String hold) {
            this.file = file;
            this.section = section;
            this.back = back;
            this.select = select;
            this.hold = hold;
        }
    }

    public static final class TriggerResult {
        public final Map<String, Integer> modelUpdates = new LinkedHashMap<>();
        public final Map<String, Integer> rawState = new LinkedHashMap<>();
        public final List<LogicAction> logicActions = new ArrayList<>();
        public final List<String> matchedSections = new ArrayList<>();
        public String summary = "";

        public boolean handled() { return !matchedSections.isEmpty(); }
    }

    // ---------------------------------------------------------------- Extraction & JSON I/O

    public static KeySet extractFromTexts(List<String> texts, Map<String, Bundle> bundles, Map<String, Integer> defaults) {
        KeySet out = new KeySet();
        if (bundles != null) out.bundles.putAll(bundles);
        if (defaults != null) out.defaults.putAll(defaults);
        Set<String> seen = new HashSet<>();
        for (int fileIdx = 0; fileIdx < texts.size(); fileIdx++) {
            String text = texts.get(fileIdx);
            if (text == null) continue;
            for (MigotoIni.Section block : MigotoIni.fileKeys(text,fileIdx,seen)) {
                if (MigotoIni.lower(block.local).equals("constants")) {
                    for (MigotoIni.Line line : block.lines) {
                        String decl = line.raw.replaceFirst("(?i)^(?:global|local|persist)\\s+", "").replaceFirst("(?i)^(?:global|local|persist)\\s+", "").trim();
                        int eq = decl.indexOf('=');
                        if (eq > 0) {
                            String vk = lower(decl.substring(0, eq).trim());
                            String vv = decl.substring(eq + 1).trim();
                            if (vk.startsWith("$") && !out.defaults.containsKey(vk)) {
                                Integer iv = parseIntSafe(vv);
                                if (iv != null) out.defaults.put(vk, iv);
                            }
                        } else if (decl.startsWith("$")) {
                            out.defaults.putIfAbsent(lower(decl), 0);
                        }
                    }
                    continue;
                }
                Map<String,String> first=new LinkedHashMap<>();
                List<String> binds=new ArrayList<>(), backBinds=new ArrayList<>();
                for (MigotoIni.Line line : block.lines) {
                    String k = lower(line.key), v = line.val;
                    if (k.equals("key")) {
                        if (!v.isEmpty() && v.length() <= 64 && binds.size() < 8) binds.add(v);
                    } else if (k.equals("back")) {
                        if (!v.isEmpty() && v.length() <= 64 && backBinds.size() < 8) backBinds.add(v);
                    } else first.putIfAbsent(k, k.equals("type") ? lower(v) : v);
                }
                if (out.entries.size()<256 && (!binds.isEmpty() || !backBinds.isEmpty())) {
                    Entry e=buildEntry(fileIdx,block.local,first,binds,backBinds);
                    if (!e.binds.isEmpty() || !e.backBinds.isEmpty()) out.entries.add(e);
                }
            }
        }
        return out;
    }

    // Override.cpp: next() leaves cur untouched at EOF. A trailing comma is
    // not an extra step; an interior blank explicitly clears this column.
    static List<String> column(String text, boolean cycle) {
        if (!cycle) return Collections.singletonList(text);
        if (text.isEmpty()) return Collections.emptyList();
        List<String> cells = Arrays.asList(text.split(",", -1));
        return text.endsWith(",") ? cells.subList(0, cells.size()-1) : cells;
    }
    static String cell(List<String> cells, int i) {
        return cells.isEmpty() ? "" : cells.get(Math.min(i,cells.size()-1)).trim();
    }
    static int presetCount(Map<String,String> first, boolean cycle) {
        if (!cycle) return 1;
        int n = 0;
        for (Map.Entry<String,String> item : first.entrySet()) {
            String k = item.getKey();
            if (k.startsWith("$") || k.matches("[xyzw][0-9]*|condition|run|(?:release_)?transition(?:_type)?"))
                n = Math.max(n, column(item.getValue(),true).size());
        }
        return Math.min(n,64);
    }
    private static boolean flag(Map<String,String> first, String key) {
        return !lower(first.getOrDefault(key,"true")).matches("0|false|off|no");
    }

    private static Entry buildEntry(int fileIdx, String section, Map<String, String> first, List<String> rawBinds, List<String> rawBacks) {
        Entry e = new Entry();
        e.file = fileIdx;
        e.section = section;
        String t = first.getOrDefault("type", "activate");
        if (!t.equals("cycle") && !t.equals("toggle") && !t.equals("hold")) t = "activate";
        e.type = t;
        e.smart = flag(first,"smart"); e.wrap = flag(first,"wrap");
        e.condition = first.getOrDefault("condition", "").trim();
        for (String rb : rawBinds) { KeyChord c = KeyChord.parse(rb); if (c != null) e.binds.add(c); }
        for (String rb : rawBacks) { KeyChord c = KeyChord.parse(rb); if (c != null) e.backBinds.add(c); }
        boolean cycle = t.equals("cycle");
        Map<String, List<String>> vars = new LinkedHashMap<>();
        for (Map.Entry<String, String> kv : first.entrySet()) {
            if (kv.getKey().startsWith("$") && kv.getKey().length() > 1 && kv.getKey().length() <= 64) {
                vars.put(kv.getKey(), column(kv.getValue(),cycle));
            }
        }
        int n = presetCount(first,cycle);
        String runLine = first.getOrDefault("run", "").trim();
        for (int i = 0; i < Math.min(n, 64); i++) {
            Preset p = new Preset();
            if (!runLine.isEmpty() || !e.condition.isEmpty()) p.special = true;
            for (Map.Entry<String, List<String>> kv : vars.entrySet()) {
                if (p.values.size() >= 16) break;
                String cell = cell(kv.getValue(),i);
                if (cell.isEmpty()) continue;
                Integer iv = parseIntSafe(cell);
                if (iv != null) p.values.put(kv.getKey(), iv);
                else if (!cycle) p.special = true;
            }
            e.presets.add(p);
        }
        return e;
    }

    private static Integer parseIntSafe(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 32) return null;
        if (t.matches("-?\\d+")) {
            try { long v = Long.parseLong(t); return Math.abs(v) <= 1000000 ? (int) v : null; } catch (NumberFormatException ignored) { return null; }
        }
        if (t.matches("-?\\d+\\.\\d+")) {
            try { double d = Double.parseDouble(t); if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) <= 1000000) return (int) d; } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    public static void writeJson(File file, KeySet set) throws Exception {
        List<Object> keys = new ArrayList<>(set.entries.size());
        for (Entry e : set.entries) {
            List<Object> binds = new ArrayList<>(e.binds.size());
            for (KeyChord c : e.binds) binds.add(c.raw);
            List<Object> backs = new ArrayList<>(e.backBinds.size());
            for (KeyChord c : e.backBinds) backs.add(c.raw);
            List<Object> presets = new ArrayList<>(e.presets.size());
            for (Preset p : e.presets) {
                Map<String, Object> vals = new LinkedHashMap<>();
                for (Map.Entry<String, Integer> ve : p.values.entrySet()) vals.put(ve.getKey(), ve.getValue());
                presets.add(Json.of("values", vals, "special", p.special));
            }
            Map<String, Object> item = Json.of("file", e.file, "section", e.section, "type", e.type, "bind", binds, "presets", presets);
            if (!e.smart) item.put("smart",false);
            if (!e.wrap) item.put("wrap",false);
            if (!backs.isEmpty()) item.put("backBind", backs);
            if (!e.condition.isEmpty()) item.put("condition", e.condition);
            keys.add(item);
        }
        Map<String, Object> doc = Json.of("format", "gibox-keys", "version", FORMAT_VERSION, "keys", keys);
        if (!set.defaults.isEmpty()) {
            Map<String, Object> defs = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> de : set.defaults.entrySet()) defs.put(de.getKey(), de.getValue());
            doc.put("defaults", defs);
        }
        if (!set.bundles.isEmpty()) {
            Map<String, Object> bm = new LinkedHashMap<>();
            for (Bundle b : set.bundles.values()) {
                List<Object> ps = new ArrayList<>(b.presets.size());
                for (List<Integer> row : b.presets) ps.add(new ArrayList<Object>(row));
                bm.put(b.name, Json.of("members", new ArrayList<Object>(b.members), "presets", ps));
            }
            doc.put("bundles", bm);
        }
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp." + System.nanoTime());
        byte[] bytes = Json.write(doc).getBytes(StandardCharsets.UTF_8);
        Files.write(tmp.toPath(), bytes);
        try {
            Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static KeySet readJson(File file) throws Exception {
        Map<String, Object> doc = Json.obj(Json.read(file, 4L << 20), FILE);
        Json.check("gibox-keys".equals(doc.get("format")), "不是 GIBox 按键表");
        KeySet out = new KeySet();
        out.version = doc.get("version") instanceof Number ? ((Number) doc.get("version")).intValue() : 1;
        if (doc.get("defaults") instanceof Map) {
            for (Map.Entry<String, Object> de : Json.obj(doc.get("defaults"), "defaults").entrySet()) {
                if (de.getValue() instanceof Number) out.defaults.put(de.getKey(), ((Number) de.getValue()).intValue());
            }
        }
        if (doc.get("bundles") instanceof Map) {
            for (Map.Entry<String, Object> be : Json.obj(doc.get("bundles"), "bundles").entrySet()) {
                Map<String, Object> bo = Json.obj(be.getValue(), "bundle");
                List<String> members = new ArrayList<>();
                for (Object m : Json.arr(bo.get("members"), "members", 1, 64)) members.add(String.valueOf(m));
                List<List<Integer>> presets = new ArrayList<>();
                for (Object po : Json.arr(bo.get("presets"), "presets", 1, 64)) {
                    List<Integer> row = new ArrayList<>();
                    for (Object v : Json.arr(po, "preset", members.size(), members.size())) row.add(((Number) v).intValue());
                    presets.add(row);
                }
                out.bundles.put(be.getKey(), new Bundle(be.getKey(), members, presets));
            }
        }
        for (Object ko : Json.arr(doc.get("keys"), "keys", 0, 256)) {
            Map<String, Object> km = Json.obj(ko, "key");
            Entry e = new Entry();
            e.file = km.get("file") instanceof Number ? ((Number) km.get("file")).intValue() : -1;
            e.section = Json.str(km.get("section"), "section", 256);
            e.smart = !Boolean.FALSE.equals(km.get("smart"));
            e.wrap = !Boolean.FALSE.equals(km.get("wrap"));
            e.type = Json.str(km.get("type"), "type", 16);
            if (km.get("condition") instanceof String) e.condition = ((String) km.get("condition")).trim();
            if (km.get("bind") instanceof List) {
                for (Object bo : (List<?>) km.get("bind")) { KeyChord c = KeyChord.parse(String.valueOf(bo)); if (c != null) e.binds.add(c); }
            }
            if (km.get("backBind") instanceof List) {
                for (Object bo : (List<?>) km.get("backBind")) { KeyChord c = KeyChord.parse(String.valueOf(bo)); if (c != null) e.backBinds.add(c); }
            }
            if (km.get("presets") instanceof List) {
                for (Object po : (List<?>) km.get("presets")) {
                    Map<String, Object> pm = Json.obj(po, "preset");
                    Preset p = new Preset();
                    p.special = Boolean.TRUE.equals(pm.get("special"));
                    if (pm.get("values") instanceof Map) {
                        for (Map.Entry<String, Object> ve : Json.obj(pm.get("values"), "values").entrySet()) {
                            Integer iv = ve.getValue() instanceof Number ? ((Number) ve.getValue()).intValue() : parseIntSafe(String.valueOf(ve.getValue()));
                            if (iv != null) p.values.put(ve.getKey(), iv);
                        }
                    }
                    e.presets.add(p);
                }
            }
            if (!e.binds.isEmpty() || !e.backBinds.isEmpty()) out.entries.add(e);
        }
        return out;
    }

    /**
     * Load a model's PC key bindings from:
     * 1) modelDir/keys.json (published by the app for game-side readers),
     * 2) sourceDir INIs on cache miss or upgrade,
     * 3) modelDir/model.json logic.keys (final fallback when source folder was deleted).
     * Tag logic.keys so an active runtime can own those sections instead of pre-writing their variables.
     */
    public static KeySet load(File modelDir, File sourceDir) {
        KeySet out = null;
        if (modelDir != null) {
            File kf = new File(modelDir, FILE);
            if (kf.isFile()) {
                try { out = readJson(kf); } catch (Exception ignored) {}
            }
        }
        ModelManifest manifest = null;
        if (modelDir != null) {
            try { manifest = ModelManifest.read(modelDir); } catch (Exception ignored) {}
        }
        // A current cache is authoritative even when it holds no entries (a keyless MOD); re-parsing the
        // source INIs on every load would repeat up to 8 MiB of INI work for no new keys.
        if ((out == null || out.version < FORMAT_VERSION) && sourceDir != null && sourceDir.isDirectory()) {
            try {
                List<File> inis = ModConfig.allInis(sourceDir);
                List<String> texts = new ArrayList<>();
                long total = 0;
                for (File f : inis) {
                    if (f.length() > 4L * 1024 * 1024) continue;
                    String s = ModConfig.source(f);
                    total += s.length();
                    if (total > 8L * 1024 * 1024) break;
                    texts.add(s);
                }
                if (!texts.isEmpty()) {
                    Map<String, Bundle> prevBundles = out != null ? out.bundles : null;
                    Map<String, Integer> prevDefaults = out != null ? out.defaults : null;
                    KeySet fresh = extractFromTexts(texts, prevBundles, prevDefaults);
                    out = fresh;
                    // Cache empty results too, so a library refresh need not parse a keyless MOD again.
                    if (modelDir != null && modelDir.isDirectory()) {
                        try { writeJson(new File(modelDir, FILE), fresh); } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }
        if ((out == null || out.isEmpty()) && manifest != null && !manifest.keys.isEmpty()) {
            out = fromManifest(manifest);
        }
        if (out == null) out = new KeySet();
        if (manifest != null && !manifest.keys.isEmpty()) linkRuntimeKeys(out, manifest);
        return out;
    }

    // Source traversal and compiled include order can differ. Repair old caches on read.
    static void linkRuntimeKeys(KeySet out, ModelManifest manifest) {
        Map<String, ModelManifest.Key> exact = new HashMap<>(), unique = new HashMap<>();
        Set<String> repeated = new HashSet<>(), seen = new HashSet<>();
        for (ModelManifest.Key mk : manifest.keys) {
            String section = lower(mk.section);
            exact.put(mk.file + ":" + section, mk);
            if (unique.put(section, mk) != null) repeated.add(section);
        }
        for (Entry e : out.entries) if (!seen.add(lower(e.section))) repeated.add(lower(e.section));
        for (Entry e : out.entries) {
            ModelManifest.Key mk = exact.get(e.stateKey());
            String section = lower(e.section);
            if (mk == null && !repeated.contains(section)) {
                ModelManifest.Key candidate = unique.get(section);
                if (candidate != null && e.type.equals(candidate.type)) {
                    for (String raw : candidate.binds) {
                        KeyChord chord = KeyChord.parse(raw);
                        if (chord != null && e.binds.stream().anyMatch(c -> c.key.equals(chord.key)
                                && c.reqMods == chord.reqMods && c.forbidMods == chord.forbidMods)) {
                            mk = candidate;
                            break;
                        }
                    }
                }
            }
            if (mk != null) { e.file = mk.file; e.section = mk.section; e.hasLogicKey = true; }
        }
    }

    private static KeySet fromManifest(ModelManifest m) {
        KeySet out = new KeySet();
        out.defaults.putAll(m.defaults);
        for (ModelManifest.Key mk : m.keys) {
            Entry e = new Entry();
            e.file = mk.file;
            e.section = mk.section;
            e.type = mk.type;
            e.hasLogicKey = true;
            for (String b : mk.binds) { KeyChord c = KeyChord.parse(b); if (c != null) e.binds.add(c); }
            for (ModelManifest.Preset mp : mk.presets) {
                Preset p = new Preset();
                p.special = mp.special;
                for (Map.Entry<String, String> ve : mp.values.entrySet()) {
                    Integer iv = parseIntSafe(ve.getValue());
                    if (iv != null) p.values.put(ve.getKey(), iv);
                }
                e.presets.add(p);
            }
            if (!e.binds.isEmpty()) out.entries.add(e);
        }
        return out;
    }

    // ---------------------------------------------------------------- Execution & Condition Eval

    /** Current 0-based preset index for a cycle entry, or -1 if none matches. */
    public static int currentCycleIndex(Entry e, Map<String, Integer> rawState, Map<String, Integer> defaults, Integer remembered) {
        if (e.presets.isEmpty()) return -1;
        if (!e.smart) return remembered != null && remembered >= 0 && remembered < e.presets.size() ? remembered : -1;
        List<Integer> hits = new ArrayList<>();
        for (int i = 0; i < e.presets.size(); i++) {
            Preset p = e.presets.get(i);
            boolean all = true;
            for (Map.Entry<String, Integer> ve : p.values.entrySet()) {
                int cur = rawState.containsKey(ve.getKey()) ? rawState.get(ve.getKey()) : defaults.getOrDefault(ve.getKey(), 0);
                if (cur != ve.getValue()) { all = false; break; }
            }
            if (all) hits.add(i);
        }
        if (hits.size() == 1) return hits.get(0);
        if (remembered != null && remembered >= 0 && remembered < e.presets.size()) {
            if (hits.isEmpty() || hits.contains(remembered)) return remembered;
        }
        return hits.isEmpty() ? -1 : hits.get(0);
    }

    public static Map<String, Integer> buildRawState(KeySet set, Map<String, Integer> modelVars, Map<String, Integer> sessionRaw) {
        Map<String, Integer> raw = new LinkedHashMap<>(set.defaults);
        if (sessionRaw != null) raw.putAll(sessionRaw);
        if (modelVars != null) {
            for (Map.Entry<String, Integer> e : modelVars.entrySet()) {
                Bundle b = set.bundles.get(e.getKey());
                if (b != null) {
                    int idx = e.getValue();
                    if (idx >= 0 && idx < b.presets.size()) {
                        List<Integer> row = b.presets.get(idx);
                        for (int i = 0; i < b.members.size() && i < row.size(); i++) raw.put(b.members.get(i), row.get(i));
                    }
                } else {
                    raw.put(e.getKey(), e.getValue());
                }
            }
        }
        return raw;
    }

    public static TriggerResult trigger(
            KeySet set,
            String pressedKey,
            int heldMods,
            Map<String, Integer> currentModelVars,
            Map<String, Integer> sessionRaw,
            Map<String, List<Integer>> modelVarChoices,
            Map<String, Integer> modelDefaults,
            Map<String, Integer> cycleIndices,
            Set<String> activeHolds) {
        return trigger(set, pressedKey, heldMods, currentModelVars, sessionRaw, modelVarChoices, modelDefaults, cycleIndices, activeHolds, true);
    }

    public static TriggerResult trigger(KeySet set, String pressedKey, int heldMods,
            Map<String, Integer> currentModelVars, Map<String, Integer> sessionRaw,
            Map<String, List<Integer>> modelVarChoices, Map<String, Integer> modelDefaults,
            Map<String, Integer> cycleIndices, Set<String> activeHolds, boolean runtimeEnabled) {
        List<Match> matches = set.match(pressedKey, heldMods);
        String chordLabel = new KeyChord(pressedKey, heldMods, 0, false, "").label();
        return executeMatches(set, matches, chordLabel, currentModelVars, sessionRaw, modelVarChoices, runtimeEnabled, cycleIndices, activeHolds);
    }

    public static TriggerResult triggerEntry(
            KeySet set,
            Entry entry,
            boolean back,
            Map<String, Integer> currentModelVars,
            Map<String, Integer> sessionRaw,
            Map<String, List<Integer>> modelVarChoices,
            Map<String, Integer> modelDefaults,
            Map<String, Integer> cycleIndices,
            Set<String> activeHolds) {
        KeyChord c = back
            ? (entry.backBinds.isEmpty() ? new KeyChord("", 0, 0, false, "") : entry.backBinds.get(0))
            : (entry.binds.isEmpty() ? new KeyChord("", 0, 0, false, "") : entry.binds.get(0));
        String label = c.key.isEmpty() ? entry.displayName() : c.label();
        return executeMatches(set, Collections.singletonList(new Match(entry, back, c)), label,
            currentModelVars, sessionRaw, modelVarChoices, true, cycleIndices, activeHolds);
    }

    private static TriggerResult executeMatches(
            KeySet set,
            List<Match> matches,
            String chordLabel,
            Map<String, Integer> currentModelVars,
            Map<String, Integer> sessionRaw,
            Map<String, List<Integer>> modelVarChoices,
            boolean runtimeEnabled,
            Map<String, Integer> cycleIndices,
            Set<String> activeHolds) {
        TriggerResult res = new TriggerResult();
        Map<String, Integer> raw = buildRawState(set, currentModelVars, sessionRaw);
        Map<String, Integer> evalEnv = new HashMap<>(raw);
        // On PC, $active / $is_active is 1 while the character is on-field; treat it as 1 when user actively presses keys.
        evalEnv.put("$active", 1);
        for (String k : set.defaults.keySet()) if (k.endsWith("active") && !evalEnv.containsKey(k)) evalEnv.put(k, 1);

        Map<String, Integer> changedRaw = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        Set<String> dispatched = new HashSet<>();
        for (Match m : matches) {
            Entry e = m.entry;
            String secKey = e.stateKey();
            boolean cycle = "cycle".equals(e.type);
            if (m.back && !cycle) continue;
            if (!dispatched.add(secKey)) continue;
            // The core applies variable overrides before processing keys. Pre-writing a
            // preset would step back twice or replace a hold's original value.
            if (runtimeEnabled && e.hasLogicKey) {
                String hold = null;
                if ("hold".equals(e.type)) {
                    boolean down = activeHolds == null || !activeHolds.remove(secKey);
                    if (down && activeHolds != null) activeHolds.add(secKey);
                    hold = down ? "down" : "up";
                }
                res.matchedSections.add(e.section);
                // appShortcut expands the first chord to every matching section in this INI library.
                // Explicit hold edges are section-local and must never be folded into a press.
                List<KeyChord> shortcuts = m.back ? e.backBinds : e.binds;
                if (hold == null && !shortcuts.isEmpty()) {
                    KeyChord first = shortcuts.get(0);
                    String id = "chord:" + e.file + ":" + first.key + ":" + first.reqMods + ":" + first.forbidMods;
                    if (!dispatched.add(id)) continue;
                }
                res.logicActions.add(new LogicAction(e.file, e.section, m.back, -1, hold));
                notes.add(e.displayName() + (hold == null ? "" : ("down".equals(hold) ? " 按住" : " 松开")));
                continue;
            }
            boolean release = "hold".equals(e.type) && activeHolds != null && activeHolds.contains(secKey);
            if (!cycle && !release && !e.condition.isEmpty() && !evalCondition(e.condition, evalEnv)) continue;
            if (cycle) {
                int n = e.presets.size();
                if (n == 0) continue;
                int cur = currentCycleIndex(e,raw,set.defaults,cycleIndices == null ? null : cycleIndices.get(secKey));
                int next = cur < 0 ? (m.back ? n-1 : 0) : cur + (m.back ? -1 : 1);
                if (next < 0 || next >= n) {
                    if (!e.wrap) {
                        // Even a boundary press commits UpdateCurrent's smart resync.
                        if (cycleIndices != null) cycleIndices.put(secKey,cur);
                        continue;
                    }
                    next = (next+n)%n;
                }
                if (cycleIndices != null) cycleIndices.put(secKey,next);
                // XXMI moves the cursor before testing the target preset.
                String condition = cell(column(e.condition,true),next);
                if (!condition.isEmpty() && !evalCondition(condition,evalEnv)) continue;
                res.matchedSections.add(e.section);
                Preset p = e.presets.get(next);
                for (Map.Entry<String, Integer> ve : p.values.entrySet()) {
                    raw.put(ve.getKey(), ve.getValue());
                    changedRaw.put(ve.getKey(), ve.getValue());
                }
                notes.add(e.displayName() + " " + (next + 1) + "/" + e.presets.size());
            } else if ("toggle".equals(e.type) || "hold".equals(e.type)) {
                res.matchedSections.add(e.section);
                boolean hold = "hold".equals(e.type);
                boolean on = activeHolds == null || !activeHolds.remove(secKey);
                if (on && activeHolds != null) activeHolds.add(secKey);
                if (!e.presets.isEmpty()) {
                    for (Map.Entry<String,Integer> ve : e.presets.get(0).values.entrySet()) {
                        String name = ve.getKey();
                        int value = raw.getOrDefault(name,set.defaults.getOrDefault(name,0));
                        if (cycleIndices != null) {
                            // Per-session scratch, never exported as model variables.
                            String saved = "saved:" + secKey.length() + ":" + secKey + name;
                            String count = "count:" + name, original = "original:" + name;
                            int holders = cycleIndices.getOrDefault(count,0);
                            if (on) {
                                cycleIndices.put(saved,value);
                                if (holders == 0) cycleIndices.put(original,value);
                                cycleIndices.put(count,holders+1);
                            } else {
                                value = cycleIndices.getOrDefault(holders <= 1 ? original : saved,value);
                                cycleIndices.remove(saved);
                                if (holders <= 1) { cycleIndices.remove(original); cycleIndices.remove(count); }
                                else cycleIndices.put(count,holders-1);
                            }
                        } else if (!on) value = set.defaults.getOrDefault(name,0);
                        int next = on ? ve.getValue() : value;
                        raw.put(name,next); changedRaw.put(name,next);
                    }
                }
                notes.add(e.displayName() + (hold ? (on ? " 按住" : " 松开") : (on ? " 开" : " 关")));
            } else {
                res.matchedSections.add(e.section);
                // activate
                if (!e.presets.isEmpty()) {
                    for (Map.Entry<String, Integer> ve : e.presets.get(0).values.entrySet()) {
                        raw.put(ve.getKey(), ve.getValue());
                        changedRaw.put(ve.getKey(), ve.getValue());
                    }
                }
                notes.add(e.displayName());
            }
        }
        res.rawState.putAll(raw);
        // Project updated raw variables back to model.json variants (supporting both direct vars and collapsed bundles).
        if (modelVarChoices != null && !modelVarChoices.isEmpty()) {
            for (Map.Entry<String, Integer> ve : changedRaw.entrySet()) {
                List<Integer> allowed = modelVarChoices.get(ve.getKey());
                if (allowed != null && allowed.contains(ve.getValue())) res.modelUpdates.put(ve.getKey(), ve.getValue());
            }
            for (Bundle b : set.bundles.values()) {
                if (!modelVarChoices.containsKey(b.name)) continue;
                boolean touches = false;
                for (String mem : b.members) if (changedRaw.containsKey(mem)) { touches = true; break; }
                if (!touches) continue;
                for (int pi = 0; pi < b.presets.size(); pi++) {
                    List<Integer> row = b.presets.get(pi);
                    boolean all = true;
                    for (int mi = 0; mi < b.members.size(); mi++) {
                        int cur = raw.getOrDefault(b.members.get(mi), set.defaults.getOrDefault(b.members.get(mi), 0));
                        if (cur != row.get(mi)) { all = false; break; }
                    }
                    if (all && modelVarChoices.get(b.name).contains(pi)) { res.modelUpdates.put(b.name, pi); break; }
                }
            }
        } else {
            res.modelUpdates.putAll(changedRaw);
        }
        if (res.matchedSections.isEmpty()) {
            res.summary = matches.isEmpty() ? (chordLabel + " 未绑定") : (chordLabel + " 条件未满足");
        } else {
            StringBuilder sb = new StringBuilder(chordLabel).append(" → ");
            for (int i = 0; i < notes.size() && i < 3; i++) { if (i > 0) sb.append(" · "); sb.append(notes.get(i)); }
            res.summary = sb.toString();
        }
        return res;
    }

    /** Runtime-only conditions remain permissive when the keyboard lacks the required context. */
    static boolean evalCondition(String expr, Map<String, Integer> env) {
        try { return new MigotoExpr(expr,env,0,true).eval()!=0; }
        catch (IllegalArgumentException unsupported) { return true; }
    }
}
