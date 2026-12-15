package com.gibox.tool;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Private, dispensable receipts. One instance per batch; access under SharedMods.convert. */
final class ConversionIndex {
    private final File root, bones;
    private final String options;
    private String tablesStamp, tablesDigest;
    private final byte[] buffer = new byte[128 * 1024];

    ConversionIndex(File root, File bones, String revision, boolean use3dm, String textureResolution, int astcQuality) {
        this.root = root;
        this.bones = bones.getAbsoluteFile();
        options = "v4:" + revision + ":" + use3dm + ":" + textureResolution + ":" + astcQuality;
    }

    private final class Hash {
        final MessageDigest digest;
        Hash() throws Exception { digest = MessageDigest.getInstance("SHA-256"); }
        void add(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
            digest.update((byte)':');
            digest.update(bytes);
        }
        // Importer writes modelswap.txt during the first conversion. Use its effective
        // settings (including the requested ID) both before and after that write.
        void source(File folder, int id, boolean content) throws Exception {
            if (Files.isSymbolicLink(folder.toPath())) throw new IOException("不缓存符号链接");
            File[] children = folder.listFiles();
            if (children == null) throw new IOException("无法列出源文件");
            Arrays.sort(children);
            for (File child : children) {
                if (child.getName().equals("modelswap.txt")) {
                    if (!child.isFile() || !child.canRead() || Files.isSymbolicLink(child.toPath()))
                        throw new IOException("无法验证 MOD 设置");
                    continue;
                }
                if (child.getName().equals(ModTargets.FILE)) {
                    if (Files.isSymbolicLink(child.toPath()))
                        throw new IOException("无法验证路径：" + child);
                    continue;
                }
                tree(child, content, false, 1);
            }
            add("settings");
            Map<String,String> overrides = new TreeMap<>(ModLibrary.overrides(folder));
            if (id != 0) overrides.put("id", Integer.toString(id));
            for (Map.Entry<String,String> e : overrides.entrySet()) { add(e.getKey()); add(e.getValue()); }
        }
        void tree(File file, boolean content, boolean output, int depth) throws Exception {
            if (depth > 64 || Files.isSymbolicLink(file.toPath())) throw new IOException("无法验证路径：" + file);
            if (depth > 0) add(file.getName());
            if (file.isDirectory()) {
                add("dir");
                File[] children = file.listFiles();
                if (children == null) throw new IOException("无法列出：" + file);
                Arrays.sort(children);
                for (File child : children) {
                    if (output) {
                        String name = child.getName();
                        if (SharedMods.runtime(name)) continue;
                        // A client can create these after publish. Keep distribution and source hashing unchanged.
                        if ((name.equals(KeyBinds.FILE) || name.equals("morph-input.json")) &&
                                Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS) && ModelManifest.exists(file)) continue;
                    }
                    tree(child, content, output, depth + 1);
                }
                add("end");
            } else {
                if (!file.isFile()) throw new IOException("无法读取：" + file);
                long size = file.length(), time = file.lastModified();
                add("file:" + size);
                if (!content) { add(Long.toString(time)); return; }
                long total = 0;
                try (InputStream input = new FileInputStream(file)) {
                    for (int n; (n = input.read(buffer)) != -1;) {
                        digest.update(buffer, 0, n);
                        total += n;
                    }
                }
                if (total != size || size != file.length() || time != file.lastModified())
                    throw new IOException("读取时文件有改动：" + file);
            }
        }
        String finish() {
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest.digest()) out.append(Integer.toHexString(256 + (b & 255)), 1, 3);
            return out.toString();
        }
    }

    private String dependencies(File source, boolean content) throws Exception {
        Hash h = new Hash();
        for (String name : new String[]{"pc-hashes.json", "device-hashes.json", "hash-map.json", OfflineSkeletons.FILE, "outfits.json",
                "Libraries", BundledLibraries.DIR, ".vulkan-libraries", bones.getName()}) {
            File f = new File(bones.getParentFile(), name);
            h.add(name);
            if (Files.notExists(f.toPath())) h.add("absent"); else h.tree(f, content, false, 0);
        }
        File library = source.getAbsoluteFile().getParentFile();
        if (library != null && library.getParentFile() != null && Control.mods(library.getParentFile()).equals(library)) {
            File managed = new ExternalLibraries(library.getParentFile()).sources();
            h.add(managed.getAbsolutePath());
            if (Files.notExists(managed.toPath())) h.add("absent"); else h.tree(managed, content, false, 0);
        }
        return h.finish();
    }

    private String output(File model) throws Exception {
        if (!model.isDirectory()) throw new IOException("未找到转换产物");
        Hash h = new Hash();
        h.tree(model, true, true, 0);
        return h.finish();
    }

    final class Ticket {
        final File source, receipt;
        final int id;
        final String key, stamp, tables;
        Ticket(File source, int id) throws Exception {
            this.source = source;
            this.id = id;
            if (!source.isDirectory()) throw new IOException("缺少源文件");
            Hash identity = new Hash();
            identity.add(bones.getAbsolutePath()); identity.add(source.getCanonicalPath());
            receipt = new File(root, identity.finish());
            tables = dependencies(source, false);
            if (!tables.equals(tablesStamp)) {
                tablesDigest = dependencies(source, true);
                tablesStamp = tables;
            }
            DeviceHashes.observe(tablesDigest);
            Hash before = new Hash(); before.source(source, id, false); stamp = before.finish();
            Hash h = new Hash();
            h.add(options); h.add(Integer.toString(id)); h.add(tablesDigest);
            h.source(source, id, true);
            key = h.finish();
        }
        private boolean stable() throws Exception {
            if (id != 0 && !Integer.toString(id).equals(ModLibrary.overrides(source).get("id"))) return false;
            Hash after = new Hash(); after.source(source, id, false);
            return stamp.equals(after.finish()) && tables.equals(dependencies(source, false));
        }
        boolean matches(List<File> outputs) {
            return missReason(outputs, new StringBuilder()) == null;
        }
        String missReason(List<File> outputs, StringBuilder log) {
            try {
                if (outputs.isEmpty()) return "没有分发目标";
                if (!receipt.isFile()) return "没有编译记录";
                if (receipt.length() != 128) return "编译记录损坏";
                String text = new String(Files.readAllBytes(receipt.toPath()), StandardCharsets.US_ASCII);
                if (!text.startsWith(key)) return "源文件、设置、版本或依赖库变化";
                String expected = text.substring(64);
                for (File model : outputs) {
                    if (!model.isDirectory() || !expected.equals(output(model))) {
                        log.append("校验未通过：").append(model).append('\n');
                        return model.isDirectory() ? "转换产物内容变化" : "缺少转换产物";
                    }
                }
                return stable() ? null : "校验期间输入变化";
            } catch (Exception e) {
                log.append("复用校验异常：").append(e).append('\n');
                return "读取编译记录或产物失败";
            }
        }
        void save(File model, StringBuilder log) {
            try {
                if (!stable()) { log.append("转换期间输入已变化，未保存复用记录\n"); return; }
                String text = key + output(model);
                Files.createDirectories(root.toPath());
                Path tmp = Files.createTempFile(root.toPath(), "receipt-", ".tmp");
                try {
                    Files.write(tmp, text.getBytes(StandardCharsets.US_ASCII));
                    Files.move(tmp, receipt.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(tmp); }
            } catch (Exception e) { log.append("未保存复用记录：").append(e).append('\n'); }
        }
    }

    Ticket inspect(File source, int id, StringBuilder log) {
        try { return new Ticket(source, id); }
        catch (Exception e) { log.append("无法校验缓存，改为完整编译：").append(e).append('\n'); return null; }
    }
}
