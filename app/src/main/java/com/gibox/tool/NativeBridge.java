package com.gibox.tool;

/** All native entry points are implemented in app/src/main/cpp. */
public final class NativeBridge {
    private static boolean loaded;
    private NativeBridge() {}
    public static synchronized void loadModule(String absoluteLibrary) {
        if (!loaded) { System.load(absoluteLibrary); loaded=true; }
    }
    private static synchronized void ensureLoaded() {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
    }
    public static byte[] decodeTexture(byte[] image) {
        return decodeTexture(image, 2048);
    }
    public static byte[] decodeTexture(byte[] image, int maxSide) {
        int limit = Math.max(64, Math.min(4096, maxSide));
        if (image.length >= 8 && image[0] == (byte)137 && image[1] == 80 && image[2] == 78 && image[3] == 71
            && image[4] == 13 && image[5] == 10 && image[6] == 26 && image[7] == 10) return decodePng(image, limit);
        // Decoder state is local to each JNI call; only serialize loading the library.
        ensureLoaded();
        return decodeDdsSized(image, limit);
    }
    static byte[] decodePng(byte[] source) { return decodePng(source, 4096); }
    static byte[] decodePng(byte[] source, int maxSide) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeByteArray(source, 0, source.length, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || 8 + 4L * w * h > Integer.MAX_VALUE)
            throw new IllegalArgumentException("PNG 纹理尺寸无效");
        int sample = 1;
        while ((w / (sample * 2)) >= maxSide && (h / (sample * 2)) >= maxSide) sample *= 2;
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888;
        options.inScaled = false;
        options.inSampleSize = sample;
        // Genshin albedo alpha stores material data and is often zero. Premultiplication would erase its RGB.
        options.inPremultiplied = false;
        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (bitmap == null) throw new IllegalArgumentException("PNG 纹理解码失败");
        try {
            int dw = bitmap.getWidth(), dh = bitmap.getHeight();
            if (dw <= 0 || dh <= 0 || dw > 8192 || dh > 8192) throw new IllegalArgumentException("PNG 纹理尺寸无效");
            java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(8 + 4 * dw * dh).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            out.putInt(dw).putInt(dh); int[] row = new int[dw];
            for (int y = 0; y < dh; y++) {
                bitmap.getPixels(row, 0, dw, 0, y, dw, 1);
                for (int argb : row) out.put((byte)(argb >>> 16)).put((byte)(argb >>> 8)).put((byte)argb).put((byte)(argb >>> 24));
            }
            return out.array();
        } finally { bitmap.recycle(); }
    }
    /** The logic core's rehearsal of a Present program (app/src/main/cpp/logic_import.hpp): a JSON request, a JSON reply. */
    public static synchronized String rehearse(String request) {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
        return new String(rehearseUtf8(request.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8);
    }
    private static native byte[] rehearseUtf8(byte[] request);
    /** The logic core as the converter's 3DMigoto backend: what the INI draws for one assignment (logic_import.hpp drawsJson). */
    public static synchronized String draws(String request) {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
        return new String(drawsUtf8(request.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8);
    }
    private static native byte[] drawsUtf8(byte[] request);
    /** Execute a mod's 2D menu ([Present] + [CustomShader*]) through the 3DMigoto logic core (logic_import.hpp menu2dJson). */
    public static synchronized String menu2d(String request) {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
        return new String(menu2dUtf8(request.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8);
    }
    private static native byte[] menu2dUtf8(byte[] request);
    public static native void start(String packageName,String privateDir,byte[] synthesisIcon);
    private static native byte[] decodeDds(byte[] dds);
    private static native byte[] decodeDdsSized(byte[] dds, int maxSide);
}
