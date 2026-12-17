package com.gibox.tool;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Character MOD hash history built from GameBanana's "7.2 Fix All Character Mods!" script
 * (tools/make_hash_history.py -> assets/hash-history.json). It rewrites the pre-7.2 hashes of a PC MOD's INI files on
 * the App's copy (never the user's original zip): only `hash = <8 hex>` values are considered, an old hash maps straight
 * to its final 7.2 hash (the 4.1 -> 4.3 -> 4.4-4.7 -> 5.4 -> 7.2 chain is resolved by the generator), and a mapping is
 * applied at most once because no target is itself an old key. Non-character (enemy/NPC/weapon/skill) hashes and
 * shader/texture hashes are left alone.
 */
public final class HashHistory {
    public static final String ASSET = "hash-history.json";
    private static final int MAX_FILES = 5000, MAX_DEPTH = 8;
    private static volatile HashHistory current;

    /** Installs the table the App ships; tests may install their own. */
    public static void use(HashHistory h) { current = h; }
    public static HashHistory current() { return current; }

    private final Map<String, String> mappings;
    private final String gameVersion;

    private HashHistory(Map<String, String> mappings, String gameVersion) { this.mappings = mappings; this.gameVersion = gameVersion; }
    public int size() { return mappings.size(); }
    public String gameVersion() { return gameVersion; }
    public boolean isOld(String hash) { return mappings.containsKey(hash); }
    public String target(String hash) { return mappings.get(hash); }

