package com.gibox.tool;

import java.io.File;

/** All native entry points are implemented in app/src/main/cpp. */
public final class NativeBridge {
    private static volatile boolean loaded;
    private NativeBridge() {}
    public static synchronized void loadModule(String absoluteLibrary) {
        if (!loaded) { System.load(absoluteLibrary); loaded=true; }
    }
    private static synchronized void ensureLoaded() {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
    }
    private static volatile boolean noVertexPacker;
    static boolean hasVertexPacker() { return !noVertexPacker; }
    static int tryPackIndexed(byte[] positions, byte[] blends, byte[] texcoords, int texStride,
                              boolean flip, int limit, int[] order, int count, byte[] chunk, int offset) {
        if (noVertexPacker) return 0;
        try {
            if (!loaded) ensureLoaded();
            return packIndexedVertices(positions, blends, texcoords, texStride, flip, limit, order, count, chunk, offset);
        } catch (UnsatisfiedLinkError unavailable) {
            noVertexPacker = true;
            return 0;
        }
    }
    private static native int packIndexedVertices(byte[] positions, byte[] blends, byte[] texcoords, int texStride,
                                                  boolean flip, int limit, int[] order, int count, byte[] chunk, int offset);
    public static byte[] decodeTexture(byte[] image) {
        if (image.length >= 8 && image[0] == (byte)137 && image[1] == 80 && image[2] == 78 && image[3] == 71
            && image[4] == 13 && image[5] == 10 && image[6] == 26 && image[7] == 10) return decodePng(image);
        ensureLoaded();
        return decodeDds(image);
    }
    static byte[] decodeModelTexture(byte[] image, boolean linear, int colorSpace) {
        return decodeModelTexture(image, linear, colorSpace, 1024);
    }
    static byte[] decodeModelTexture(byte[] image, boolean linear, int colorSpace, int limit) {
        if (image.length < 4 || image[0] != 'D' || image[1] != 'D' || image[2] != 'S' || image[3] != ' ')
            return decodeTexture(image);
        ensureLoaded();
        if (limit != 1024) return decodeModelDdsLimited(image, linear, colorSpace, limit);
        return decodeModelDds(image, linear, colorSpace);
    }
    static synchronized byte[] compressedTexture(byte[] image) {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
        return packDdsBlocks(image);
    }
    // Single-owner model payload. Views (including slices) expire at encode or release.
    static long nativePixels(byte[] dds,boolean linear,int color,int limit,int capacity) {
        ensureLoaded();
        return createPixels(dds,linear,color,limit,capacity);
    }
    private static native long createPixels(byte[] dds,boolean linear,int color,int limit,int capacity);
    private static native java.nio.ByteBuffer viewPixels(long id);
    static java.nio.ByteBuffer pixelBuffer(long id) {
        return viewPixels(id).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    }
    static native void flipPixels(long id);
    static native byte[] encodePixels(long id,boolean linear,int role,int quality);
    static native void freePixels(long id);
    static byte[] gpuTexture(byte[] image,boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit,int quality) {
        // The native encoder serializes Vulkan access. Keep CPU preparation and repair independent.
        ensureLoaded();
        return encodeGpuTexture(image,dds,linear,color,role,flip,circle,aspect,fit,quality);
    }
    static synchronized byte[] graphicsShader(String root,String source,String bundled,String managed,String libraries,int stage) {
        System.loadLibrary("gibox_shader");
        if(managed!=null)return compileManagedGraphicsSpirv(root,source,bundled,managed,libraries,stage);
        return bundled==null&&libraries==null?compileGraphicsSpirv(root,source,stage):
            compileSharedGraphicsSpirv(root,source,bundled,libraries,stage);
    }
    private static native byte[] compileGraphicsSpirv(String root,String source,int stage);
    private static native byte[] compileSharedGraphicsSpirv(String root,String source,String bundled,String libraries,int stage);
    private static native byte[] compileManagedGraphicsSpirv(String root,String source,String bundled,String managed,String libraries,int stage);
    static synchronized String missingLibraries(File shared,File converted) {
        if (!loaded) { System.loadLibrary("gibox"); loaded=true; }
        return missingLibrarySymbols(shared.getAbsolutePath(),converted.getAbsolutePath());
    }
    private static native String missingLibrarySymbols(String shared,String converted);
    static byte[] decodePng(byte[] source) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeByteArray(source, 0, source.length, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || 8 + 4L * w * h > Integer.MAX_VALUE)
            throw new IllegalArgumentException("PNG 纹理尺寸无效");
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888;
        options.inScaled = false;
        // Genshin albedo alpha stores material data and is often zero. Premultiplication would erase its RGB.
        options.inPremultiplied = false;
        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (bitmap == null) throw new IllegalArgumentException("PNG 纹理解码失败");
        try {
            if (bitmap.getWidth() != w || bitmap.getHeight() != h) throw new IllegalArgumentException("PNG 纹理尺寸不一致");
            java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(8 + 4 * w * h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            out.putInt(w).putInt(h);
            // Android ARGB_8888 uses RGBA byte order on little-endian devices. Raw copy
            // is equivalent to getPixels only for unpremultiplied, tightly packed sRGB.
            if (bitmap.getConfig() == android.graphics.Bitmap.Config.ARGB_8888 && !bitmap.isPremultiplied()
                    && bitmap.getRowBytes() == w * 4 && bitmap.getColorSpace() != null && bitmap.getColorSpace().isSrgb()
                    && java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN) {
                bitmap.copyPixelsToBuffer(out);
            } else {
                int[] rows = new int[w * Math.min(32,h)];
                for (int y = 0; y < h; y += 32) {
                    int count = Math.min(32,h-y);
                    bitmap.getPixels(rows, 0, w, 0, y, w, count);
                    for (int i = 0; i < w * count; i++) {
                        int argb = rows[i];
                        out.putInt((argb & 0xff00ff00) | ((argb >>> 16) & 255) | ((argb & 255) << 16));
                    }
                }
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
    static boolean inputReady() { return loaded; }
    static native void inputKey(int code, boolean down);
    static native void inputWindow(int width, int height, int dpi, int left, int top, int right, int bottom);
    static native boolean inputMotion(float screenX, float screenY, float windowX, float windowY,
                                      boolean mouse, boolean visible, boolean requireHit);
    static native void inputReset();
    private static native byte[] decodeDds(byte[] dds);
    private static native byte[] decodeModelDds(byte[] dds, boolean linear, int colorSpace);
    private static native byte[] decodeModelDdsLimited(byte[] dds, boolean linear, int colorSpace, int limit);
    private static native byte[] packDdsBlocks(byte[] dds);
    private static native byte[] encodeGpuTexture(byte[] image,boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit,int quality);
}
