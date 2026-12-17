package com.gibox.tool;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Export the last trace written by VulkanControl. The media directory also
 * contains MODs and configuration. Never recursively archive it. */
final class PublicValidation {
    private PublicValidation() {}
    private static final Pattern PAYLOAD = Pattern.compile(
        "draws-[0-9]{1,3}\\.jsonl|native-(?:(?:vs|cs)-)?[0-9a-fA-F]{8}\\.spv");
    private static final int LIMIT = 80 * 1024 * 1024;

    // Only consume attested original draw ranges. No selected character table,
    // game offsets, author files or converted geometry are modified or copied.
    static final class Probe {
        final String model;
        final Set<String> draws = new LinkedHashSet<>();
        Probe(String model) { this.model = model; }

        String source(String template) {
            StringBuilder ini = new StringBuilder(template);
            int i = 0;
            for (String draw : draws) {
                ini.append("\n[TextureOverrideVerify").append(++i).append("]\n")
                    .append(draw).append("\nrun = CommandListCheck\n");
            }
            return ini.toString();
        }

        void write(String template, OutputStream output) throws IOException {
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                zip.putNextEntry(new ZipEntry("GIBox-Public-Test/Verify.ini"));
                zip.write(source(template).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    static Probe probe(File game) throws Exception {
        Map<String,Object> ctl = Json.obj(Json.read(new File(game, "control.json"), 8L << 20), "control");
        Path root = new File(game, "models").toPath();
        for (Object selected : Json.arr(ctl.get("selected"), "selected", 0, 4096)) {
            if (!(selected instanceof String)) continue;
            String name = (String)selected;
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") ||
                name.contains("\\") || name.indexOf('\0') >= 0) continue;
            Path folder = root.resolve(name), path = folder.resolve("model.json");
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
            Probe target = new Probe(name);
            try {
                Map<String,Object> model = Json.obj(Json.read(path.toFile(), 16L << 20), "model");
                for (Object part : Json.arr(model.get("parts"), "parts", 1, 512)) {
                    Object rows = Json.obj(part, "part").get("sourceDraws");
                    if (rows == null) continue;
                    for (Object row : Json.arr(rows, "sourceDraws", 0, 512)) {
                        Map<String,Object> values = Json.obj(row, "draw");
                        String ib = String.valueOf(values.get("ib")).toLowerCase(Locale.ROOT);
                        if (!ib.matches("[0-9a-f]{8}")) continue;
                        long first = Json.integer(values.get("first"), "first", 0, 0xffffffffL);
                        target.draws.add("hash = " + ib + "\nmatch_first_index = " + first);
                    }
                }
            } catch (IllegalArgumentException | IOException badModel) {
                continue;
            }
            if (!target.draws.isEmpty() && target.draws.size() <= 512) return target;
        }
        throw new IOException("请先启用一份含原始 IB 绘制记录的模型 MOD");
    }

    static File session(File game) throws IOException {
        Path root = new File(game, "public-validation").toPath();
        Path latest = root.resolve("latest.txt");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(latest, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("未找到验证记录，请开启公共组件验证并重启游戏");
        byte[] buf = new byte[64];
        int used = 0;
        try (InputStream input = Files.newInputStream(latest, LinkOption.NOFOLLOW_LINKS)) {
            while (used < buf.length) {
                int n = input.read(buf, used, buf.length - used);
                if (n < 0) break;
                used += n;
            }
        }
        String name = new String(buf, 0, used, StandardCharsets.US_ASCII);
        if (!name.matches("[0-9]{1,20}-[0-9]{1,20}")) throw new IOException("验证记录标识无效");
        Path dir = root.resolve(name);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(dir.resolve("session.json"), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(dir.resolve("events.json"), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("验证数据尚未就绪，请稍后再试");
        return dir.toFile();
    }

    private static List<String> payload(Path root, boolean modules) throws IOException {
        List<String> names = new ArrayList<>();
        if (!modules) {
            names.add("session.json");
            names.add("events.json");
        }
        List<String> matches = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> list = Files.newDirectoryStream(root)) {
            for (Path path : list) {
                String name = path.getFileName().toString();
                if (name.endsWith(".spv") != modules || !PAYLOAD.matcher(name).matches() ||
                    !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                matches.add(name);
                if (matches.size() > (modules ? 4160 : 160)) throw new IOException("验证文件过多");
            }
        }
        Collections.sort(matches);
        names.addAll(matches);
        return names;
    }

    static void export(File dir, OutputStream output) throws IOException {
        Path root = dir.toPath();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("验证目录已失效");
        int remaining = LIMIT;
        byte[] buffer = new byte[65536];
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
            zip.setLevel(Deflater.BEST_SPEED);
            // Draw chunks rotate atomically. Each referenced module is already
            // published before its draw chunk, so list the modules *after*
            // copying all chunks, including when the game is still running.
            for (int pass = 0; pass < 2; ++pass) for (String name : payload(root, pass == 1)) {
                Path path = root.resolve(name);
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("验证文件发生变化，请重试");
                try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    zip.putNextEntry(new ZipEntry(name));
                    for (int n; (n = input.read(buffer)) != -1;) {
                        if (n > remaining) throw new IOException("验证包超出容量限制");
                        zip.write(buffer, 0, n);
                        remaining -= n;
                    }
                    zip.closeEntry();
                }
            }
        }
    }
}