    /** Parses assets/hash-history.json; rejects malformed entries, duplicate old keys with different targets and chains
     *  that would not be idempotent (a target that is itself an old key). */
    public static HashHistory parse(String text) {
        Map<String, Object> doc = Json.obj(Json.parse(text), ASSET);
        Json.check("gibox-hash-history".equals(doc.get("format")), "不是 GIBox 哈希历史表");
        Json.check(Json.integer(doc.get("version"), "version", 1, 1) == 1, "哈希历史表版本不支持");
        String version = doc.get("gameVersion") instanceof String ? (String) doc.get("gameVersion") : "";
        Map<String, String> map = new HashMap<>();
        Set<String> finals = new HashSet<>();
        for (Object it : Json.arr(doc.get("entries"), "entries", 1, 4096)) {
            Map<String, Object> e = Json.obj(it, "entry");
            String old = Json.str(e.get("old"), "old", 8).toLowerCase(Locale.ROOT);
            String now = Json.str(e.get("new"), "new", 8).toLowerCase(Locale.ROOT);
            Json.check(old.matches("[0-9a-f]{8}") && now.matches("[0-9a-f]{8}") && !old.equals(now), "哈希映射无效：" + old + " → " + now);
            String prior = map.put(old, now);
            Json.check(prior == null || prior.equals(now), "同一旧哈希指向多个新哈希：" + old);
            finals.add(now);
        }
        for (String old : map.keySet()) Json.check(!finals.contains(old), "哈希映射链未解析完：" + old);
        return new HashHistory(Collections.unmodifiableMap(map), version);
    }
    public static HashHistory load(File file) throws Exception {
        return parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    public static final class Stats {
        public int files, changedFiles, replacements, modsUpdated, errors;
        void add(Stats other, boolean modChanged) {
            files += other.files; changedFiles += other.changedFiles; replacements += other.replacements; errors += other.errors;
            if (modChanged) modsUpdated++;
        }
        public String summary() {
            return "检查 " + files + " 个 INI，改写 " + changedFiles + " 个文件（" + replacements + " 处哈希）";
        }
    }

    /** Applies the installed table to a MOD folder (Mods/<name> or a .pending copy). No table: nothing happens. */
    public static Stats updateMod(File mod, StringBuilder log) { return updateMod(mod, current, log); }
    /** Applies a table to one MOD folder; only *.ini files, recursively, including "disabled" alternatives and backups
     *  kept as .ini. The files are updated in place only when at least one hash changed. */
    public static Stats updateMod(File mod, HashHistory history, StringBuilder log) {
        Stats total = new Stats();
        if (history == null || mod == null || !mod.isDirectory()) return total;
        List<File> inis = new ArrayList<>();
        collect(mod, inis, 0);
        for (File f : inis) {
            total.files++;
            try {
                byte[] data = Files.readAllBytes(f.toPath());
                byte[] copy = data.clone();
                int changed = updateBytes(copy, history.mappings);
                if (changed == 0) continue;
                write(f, copy);
                total.changedFiles++; total.replacements += changed;
                if (log != null) log.append("哈希更新：").append(relative(mod, f)).append("（").append(changed).append(" 处）\n");
            } catch (Exception e) {
                total.errors++;
                if (log != null) log.append("哈希更新失败：").append(relative(mod, f)).append("：").append(e.getMessage()).append("\n");
            }
        }
        return total;
    }

    /** Applies the installed table to every MOD folder under modsRoot (skip dot folders like .pending). */
    public static Stats updateAll(File modsRoot, StringBuilder log) {
        Stats all = new Stats(); HashHistory history = current;
        if (history == null || modsRoot == null || !modsRoot.isDirectory()) return all;
        File[] entries = modsRoot.listFiles(f -> f.isDirectory() && !f.getName().startsWith("."));
        if (entries == null) return all;
        Arrays.sort(entries, Comparator.comparing(File::getName));
        for (File d : entries) {
            Stats one = updateMod(d, history, log);
            all.add(one, one.changedFiles > 0);
        }
        return all;
    }

    private static void collect(File d, List<File> out, int depth) {
        if (depth > MAX_DEPTH) return;
        File[] files = d.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            if (f.getName().startsWith(".") || out.size() >= MAX_FILES) continue;
            if (f.isDirectory()) collect(f, out, depth + 1);
            else if (f.getName().toLowerCase(Locale.ROOT).endsWith(".ini")) out.add(f);
        }
    }
    private static String relative(File root, File file) {
        try { return root.toPath().toAbsolutePath().normalize().relativize(file.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/'); }
        catch (Exception e) { return file.getName(); }
    }
    private static void write(File file, byte[] data) throws IOException {
        Path target = file.toPath();
        Path tmp = Files.createTempFile(target.toAbsolutePath().getParent(), ".hash-update-", ".tmp");
        try {
            Files.write(tmp, data);
            try { Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }

    /** Replaces old hashes only in INI `hash = <value>` assignments (value exactly 8 hex digits); returns the count.
     *  Bytes keep their encoding, BOM, line endings and comments untouched because old and new are both 8 ASCII chars. */
    static int updateBytes(byte[] data, Map<String, String> map) {
        int changed = 0, i = 0, n = data.length;
        while (i < n) {
            int start = i;
            while (i < n && data[i] != '\n' && data[i] != '\r') i++;
            int end = i;
            if (i < n) { if (data[i] == '\r' && i + 1 < n && data[i + 1] == '\n') i += 2; else i++; }
            changed += updateLine(data, start, end, map);
        }
        return changed;
    }
    private static int updateLine(byte[] d, int start, int end, Map<String, String> map) {
        int p = start;
        while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
        if (p + 4 > end || !eqIgnore(d, p, "hash")) return 0;
        p += 4;
        if (p < end && isHex(d[p])) return 0;
        while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
        if (p >= end || d[p] != '=') return 0;
        p++;
        while (p < end && (d[p] == ' ' || d[p] == '\t')) p++;
        int value = p;
        while (p < end && isHex(d[p])) p++;
        if (p - value != 8) return 0;
        String old = new String(d, value, 8, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
        String now = map.get(old);
        if (now == null || now.length() != 8) return 0;
        for (int k = 0; k < 8; k++) d[value + k] = (byte) now.charAt(k);
        return 1;
    }
    private static boolean eqIgnore(byte[] d, int p, String s) {
        for (int k = 0; k < s.length(); k++) {
            int c = d[p + k];
            if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
            if (c != s.charAt(k)) return false;
        }
        return true;
    }
    private static boolean isHex(byte c) { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'); }
}
