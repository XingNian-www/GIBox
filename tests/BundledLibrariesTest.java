package com.gibox.tool;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class BundledLibrariesTest {
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static String sha(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            value.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return value.toString();
    }

    private static Map<String,byte[]> bundle(String version) throws Exception {
        Map<String,byte[]> files = new LinkedHashMap<>();
        files.put("texture.json", utf8(version));
        files.put("upstream.json", utf8("upstream"));
        files.put("shaders/0.spv", utf8("compiled " + version));
        Map<String,Object> entries = new LinkedHashMap<>();
        for (Map.Entry<String,byte[]> file : files.entrySet()) {
            entries.put(file.getKey(), Json.of("bytes", file.getValue().length, "sha256", sha(file.getValue())));
        }
        files.put("deploy.json", utf8(Json.write(Json.of("version", 1, "generation", sha(utf8(version)), "files", entries))));
        return files;
    }

    private static BundledLibraries read(Map<String,byte[]> files) throws Exception {
        return BundledLibraries.read(path -> {
            byte[] bytes = files.get(path);
            if (bytes == null) throw new IOException(path);
            return new ByteArrayInputStream(bytes);
        });
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        File temporary = Files.createTempDirectory("gibox-bundled-test-").toFile();
        try {
            File cn = new File(temporary, "cn"), global = new File(temporary, "global");
            File external = new File(cn, "Libraries/External.ini");
            Files.createDirectories(external.getParentFile().toPath());
            Files.write(external.toPath(), utf8("external"));
            BundledLibraries initial = read(bundle("v1"));
            check(initial.install(cn) && initial.install(global));
            check(!initial.install(cn) && !initial.install(global));

            File target = new File(cn, BundledLibraries.DIR);
            File shader = new File(target, "shaders/0.spv"), manifest = new File(target, "texture.json");
            Files.write(shader.toPath(), utf8("compiled v3"));
            check(initial.install(cn) && !initial.install(global));
            check("compiled v1".equals(new String(Files.readAllBytes(shader.toPath()), StandardCharsets.UTF_8)));

            Map<String,byte[]> invalid = bundle("v2");
            invalid.put("shaders/0.spv", utf8("compiled v3"));
            boolean rejected = false;
            try { read(invalid).install(cn); }
            catch (IllegalArgumentException expected) { rejected = true; }
            check(rejected && "v1".equals(new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8)));

            BundledLibraries updated = read(bundle("v2"));
            check(updated.install(cn) && updated.install(global));
            check(!updated.install(cn));
            check("v2".equals(new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8)));
            check("external".equals(new String(Files.readAllBytes(external.toPath()), StandardCharsets.UTF_8)));
        } finally {
            ModelConverter.remove(temporary);
        }
        System.out.println("Bundled GIMI libraries: PASS (two clients, unchanged skip, SHA-256 repair, rollback, external files preserved)");
    }
}
