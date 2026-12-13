package com.gibox.tool;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Deploys the build-time component pack from the APK into one client's media directory. */
final class BundledLibraries {
    static final String DIR = ".vulkan-default-libraries";
    private static final String INDEX = "deploy.json";
    private static final int MAX_FILE = 4 << 20, MAX_TOTAL = 32 << 20;
    interface Assets { InputStream open(String file) throws IOException; }
    private static final class Entry {
        final int bytes;
        final String hash;
        Entry(int bytes, String hash) { this.bytes = bytes; this.hash = hash; }
    }

    private final Assets assets;
    private final byte[] index;
    private final Map<String,Entry> entries;
    final String generation;

    private BundledLibraries(Assets assets, byte[] index, Map<String,Entry> entries, String generation) {
        this.assets = assets;
        this.index = index;
        this.entries = entries;
        this.generation = generation;
    }

    static BundledLibraries read(Assets assets) throws Exception {
        byte[] index = readAsset(assets, INDEX, 1 << 20);
        Map<String,Object> doc = Json.obj(Json.parse(new String(index,StandardCharsets.UTF_8)), INDEX);
        Json.check(Json.integer(doc.get("version"), "version", 1, 1) == 1, "公共组件清单格式无效");
        String generation = checkedHash(doc.get("generation"));
        Map<String,Object> files = Json.obj(doc.get("files"), "files");
        Json.check(files.size() <= 256 && files.containsKey(TextureMod.FILE) && files.containsKey("upstream.json"), "公共组件文件清单不完整");
        Map<String,Entry> entries = new LinkedHashMap<>();
        int total = 0;
        for (Map.Entry<String,Object> row : files.entrySet()) {
            String path = row.getKey();
            Json.check(!INDEX.equals(path) && path.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*"),
                "公共组件文件路径无效：" + path);
            Map<String,Object> entry = Json.obj(row.getValue(), path);
            int bytes = (int)Json.integer(entry.get("bytes"), "bytes", 1, MAX_FILE);
            total += bytes;
            Json.check(total <= MAX_TOTAL, "公共组件总大小超限");
            entries.put(path, new Entry(bytes, checkedHash(entry.get("sha256"))));
        }
        return new BundledLibraries(assets, index, entries, generation);
    }

    boolean install(File shared) throws Exception {
        Path root = shared.toPath(), target = root.resolve(DIR);
        if (current(target)) return false;
        Files.createDirectories(root);
        Path stage = Files.createTempDirectory(root, ".gibox-default-libraries-");
        Path backup = stage.resolveSibling(stage.getFileName() + ".old");
        boolean moved = false;
        try {
            for (Map.Entry<String,Entry> row : entries.entrySet()) {
                Entry entry = row.getValue();
                byte[] bytes = readAsset(assets, row.getKey(), entry.bytes);
                Json.check(bytes.length == entry.bytes && entry.hash.equals(hash(bytes)), "公共组件校验失败：" + row.getKey());
                Path dest = stage.resolve(row.getKey());
                Files.createDirectories(dest.getParent());
                Files.write(dest, bytes);
            }
            Files.write(stage.resolve(INDEX), index);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(target, backup, StandardCopyOption.ATOMIC_MOVE);
                moved = true;
            }
            try { Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE); }
            catch (Exception failure) {
                if (moved) Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE);
                throw failure;
            }
            if (moved) deleteTree(backup);
            return true;
        } finally {
            deleteTree(stage);
        }
    }

    private boolean current(Path target) throws Exception {
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) return false;
        Path marker = target.resolve(INDEX);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) != index.length
            || !Arrays.equals(index, Files.readAllBytes(marker))) return false;
        for (Map.Entry<String,Entry> row : entries.entrySet()) {
            Path file = target.resolve(row.getKey());
            for (Path parent = file.getParent(); !parent.equals(target); parent = parent.getParent()) {
                if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) return false;
            }
            Entry entry = row.getValue();
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != entry.bytes
                || !entry.hash.equals(hash(Files.readAllBytes(file)))) return false;
        }
        return true;
    }

    private static String checkedHash(Object value) {
        String hash = Json.str(value, "SHA-256", 64);
        Json.check(hash.matches("[0-9a-f]{64}"), "公共组件 SHA-256 无效");
        return hash;
    }

    private static byte[] readAsset(Assets assets, String file, int limit) throws IOException {
        try (InputStream in = assets.open(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (count > limit - out.size()) throw new IOException("公共组件文件超过清单大小 " + file);
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    private static String hash(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder(64);
        for (byte b : digest) result.append(String.format(Locale.ROOT, "%02x", b & 255));
        return result.toString();
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) deleteTree(child);
            }
        }
        Files.deleteIfExists(path);
    }
}
