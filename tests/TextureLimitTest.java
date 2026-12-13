package com.gibox.tool;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;

/** A long, narrow image keeps this test small while exercising both material paths. */
public final class TextureLimitTest {
    static void verify(File root, String ext, int limit) throws Exception {
        String file = "diffuse." + ext;
        Files.write(new File(root, file).toPath(), new byte[]{1});
        File dest = new File(root, ext + limit);
        Map<String,Object> doc = Json.of("variables", Collections.emptyList(),
            "resources", Collections.singletonList(Json.of("name", "a", "file", file, "exists", true)),
            "rules", Collections.singletonList(Json.of("textures", Collections.singletonList(Json.of("role", "diffuse", "resource", "a")))));
        ModelConverter.TextureDecoder decoder = new ModelConverter.TextureDecoder() {
            public int modelTextureLimit() { return limit; }
            public byte[] decode(byte[] src) {
                return ByteBuffer.allocate(8 + 4*2048).order(ByteOrder.LITTLE_ENDIAN).putInt(2048).putInt(1).array();
            }
            public byte[] decodeModel(byte[] src, boolean linear, int color) {
                if (limit != 1024) throw new AssertionError("custom limit ignored");
                return decode(src);
            }
            public byte[] decodeMaterial(byte[] src, boolean linear, int color) {
                if (limit == 1024) throw new AssertionError("default decoder bypassed");
                return ByteBuffer.allocate(16 + 4*2048).order(ByteOrder.LITTLE_ENDIAN).putInt(2048).putInt(1).putInt(1).putInt(0).array();
            }
        };
        TextureMod.installDocument(root, 0, dest, new ModelConverter.Options(), decoder, new StringBuilder(), doc);
        if (new File(dest, "textures/0.rgba").length() != 4L * Math.min(2048, limit)) throw new AssertionError(file + limit);
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("texture-limit").toFile();
        try {
            for (int limit : new int[]{1024,2048,4096}) for (String ext : new String[]{"png","dds"}) verify(root, ext, limit);
        } finally { ModelConverter.remove(root); }
        System.out.println("Texture limit PASS");
    }
}
