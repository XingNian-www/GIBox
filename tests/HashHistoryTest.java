package com.gibox.tool;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Host-only: the 7.2 hash history asset, byte-exact INI rewriting, idempotency, batch update and import staging. */
public class HashHistoryTest {
    static void ok(boolean b, String s) { if (!b) throw new AssertionError(s); }
    static String read(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }

    public static void main(String[] a) throws Exception {
        File assets = new File(a[0]);
        String text = read(new File(assets, "hash-history.json"));
        HashHistory h = HashHistory.parse(text);
        ok(h.size() >= 250 && "7.2".equals(h.gameVersion()), "hash-history.json entries: " + h.size());
        // 7.2 Odette / Vesna and resolved chains.
        ok("f5bcaac2".equals(h.target("bf1830b6")) && "6e92bf69".equals(h.target("1ef5195e")), "Odette 7.2 mapping");
        ok("74169e10".equals(h.target("00ca49fb")) && "bb8a98b9".equals(h.target("965a2e11")) && "3f608555".equals(h.target("291f5ac5")), "Vesna 7.2 mapping");
        ok("226f076e".equals(h.target("68416e15")) && "226f076e".equals(h.target("4cc92f60")), "chain resolved to final hash");
        ok("5b0cb984".equals(h.target("56159d74")), "4.1 -> 4.4-4.7 chain");
        // Every pair is an old->final mapping and applying it twice changes nothing.
        Map<String, String> mp = new HashMap<>();
        for (Object it : Json.arr(Json.obj(Json.parse(text), "doc").get("entries"), "entries", 1, 4096)) {
            Map<String, Object> e = Json.obj(it, "entry"); String old = (String) e.get("old"), now = (String) e.get("new");
            ok(!h.isOld(now), "final target is still an old key: " + now); mp.put(old, now);
        }
        byte[] twice = ("hash = 68416e15\r\nhash = 1ef5195e\r\nhash = 00ca49fb\r\n").getBytes(StandardCharsets.UTF_8);
        int n1 = HashHistory.updateBytes(twice, mp), n2 = HashHistory.updateBytes(twice, mp);
        ok(n1 == 3 && n2 == 0, "idempotent: " + n1 + " then " + n2);
        // Only `hash = <8 hex>` values: uppercase key/value, comments/16-hex/filenames untouched, CRLF and BOM preserved.
        byte[] src = ("\uFEFF[Hero]\r\nHash = BF1830B6\r\n; 1ef5195e in comment\r\nhash = 1ef5195e\r\n"
                + "hash = 1ef5195e12345678\r\nhash = 6e92bf69 ; tail 1ef5195e\r\nfilename = 1ef5195e.dds\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] raw = src.clone(); int changed = HashHistory.updateBytes(raw, mp);
        String out = new String(raw, StandardCharsets.UTF_8);
        ok(changed == 2 && out.startsWith("\uFEFF[Hero]\r\nHash = f5bcaac2\r\n"), "two replacements + BOM/CRLF: " + changed);
        ok(out.contains("; 1ef5195e in comment") && out.contains("hash = 1ef5195e12345678") && out.contains("hash = 6e92bf69 ; tail 1ef5195e")
                && out.contains("filename = 1ef5195e.dds"), "non-hash contexts untouched: " + out);
        ok(out.equals(new String(src, StandardCharsets.UTF_8).replace("BF1830B6", "f5bcaac2").replace("hash = 1ef5195e\r\n", "hash = 6e92bf69\r\n")), "only values replaced");
        // Parser rejects malformed, duplicate-conflicting and non-idempotent tables.
        String bad = "{\"format\":\"gibox-hash-history\",\"version\":1,\"gameVersion\":\"7.2\",\"entries\":[{\"old\":\"11111111\",\"new\":\"22222222\"},{\"old\":\"22222222\",\"new\":\"33333333\"}]}";
        boolean chain = false; try { HashHistory.parse(bad); } catch (IllegalArgumentException e) { chain = true; } ok(chain, "unresolved chain rejected");
        bad = "{\"format\":\"gibox-hash-history\",\"version\":1,\"entries\":[{\"old\":\"11111111\",\"new\":\"22222222\"},{\"old\":\"11111111\",\"new\":\"33333333\"}]}";
        boolean dup = false; try { HashHistory.parse(bad); } catch (IllegalArgumentException e) { dup = true; } ok(dup, "conflicting duplicate rejected");
        bad = "{\"format\":\"gibox-hash-history\",\"version\":1,\"entries\":[{\"old\":\"xyz\",\"new\":\"22222222\"}]}";
        boolean malformed = false; try { HashHistory.parse(bad); } catch (IllegalArgumentException e) { malformed = true; } ok(malformed, "malformed hash rejected");

        // Folder update: nested + disabled alternatives, only INI files, log, idempotency.
        File base = Files.createTempDirectory("hash-history-test-").toFile();
        File mod = new File(base, "mods/Vesna Mod"); File nested = new File(mod, "disabled/alt"); nested.mkdirs();
        File main = new File(mod, "Vesna.ini"), alt = new File(nested, "alt.ini"), txt = new File(mod, "readme.txt");
        Files.write(main.toPath(), ("[TextureOverrideVesnaBodyBlend]\n\thash = 00ca49fb\n[TextureOverrideVesnaWing]\nhash = 0d7633ec\n[ShaderOverrideOther]\nhash = 0011223344556677\n").getBytes(StandardCharsets.UTF_8));
        Files.write(alt.toPath(), ("[TextureOverrideVesnaHairBlend]\nhash = 965a2e11\n").getBytes(StandardCharsets.UTF_8));
        Files.write(txt.toPath(), ("hash = 00ca49fb\n").getBytes(StandardCharsets.UTF_8));
        StringBuilder log = new StringBuilder();
        HashHistory.Stats s1 = HashHistory.updateMod(mod, h, log);
        ok(s1.files == 2 && s1.changedFiles == 2 && s1.replacements == 3 && s1.errors == 0 && s1.modsUpdated == 0, "updateMod stats: " + s1.summary());
        String mtext = read(main), atext = read(alt);
        ok(mtext.contains("hash = 74169e10") && mtext.contains("hash = 079f8754") && mtext.contains("hash = 0011223344556677") && !mtext.contains("00ca49fb"), "Vesna.ini updated: " + mtext);
        ok(atext.contains("hash = bb8a98b9"), "disabled alternative updated");
        ok(read(txt).contains("hash = 00ca49fb"), "non-INI untouched");
        ok(log.toString().contains("Vesna.ini") && log.toString().contains("2 处"), "log names files and counts: " + log);
        HashHistory.Stats s2 = HashHistory.updateMod(mod, h, new StringBuilder());
        ok(s2.files == 2 && s2.changedFiles == 0 && s2.replacements == 0, "second update is a no-op");
        // Batch over Mods, skipping dot directories like .pending.
        File other = new File(base, "mods/Odette Mod"); other.mkdirs();
        File od = new File(other, "Odette.ini"); Files.write(od.toPath(), "[TextureOverrideOdetteBodyIB]\nhash = bf1830b6\n".getBytes(StandardCharsets.UTF_8));
        File pending = new File(base, "mods/.pending/Skip"); pending.mkdirs(); File pk = new File(pending, "skip.ini"); Files.write(pk.toPath(), "hash = bf1830b6\n".getBytes(StandardCharsets.UTF_8));
        HashHistory.use(h);
        StringBuilder allLog = new StringBuilder();
        HashHistory.Stats all = HashHistory.updateAll(new File(base, "mods"), allLog);
        ok(all.files == 3 && all.changedFiles == 1 && all.replacements == 1 && all.modsUpdated == 1 && read(od).contains("hash = f5bcaac2") && read(pk).contains("hash = bf1830b6"), "updateAll: " + all.summary());
        ok(!od.getName().isEmpty() && allLog.toString().contains("Odette.ini"), "batch log");
        // Import staging rewrites only the App's pending copy; a second prepare (commit/stage path) leaves the source intact.
        final byte[] sourceIni = "[TextureOverrideVesnaTattooBlend]\nhash = 291f5ac5\n".getBytes(StandardCharsets.UTF_8);
        final File sourceZip = new File(base, "source"); sourceZip.mkdirs();
        final File original = new File(sourceZip, "Vesna.ini"); Files.write(original.toPath(), sourceIni);
        Importer.Source picked = new Importer.Source() {
            public String name() { return "Vesna.zip"; }
            public void copyTo(File d, StringBuilder l) throws Exception { Files.write(new File(d, "Vesna.ini").toPath(), sourceIni); }
        };
        File modsRoot = new File(base, "mods");
        File prepared = Importer.prepare(picked, modsRoot, new StringBuilder());
        ok(read(new File(prepared, "Vesna.ini")).contains("hash = 3f608555") && read(original).contains("hash = 291f5ac5"), "prepare rewrites copy only");
        ok(read(new File(prepared, "Vesna.ini")).equals("[TextureOverrideVesnaTattooBlend]\nhash = 3f608555\n"), "prepared file exact");
        for (String suffix : new String[]{".zip", ".7z"}) {
            File archive = new File(base, "VesnaPack" + suffix);
            if (suffix.equals(".zip")) {
                try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new FileOutputStream(archive))) {
                    z.putNextEntry(new java.util.zip.ZipEntry("Vesna.ini"));
                    z.write(sourceIni);
                }
            } else {
                try (org.apache.commons.compress.archivers.sevenz.SevenZOutputFile z = new org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive)) {
                    z.putArchiveEntry(z.createArchiveEntry(original, "Vesna.ini"));
                    z.write(sourceIni);
                    z.closeArchiveEntry();
                }
            }
            byte[] before = Files.readAllBytes(archive.toPath());
            File copy = Importer.prepare(Importer.file(archive), modsRoot, new StringBuilder());
            ok(read(new File(copy, "Vesna.ini")).contains("hash = 3f608555"), "archive hash repair " + suffix);
            ok(Arrays.equals(before, Files.readAllBytes(archive.toPath())), "original unchanged " + suffix);
            Importer.discard(copy);
        }
        HashHistory.use(null);
        // Asset sanity: no old key is a current hash in pc-hashes.json (updating never introduces a valid hash as old).
        String pc = read(new File(assets, "pc-hashes.json"));
        Set<String> current = new HashSet<>();
        for (Object c : Json.arr(Json.obj(Json.parse(pc), "doc").get("characters"), "characters", 1, 4096))
            for (Object p : Json.arr(Json.obj(c, "character").get("components"), "components", 0, 4096)) {
                Map<String, Object> comp = Json.obj(p, "component");
                for (String f : new String[]{"ib", "position_vb", "blend_vb", "draw_vb", "texcoord_vb"})
                    if (comp.get(f) instanceof String && !((String) comp.get(f)).isEmpty()) current.add(((String) comp.get(f)).toLowerCase(Locale.ROOT));
            }
        for (String old : mp.keySet()) ok(!current.contains(old), "old key is still a current pc-hashes value: " + old);
        String pcText = pc.toLowerCase(Locale.ROOT);
        for (String want : new String[]{"f5bcaac2", "6e92bf69", "74169e10", "3f608555", "335e2828", "d5ae71a3"}) ok(pcText.contains("\"" + want + "\""), "7.2 pc-hashes hash missing: " + want);
        ok(pcText.contains("\"odette\"") && pcText.contains("\"vesna\"") && pcText.contains("\"vodyanitsa\"") && pcText.contains("\"lanyan\""), "new characters in pc-hashes");
        System.out.println("HashHistoryTest: PASS (7.2 hash history, chain resolution, idempotent byte-exact INI update, batch update, import staging, pc-hashes additions)");
    }
}
