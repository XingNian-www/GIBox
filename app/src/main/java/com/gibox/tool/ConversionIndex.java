package com.gibox.tool;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Private, dispensable receipts. One instance per batch; access under SharedMods.convert. */
final class ConversionIndex {
    private final File root, bones;
    private final String options;
    private final byte[] buffer = new byte[128 * 1024];
    private final Digests digests;
    long bytesRead, bytesReused;

    ConversionIndex(File root, File bones, String revision, boolean use3dm, String textureResolution, int astcQuality) {
        this.root = root;
        this.bones = bones.getAbsoluteFile();
        options = "v5:" + revision + ":" + use3dm + ":" + textureResolution + ":" + astcQuality;
        digests = new Digests(root);
    }

    /** Only trust identities on the private filesystem. FUSE and shared media
     * may present cached metadata even across an atomic replacement. */
    private static final class Digests {
        static final int LIMIT = 4096;
        static final String FILE = "file-digests-v1";
        final File cache;
        final Map<String,byte[]> entries = new LinkedHashMap<>(128, .75f, true);
        private final String trusted;
        private final long device;
        private static final boolean ANDROID = "Dalvik".equals(System.getProperty("java.vm.name"));
        private boolean dirty;

        Digests(File root) {
            cache = new File(root, FILE);
            String scope = null;
            long dev = 0;
            try {
                File parent = root.getCanonicalFile().getParentFile();
                if (parent != null && parent.getName().equals("cache") && root.getName().equals("conversion-index"))
                    parent = parent.getParentFile();
                if (parent != null && parent.getParentFile() != null) {
                    scope = parent.getPath() + File.separator;
                    dev = ANDROID ? AndroidStat.device(AndroidStat.stat(parent.getPath())) :
                            ((Number)Files.getAttribute(parent.toPath(), "unix:dev", LinkOption.NOFOLLOW_LINKS)).longValue();
                }
            } catch (Exception unavailable) { scope = null; }
            trusted = scope;
            device = dev;
            try {
                if (!Files.isRegularFile(cache.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
                long size = cache.length();
                if (size < 32 || size > LIMIT * 64 + 32 || size % 64 != 32) return;
                byte[] data = Files.readAllBytes(cache.toPath());
                if (data.length != size) return;
                int end = data.length - 32;
                MessageDigest sum = MessageDigest.getInstance("SHA-256");
                sum.update(data,0,end);
                if (!Arrays.equals(sum.digest(), Arrays.copyOfRange(data,end,data.length))) return;
                for (int i = 0; i < end; i += 64)
                    entries.put(new String(data,i,32,StandardCharsets.ISO_8859_1), Arrays.copyOfRange(data,i+32,i+64));
            } catch (Exception ignored) { entries.clear(); }
        }

        // Some Android NIO providers truncate timestamps. Use the public Os API
        // on ART, via reflection so the standalone JDK tests need no Android stubs.
        private static final class AndroidStat {
            static Object stat(String path) throws Exception {
                return Class.forName("android.system.Os").getMethod("lstat", String.class).invoke(null, path);
            }
            static long field(Object stat, String name) throws Exception {
                return stat.getClass().getField(name).getLong(stat);
            }
            static long device(Object stat) throws Exception { return field(stat,"st_dev"); }
            static long nanos(Object stat, String name) throws Exception {
                Object time = stat.getClass().getField(name).get(stat);
                return Math.addExact(Math.multiplyExact(field(time,"tv_sec"),1000000000L),field(time,"tv_nsec"));
            }
        }

        String identity(File file, long size) {
            if (trusted == null) return null;
            try {
                String path = file.getCanonicalPath();
                if (!path.startsWith(trusted) || path.startsWith("/storage/") || path.startsWith("/mnt/") ||
                        path.startsWith("/sdcard/") || path.startsWith("/data/media/")) return null;
                long dev, ino, change, modified;
                if (ANDROID) {
                    if (!path.startsWith("/data/")) return null;
                    Object stat = AndroidStat.stat(file.getAbsolutePath());
                    if ((AndroidStat.field(stat,"st_mode") & 0170000) != 0100000 || AndroidStat.field(stat,"st_size") != size) return null;
                    dev = AndroidStat.device(stat); ino = AndroidStat.field(stat,"st_ino");
                    change = AndroidStat.nanos(stat,"st_ctim"); modified = AndroidStat.nanos(stat,"st_mtim");
                } else {
                    Map<String,Object> a = Files.readAttributes(file.toPath(),
                        "unix:dev,ino,ctime,lastModifiedTime,size,isRegularFile", LinkOption.NOFOLLOW_LINKS);
                    if (!Boolean.TRUE.equals(a.get("isRegularFile")) || ((Number)a.get("size")).longValue() != size) return null;
                    dev = ((Number)a.get("dev")).longValue(); ino = ((Number)a.get("ino")).longValue();
                    change = ((FileTime)a.get("ctime")).to(TimeUnit.NANOSECONDS);
                    modified = ((FileTime)a.get("lastModifiedTime")).to(TimeUnit.NANOSECONDS);
                }
                if (dev == 0 || dev != device || ino == 0 || change <= 0 || change % 1000000 == 0) return null;
                return change+":"+dev+":"+ino+":"+modified+":"+size+":"+path;
            } catch (Exception unavailable) { return null; }
        }

        String key(String identity, long size) throws Exception {
            if (identity == null || size < 65536) return null;
            // Don't publish a digest for an inode still in its write clock tick.
            long change = Long.parseLong(identity.substring(0,identity.indexOf(':')));
            if (change / 1000000 + 100 > System.currentTimeMillis()) return null;
            return new String(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)),
                    StandardCharsets.ISO_8859_1);
        }

