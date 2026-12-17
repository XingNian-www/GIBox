package com.gibox.tool;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class PublicValidationTest {
    static void invalid(Path game) throws Exception {
        try {
            PublicValidation.session(game.toFile());
            throw new AssertionError("Missing or invalid validation session accepted");
        } catch (IOException expected) {}
    }
    private static void checkProbe(Path game, Path template) throws Exception {
        Files.write(game.resolve("control.json"),
            "{\"selected\":[\"../outside\",\"ui-only\",\"active\",\"different\"]}".getBytes(StandardCharsets.UTF_8));
        Path active = Files.createDirectories(game.resolve("models/active"));
        Files.write(active.resolve("model.json"), ("{\"parts\":[{\"sourceDraws\":[" +
            "{\"ib\":\"01234abc\",\"first\":0},{\"ib\":\"01234ABC\",\"first\":0}," +
            "{\"ib\":\"01234abc\",\"first\":36},{\"ib\":\"not-a-hash\",\"first\":42}]}]}").getBytes(StandardCharsets.UTF_8));
        PublicValidation.Probe probe = PublicValidation.probe(game.toFile());
        if (!probe.model.equals("active") || probe.draws.size()!=2) throw new AssertionError(probe.draws);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        probe.write(new String(Files.readAllBytes(template),StandardCharsets.UTF_8),bytes);
        Path source = Files.createDirectory(game.resolve("GIBox-Public-Test"));
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            if (!zip.getNextEntry().getName().equals("GIBox-Public-Test/Verify.ini")) throw new AssertionError();
            Files.copy(zip,source.resolve("Verify.ini"));
            if (zip.getNextEntry()!=null) throw new AssertionError("unexpected extra files");
        }
        Path dest=game.resolve("models");
        for (boolean logic : new boolean[]{true,false}) {
            Importer.Result imported=Importer.convertAuto(source.toFile(),dest.toFile(),game.resolve("skeletons").toFile(),
                input->{throw new AssertionError("no replacement texture");},new StringBuilder(),logic);
            Path ini=imported.model.toPath().resolve("source.ini");
            String actual=new String(Files.readAllBytes(ini),StandardCharsets.UTF_8);
            if (!actual.contains("match_first_index = 36")||!actual.contains("CommandList\\global\\offset\\OffsetFace")||
                !actual.contains("$\\global\\tracking\\climbing")||!actual.contains("$\\global\\HealthBar\\HPActive = 1"))
                throw new AssertionError(actual);
        }
        System.out.println("Public diagnostic MOD: PASS (scoped source draws, deduplication and both importer modes)");
    }
    // Rotate a draw chunk while export is in progress, publishing its module
    // first just as the control worker does. The ZIP must include both.
    private static void liveExport(Path dir) throws Exception {
        byte[] noise = new byte[131072];
        new java.util.Random(7).nextBytes(noise);
        Files.write(dir.resolve("draws-0.jsonl"),noise);
        String module = "native-1100aa21.spv";
        byte[] ref = module.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream() {
            boolean published;
            @Override public void write(byte[] data, int off, int count) {
                if (!published) {
                    try {
                        Files.write(dir.resolve(module),ref);
                        Files.write(dir.resolve("draws-141.jsonl"),ref);
                    } catch (IOException e) { throw new AssertionError(e); }
                    published = true;
                }
                super.write(data,off,count);
            }
        };
        PublicValidation.export(dir.toFile(),bytes);
        boolean draw=false,code=false;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            for (ZipEntry e; (e=zip.getNextEntry())!=null;) {
                if (e.getName().equals(module)) code=true;
                if (e.getName().equals("draws-141.jsonl")) {
                    for (byte b:ref) if(zip.read()!=b) throw new AssertionError("expected updated draw");
                    draw=true;
                }
            }
        }
        if (!draw||!code) throw new AssertionError("missing live export dependency");
    }
    public static void main(String[] args) throws Exception {
        // An atomic replacement on Android shared storage can return fresh
        // bytes with the old entry's modification time (or the reverse).
        long now = 1_800_000_000_000L;
        if (!Control.recentStatus(now - 300, now - 287_607, now)
                || Control.recentStatus(now - 15_000, now, now)
                || Control.recentStatus(now + 1, now, now)
                || !Control.recentStatus(0, now - 14_999, now)
                || Control.recentStatus(0, now - 15_000, now))
            throw new AssertionError("Vulkan key status heartbeat freshness");
        Path game = Files.createTempDirectory("audit-");
        Path root = Files.createDirectory(game.resolve("public-validation"));
        Path latest = root.resolve("latest.txt");
        Path dir = Files.createDirectory(root.resolve("123-45"));
        try {
            for (String name : Arrays.asList("status.json", "vulkan-status.json")) {
                Path status = game.resolve(name);
                Files.write(status, ("{\"writtenAtMs\":" + (now - 100) + "}").getBytes(StandardCharsets.UTF_8));
                Files.setLastModifiedTime(status, java.nio.file.attribute.FileTime.fromMillis(now - 120_000));
                if (!Control.hasRecentHeartbeat(game.toFile(), now)) throw new AssertionError("stale mtime " + name);
                for (String value : Arrays.asList("{}", "{", "{\"writtenAtMs\":" + (now - 15_000) + "}",
                        "{\"writtenAtMs\":" + (now + 1) + "}")) {
                    Files.write(status, value.getBytes(StandardCharsets.UTF_8));
                    Files.setLastModifiedTime(status, java.nio.file.attribute.FileTime.fromMillis(now));
                    if (Control.hasRecentHeartbeat(game.toFile(), now)) throw new AssertionError("fresh mtime " + name);
                }
            }
            checkProbe(game,java.nio.file.Paths.get("app/src/main/assets/validation/public.ini"));
            invalid(game);
            Files.write(latest, "../123-45".getBytes(StandardCharsets.US_ASCII));
            invalid(game);
            Files.write(latest, "123-45".getBytes(StandardCharsets.US_ASCII));
            invalid(game);
            List<String> expected = Arrays.asList("session.json","events.json","draws-0.jsonl","draws-141.jsonl",
                "native-aa100faa.spv","native-cs-11111111.spv","native-vs-00000000.spv");
            for (String name : expected) Files.write(dir.resolve(name),name.getBytes(StandardCharsets.UTF_8));
            for (String name : Arrays.asList("control.json","draws-0.jsonl.tmp","native-bad.spv","content.zip"))
                Files.write(dir.resolve(name),new byte[]{1});
            Files.createSymbolicLink(dir.resolve("draws-3.jsonl"),dir.resolve("control.json"));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            PublicValidation.export(PublicValidation.session(game.toFile()), output);
            List<String> names = new ArrayList<>();
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))) {
                for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                    names.add(e.getName());
                    for (byte b : e.getName().getBytes(StandardCharsets.UTF_8))
                        if (zip.read()!=b) throw new AssertionError(e.getName());
                    if (zip.read()!=-1) throw new AssertionError();
                }
            }
            if (!names.equals(expected)) throw new AssertionError(names);
            liveExport(dir);
            Files.delete(dir.resolve("events.json"));
            Files.createSymbolicLink(dir.resolve("events.json"),dir.resolve("control.json"));
            invalid(game);
            System.out.println("Public validation export: PASS (session, bounded payload, symlinks, unrelated files)");
        } finally {
            try (java.util.stream.Stream<Path> paths=Files.walk(game)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p->p.toFile().delete());
            }
        }
    }
}
