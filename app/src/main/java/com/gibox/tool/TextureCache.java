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
    private static final int ENCODER_VERSION = 4; // invalidate ASTC and fallback decisions only
    private static final long MAX_BYTES = 512L << 20, RESERVE = 256L << 20;
    private static final int MAX_ENTRY = (86 << 20) + 16;
    private static final Object[] LOCKS = new Object[32];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object(); }
    private final File dir;
    private final ModelConverter.TextureDecoder decoder;
    private final boolean force;
    private final AtomicLong hits = new AtomicLong(), misses = new AtomicLong();
    private final AtomicLong gpuHits = new AtomicLong(), fallbackHits = new AtomicLong(), packHits = new AtomicLong();
    private final AtomicLong encodes = new AtomicLong(), astc = new AtomicLong(), rgba = new AtomicLong();
    private final AtomicLong packs = new AtomicLong(), bc = new AtomicLong();
    private final AtomicLong decodeNs = new AtomicLong(), encodeNs = new AtomicLong(), packNs = new AtomicLong();
    private final AtomicLong readNs = new AtomicLong(), writeNs = new AtomicLong(), keyNs = new AtomicLong();
    private final AtomicLong ddsNs = new AtomicLong(), ddsCount = new AtomicLong();

    public TextureCache(File cacheDir, ModelConverter.TextureDecoder decoder, boolean force) {
        this.dir = cacheDir;
        this.decoder = decoder;
        this.force = force;
    }

    public String stats() {
        return "贴图缓存命中 " + hits.get() + "，实际解码 " + misses.get()
            + "，GPU 缓存命中 " + gpuHits.get() + "（含模型回退 " + fallbackHits.get() + "）"
            + "，编码调用 " + encodes.get() + "（产出 ASTC " + astc.get() + "，RGBA " + rgba.get()
            + "，无结果 " + (encodes.get()-astc.get()-rgba.get()) + "）"
            + "，BC 缓存命中 " + packHits.get() + "，打包成功/调用 " + bc.get() + "/" + packs.get()
            + "\n贴图线程累计耗时（ms）：解码 " + decodeNs.get()/1000000 + "，编码 " + encodeNs.get()/1000000
            + "，BC 打包 " + packNs.get()/1000000 + "，缓存键 " + keyNs.get()/1000000
            + "，缓存读 " + readNs.get()/1000000 + "，缓存写 " + writeNs.get()/1000000
            + "\n解码明细：DDS " + ddsCount.get() + " 张 " + ddsNs.get()/1000000 + " ms，PNG 等 "
            + (misses.get()-ddsCount.get()) + " 张 " + (decodeNs.get()-ddsNs.get())/1000000 + " ms";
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

    @Override public int astcQuality() { return decoder.astcQuality(); }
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
        byte[] key = key(ByteBuffer.allocate(8).putInt(VERSION).putInt(5),image);
        return cachedGpu(key, true, false, () -> decoder.packDdsBlocks(image));
    }
    @Override public byte[] encodeGpu(byte[] image,boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit) throws Exception {
        float normalizedAspect = aspect == 0.0f ? 0.0f : aspect;
        byte[] key = key(ByteBuffer.allocate(48)
            .putInt(VERSION).putInt(4).putInt(dds ? 1 : 0).putInt(linear ? 1 : 0)
            .putInt(color).putInt(role).putInt(flip ? 1 : 0).putInt(circle ? 1 : 0)
            .putInt(Float.floatToIntBits(normalizedAspect)).putInt(fit).putInt(ENCODER_VERSION).putInt(astcQuality()),image);
        boolean model = !dds && !flip && !circle && normalizedAspect == 0.0f && fit == -1 && isModelChain(image);
        return cachedGpu(key, false, model, () -> decoder.encodeGpu(image, dds, linear, color, role, flip, circle, aspect, fit));
    }
    private static boolean isModelChain(byte[] image) {
        if (image.length < 16) return false;
        ByteBuffer head = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        int w = head.getInt(), h = head.getInt(), levels = head.getInt();
        return w > 0 && w <= 4096 && h > 0 && h <= 4096 && levels > 0 &&
            levels <= 32-Integer.numberOfLeadingZeros(Math.max(w,h)) && image.length == 16+GpuTextures.bytes(w,h,levels,0);
    }
    private byte[] key(ByteBuffer prefix,byte[] image) {
        long start = System.nanoTime();
        MessageDigest digest = sha();
        digest.update(prefix.array());
        byte[] result = digest.digest(image);
        keyNs.addAndGet(System.nanoTime()-start);
        return result;
    }
    @FunctionalInterface private interface Producer { byte[] get() throws Exception; }
    private byte[] cachedGpu(byte[] key, boolean pack, boolean model, Producer producer) throws Exception {
        File entry = new File(dir, fileName(key, ".gpu"));
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force) {
                byte[] cached = load(entry, key, true, model);
                if (cached != null) {
                    (pack ? packHits : gpuHits).incrementAndGet();
                    if (model && cached.length == 20) { fallbackHits.incrementAndGet(); return null; }
                    return cached;
                }
            }
            long start = System.nanoTime();
            byte[] raw;
            try { raw = producer.get(); }
            finally {
                (pack ? packNs : encodeNs).addAndGet(System.nanoTime()-start);
                (pack ? packs : encodes).incrementAndGet();
            }
            if (raw == null) return null; // transient unavailability is never cached
            if (model && sentinel(raw)) {
                rgba.incrementAndGet();
                store(entry,key,raw);
                return null;
            }
            if (!GpuTextures.validPayload(raw)) return raw;
            int format = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(16);
            if (pack) bc.incrementAndGet();
            else if (format == 9 || format == 10) astc.incrementAndGet();
            else if (format == 0) {
                rgba.incrementAndGet();
                if (model) { // older decoders return the complete RGBA payload
                    store(entry,key,Arrays.copyOf(raw,20));
                    return null;
                }
            }
            if (raw.length <= MAX_ENTRY) store(entry, key, raw);
            return raw;
        }
    }
    private byte[] cached(byte[] image,int kind,int maxSide,boolean linear,int color) throws Exception {
        byte[] key = key(ByteBuffer.allocate(20).putInt(VERSION).putInt(kind).putInt(maxSide).putInt(linear?1:0).putInt(color),image);
        File entry = new File(dir, fileName(key, ".rgba"));
        // Coalesce duplicate inputs across filenames without serializing unrelated images.
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force) {
                byte[] cached = load(entry, key, false, false);
                if (cached != null) { hits.incrementAndGet(); return cached; }
            }
            long start = System.nanoTime();
            byte[] raw;
            if (kind==3) raw=decoder.decodeMaterial(image,linear,color);
            else if (kind==2) raw=decoder.decodeModel(image,linear,color);
            else raw=decoder.decode(image);
            long elapsed = System.nanoTime() - start;
            decodeNs.addAndGet(elapsed);
            if (image.length >= 4 && image[0]=='D' && image[1]=='D' && image[2]=='S' && image[3]==' ') {
                ddsNs.addAndGet(elapsed);
                ddsCount.incrementAndGet();
            }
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

    private static boolean sentinel(byte[] raw) {
        if (raw.length != 20) return false;
        ByteBuffer header = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int w=header.getInt(), h=header.getInt(), levels=header.getInt(), color=header.getInt();
        return header.getInt()==0 && w>0 && h>0 && w<=4096 && h<=4096 && color>=0 && color<=2 &&
            levels>0 && levels<=32-Integer.numberOfLeadingZeros(Math.max(w,h));
    }
    private byte[] load(File file, byte[] key, boolean gpu, boolean model) {
        long start = System.nanoTime();
        try {
            long length = file.length() - 32;
            long minLength = gpu ? 20 : 12;
            if (length < minLength || length > MAX_ENTRY) return null;
            try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                byte[] expected = new byte[32];
                in.readFully(expected);
                byte[] raw = new byte[(int)length];
                in.readFully(raw);
                boolean ok = gpu ? (GpuTextures.validPayload(raw) || (model && sentinel(raw))) : valid(raw);
                if (in.read() != -1 || !ok || !MessageDigest.isEqual(expected, checksum(key, raw))) return null;
                file.setLastModified(System.currentTimeMillis());
                return raw;
            }
        } catch (IOException | SecurityException ignored) { return null; }
        finally { readNs.addAndGet(System.nanoTime()-start); }
    }

    private void store(File entry, byte[] key, byte[] raw) {
        long start = System.nanoTime();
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
            writeNs.addAndGet(System.nanoTime()-start);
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