        void add(String key, byte[] digest) {
            if (entries.size() >= LIMIT) entries.remove(entries.keySet().iterator().next());
            entries.put(key,digest);
            dirty = true;
        }

        void flush() {
            if (!dirty) return;
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(entries.size()*64+32);
                for (Map.Entry<String,byte[]> row : entries.entrySet()) {
                    bytes.write(row.getKey().getBytes(StandardCharsets.ISO_8859_1));
                    bytes.write(row.getValue());
                }
                bytes.write(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
                Files.createDirectories(cache.getParentFile().toPath());
                Path tmp = Files.createTempFile(cache.getParentFile().toPath(), "file-digests-", ".tmp");
                try {
                    Files.write(tmp, bytes.toByteArray());
                    Files.move(tmp, cache.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    dirty = false;
                } finally { Files.deleteIfExists(tmp); }
            } catch (Exception ignored) { /* Missing cache only costs another read. */ }
        }
    }

    private final class Hash {
        final MessageDigest digest, metadata;
        Hash() throws Exception { this(true); }
        Hash(boolean content) throws Exception {
            digest = content ? MessageDigest.getInstance("SHA-256") : null;
            metadata = MessageDigest.getInstance("SHA-256");
        }
        void add(String value) {
            if (digest != null) add(digest,value);
            add(metadata,value);
        }
        void add(MessageDigest digest, String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
            digest.update((byte)':');
            digest.update(bytes);
        }
        // Importer writes modelswap.txt during the first conversion. Use its effective
        // settings (including the requested ID) both before and after that write.
        void source(File folder, int id) throws Exception {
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
                tree(child, false, 1);
            }
            add("settings");
            Map<String,String> overrides = new TreeMap<>(ModLibrary.overrides(folder));
            if (id != 0) overrides.put("id", Integer.toString(id));
            for (Map.Entry<String,String> e : overrides.entrySet()) { add(e.getKey()); add(e.getValue()); }
        }
        void tree(File file, boolean output, int depth) throws Exception {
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
                    tree(child, output, depth + 1);
                }
                add("end");
            } else {
                if (!file.isFile()) throw new IOException("无法读取：" + file);
                long size = file.length(), time = file.lastModified();
                add("file:" + size);
                String identity = digests.identity(file,size);
                add(metadata,identity == null ? Long.toString(time) : identity);
                if (digest == null) return;
                String key = digests.key(identity,size);
                byte[] saved = key == null ? null : digests.entries.get(key);
                if (saved != null && identity.equals(digests.identity(file,size))) {
                    digest.update(saved);
                    bytesReused += size;
                    return;
                }
                MessageDigest content = MessageDigest.getInstance("SHA-256");
                long total = 0;
                try (InputStream input = new FileInputStream(file)) {
                    for (int n; (n = input.read(buffer)) != -1;) {
                        content.update(buffer, 0, n);
                        total += n;
                    }
                }
                if (total != size || size != file.length() || time != file.lastModified() ||
                        identity != null && !identity.equals(digests.identity(file,size)))
                    throw new IOException("读取时文件有改动：" + file);
                bytesRead += total;
                byte[] hash = content.digest();
                digest.update(hash);
                if (key != null) digests.add(key, hash);
            }
        }
        String finish() { return finish(digest); }
        String stamp() { return finish(metadata); }
        String finish(MessageDigest digest) {
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest.digest()) out.append(Integer.toHexString(256 + (b & 255)), 1, 3);
            return out.toString();
        }
    }

    private Hash dependencies(File source, boolean content) throws Exception {
        Hash h = new Hash(content);
        for (String name : new String[]{"pc-hashes.json", "device-hashes.json", "hash-map.json", OfflineSkeletons.FILE, "outfits.json",
                "Libraries", BundledLibraries.DIR, ".vulkan-libraries", bones.getName()}) {
            File f = new File(bones.getParentFile(), name);
            h.add(name);
            if (Files.notExists(f.toPath())) h.add("absent"); else h.tree(f, false, 0);
        }
        File library = source.getAbsoluteFile().getParentFile();
        if (library != null && library.getParentFile() != null && Control.mods(library.getParentFile()).equals(library)) {
            File managed = new ExternalLibraries(library.getParentFile()).sources();
            h.add(managed.getAbsolutePath());
            if (Files.notExists(managed.toPath())) h.add("absent"); else h.tree(managed, false, 0);
        }
        return h;
    }

    private String output(File model) throws Exception {
        if (!model.isDirectory()) throw new IOException("未找到转换产物");
        Hash h = new Hash();
        h.tree(model, true, 0);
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
            Hash deps = dependencies(source,true);
            tables = deps.stamp();
            String tablesDigest = deps.finish();
            DeviceHashes.observe(tablesDigest);
            Hash before = new Hash(); before.source(source, id); stamp = before.stamp();
            Hash h = new Hash();
            h.add(options); h.add(Integer.toString(id)); h.add(tablesDigest); h.add(before.finish());
            key = h.finish();
        }
        private boolean stable() throws Exception {
            if (id != 0 && !Integer.toString(id).equals(ModLibrary.overrides(source).get("id"))) return false;
            Hash after = new Hash(false); after.source(source, id);
            return stamp.equals(after.stamp()) && tables.equals(dependencies(source,false).stamp());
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
            } finally { digests.flush(); }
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
            finally { digests.flush(); }
        }
    }

    Ticket inspect(File source, int id, StringBuilder log) {
        try { return new Ticket(source, id); }
        catch (Exception e) { log.append("无法校验缓存，改为完整编译：").append(e).append('\n'); return null; }
    }
}
