package com.gibox.tool;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicLong;

/** Private, disposable cache of the decoder output, before normal-map processing or row flips.
 * The wrapped decoder must be deterministic and safe for concurrent calls. */
public final class TextureCache implements ModelConverter.TextureDecoder {
    private static final int VERSION = 2; // bump on changes to the native/PNG decoder
    private static final long MAX_BYTES = 512L << 20, RESERVE = 256L << 20;
    private static final int MAX_ENTRY = (86 << 20) + 16;
    private static final Object[] LOCKS = new Object[32];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object(); }
    private final File dir;
    private final ModelConverter.TextureDecoder decoder;
    private final boolean force;
    private final AtomicLong hits = new AtomicLong(), misses = new AtomicLong();
    private final AtomicLong gpuHits = new AtomicLong(), gpuMisses = new AtomicLong(), nanos = new AtomicLong();

    public TextureCache(File cacheDir, ModelConverter.TextureDecoder decoder, boolean force) {
        this.dir = cacheDir;
        this.decoder = decoder;
        this.force = force;
    }

    public String stats() {
        return "贴图缓存命中 " + hits.get() + "，实际解码 " + misses.get()
            + "，GPU 缓存命中 " + gpuHits.get() + "，GPU 编码 " + gpuMisses.get()
            + "，解码/编码线程累计 " + nanos.get()/1000000 + " ms";
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String fileName(byte[] key, String suffix) {
        String hex = "0123456789abcdef";
        StringBuilder name = new StringBuilder(64 + suffix.length());
        for (byte b : key) name.append(hex.charAt((b & 255) >>> 4)).append(hex.charAt(b & 15));
        return name.append(suffix).toString();
    }

    @Override public int modelTextureLimit() { return decoder.modelTextureLimit(); }
    @Override public byte[] decode(byte[] image) throws Exception {
        return cached(image,0,modelTextureLimit(),false,0);
    }
    @Override public byte[] decodeModel(byte[] image,boolean linear,int color) throws Exception {
        return cached(image,2,modelTextureLimit(),linear,color);
    }
    @Override public byte[] decodeMaterial(byte[] image,boolean linear,int color) throws Exception {
        return cached(image,3,modelTextureLimit(),linear,color);
    }
    @Override public byte[] packDdsBlocks(byte[] image) throws Exception {
        MessageDigest digest = sha();
        digest.update(ByteBuffer.allocate(8).putInt(VERSION).putInt(5).array());
        byte[] key = digest.digest(image);
        return cachedGpu(key, false, () -> decoder.packDdsBlocks(image));
    }
    @Override public byte[] encodeGpu(byte[] image,boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit) throws Exception {
        MessageDigest digest = sha();
        float normalizedAspect = aspect == 0.0f ? 0.0f : aspect;
        digest.update(ByteBuffer.allocate(40)
            .putInt(VERSION).putInt(4).putInt(dds ? 1 : 0).putInt(linear ? 1 : 0)
            .putInt(color).putInt(role).putInt(flip ? 1 : 0).putInt(circle ? 1 : 0)
            .putInt(Float.floatToIntBits(normalizedAspect)).putInt(fit).array());
        byte[] key = digest.digest(image);
        // Model mip-chain inputs (16-byte header) discard format==0 uncompressed RGBA fallbacks;
        // cache a compact 20-byte sentinel instead of writing 20+ MiB of redundant RGBA to disk.
        boolean modelFallbackSentinel = !dds && !flip && !circle && normalizedAspect == 0.0f && fit < 0 && image.length >= 16;
        if (modelFallbackSentinel) {
            ByteBuffer head = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
            int w = head.getInt(0), h = head.getInt(4);
            if (w > 0 && h > 0 && image.length == 8 + 4L * w * h) modelFallbackSentinel = false;
        }
        return cachedGpu(key, modelFallbackSentinel, () -> decoder.encodeGpu(image, dds, linear, color, role, flip, circle, aspect, fit));
    }
    @FunctionalInterface private interface Producer { byte[] get() throws Exception; }
    private byte[] cachedGpu(byte[] key, boolean fallbackSentinel, Producer producer) throws Exception {
        File entry = new File(dir, fileName(key, ".gpu"));
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force) {
                byte[] cached = load(entry, key, true);
                if (cached != null) {
                    gpuHits.incrementAndGet();
                    return cached.length == 20 && ByteBuffer.wrap(cached).order(ByteOrder.LITTLE_ENDIAN).getInt(16) == 0 ? null : cached;
                }
            }
            long start = System.nanoTime();
            byte[] raw = producer.get();
            nanos.addAndGet(System.nanoTime() - start);
            gpuMisses.incrementAndGet();
            if (raw != null && raw.length <= MAX_ENTRY && GpuTextures.validPayload(raw)) {
                if (fallbackSentinel && ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(16) == 0) {
                    store(entry, key, Arrays.copyOf(raw, 20));
                    return null;
                }
                store(entry, key, raw);
            }
            return raw;
        }
    }
    private byte[] cached(byte[] image,int kind,int maxSide,boolean linear,int color) throws Exception {
        MessageDigest digest = sha();
        digest.update(ByteBuffer.allocate(20).putInt(VERSION).putInt(kind).putInt(maxSide).putInt(linear?1:0).putInt(color).array());
        byte[] key = digest.digest(image);
        File entry = new File(dir, fileName(key, ".rgba"));
        // Coalesce duplicate inputs across filenames without serializing unrelated images.
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force) {
                byte[] cached = load(entry, key, false);
                if (cached != null) { hits.incrementAndGet(); return cached; }
            }
            long start = System.nanoTime();
            byte[] raw;
            if (kind==3) raw=decoder.decodeMaterial(image,linear,color);
            else if (kind==2) raw=decoder.decodeModel(image,linear,color);
            else raw=decoder.decode(image);
            nanos.addAndGet(System.nanoTime() - start);
            misses.incrementAndGet();
            if (valid(raw)) store(entry, key, raw);
            return raw;
        }
    }

    private static boolean valid(byte[] raw) {
        if (raw == null || raw.length < 8 || raw.length > MAX_ENTRY) return false;
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int w = b.getInt(), h = b.getInt();
        if(w<=0 || h<=0 || w>8192 || h>8192) return false;
        if(raw.length==8+4L*w*h) return true;
        if(raw.length<16) return false;
        int levels=b.getInt(),color=b.getInt();
        if(levels!=32-Integer.numberOfLeadingZeros(Math.max(w,h)) || color<0 || color>2) return false;
        long size=16;
        for(int i=0;i<levels;i++,w=Math.max(1,w/2),h=Math.max(1,h/2)) size+=4L*w*h;
        return raw.length==size;
    }

    private static byte[] checksum(byte[] key, byte[] raw) {
        MessageDigest digest = sha();
        digest.update(key);
        return digest.digest(raw);
    }

    private static byte[] load(File file, byte[] key, boolean gpu) {
        try {
            long length = file.length() - 32;
            long minLength = gpu ? 20 : 12;
            if (length < minLength || length > MAX_ENTRY) return null;
            try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                byte[] expected = new byte[32];
                in.readFully(expected);
                byte[] raw = new byte[(int)length];
                in.readFully(raw);
                boolean ok = gpu ? (GpuTextures.validPayload(raw) || (raw.length == 20 && ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(16) == 0)) : valid(raw);
                if (in.read() != -1 || !ok || !MessageDigest.isEqual(expected, checksum(key, raw))) return null;
                file.setLastModified(System.currentTimeMillis());
                return raw;
            }
        } catch (IOException | SecurityException ignored) { return null; }
    }

    private static void store(File entry, byte[] key, byte[] raw) {
        File dir = entry.getParentFile();
        File tmp = null;
        try {
            if ((!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) || dir.getUsableSpace() < RESERVE + raw.length) return;
            tmp = File.createTempFile("decode-", ".tmp", dir);
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(checksum(key, raw));
                out.write(raw);
            }
            synchronized (TextureCache.class) {
                trim(dir, tmp.length());
                Files.move(tmp.toPath(), entry.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                tmp = null;
            }
        } catch (IOException | SecurityException | UnsupportedOperationException ignored) {
            // Cache I/O must not prevent conversion, even when Android reclaims the directory.
        } finally {
            if (tmp != null) try { tmp.delete(); } catch (SecurityException ignored) {}
        }
    }

    private static void trim(File dir, long incoming) throws IOException {
        File[] files = dir.listFiles((parent, name) -> name.endsWith(".rgba") || name.endsWith(".gpu"));
        if (files == null) throw new IOException("cache unavailable");
        long total = incoming;
        for (File file : files) total += file.length();
        if (total <= MAX_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            long n = file.length();
            if (file.delete()) total -= n;
            if (total <= MAX_BYTES) return;
        }
        throw new IOException("cache full");
    }
}
