package com.gibox.tool;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntToLongFunction;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/** Private, disposable cache of the decoder output, before normal-map processing or row flips.
 * The wrapped decoder must be deterministic and safe for concurrent calls. */
public final class TextureCache implements ModelConverter.TextureDecoder {
    private static final int VERSION = 2; // bump on changes to the native/PNG decoder
    private static final int ENCODER_VERSION = 4; // invalidate ASTC and fallback decisions only
    private static final int MAX_ENTRY = (86 << 20) + 16;
    private static final Object[] LOCKS = new Object[32];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object(); }
    private final TextureDiskStore disk;
    private final ModelConverter.TextureDecoder decoder;
    private final boolean force;
    private final AtomicLong hits = new AtomicLong(), misses = new AtomicLong();
    private final AtomicLong gpuHits = new AtomicLong(), fallbackHits = new AtomicLong(), packHits = new AtomicLong();
    private final AtomicLong encodes = new AtomicLong(), astc = new AtomicLong(), rgba = new AtomicLong();
    private final AtomicLong packs = new AtomicLong(), bc = new AtomicLong();
    private final AtomicLong decodeNs = new AtomicLong(), encodeNs = new AtomicLong(), packNs = new AtomicLong();
    private final AtomicLong readNs = new AtomicLong(), writeNs = new AtomicLong(), keyNs = new AtomicLong();
    private final AtomicLong ddsNs = new AtomicLong(), ddsCount = new AtomicLong();
    private final AtomicLong directHits = new AtomicLong(), directDecoded = new AtomicLong(), directFallback = new AtomicLong();

    public TextureCache(File cacheDir, ModelConverter.TextureDecoder decoder, boolean force) {
        this.disk = TextureDiskStore.get(cacheDir);
        this.decoder = decoder;
        this.force = force;
    }

    public static void configure(File dir,int mib) { TextureDiskStore.get(dir).configure(mib); }
    public static long usage(File dir) { return TextureDiskStore.get(dir).usage(); }
    public static long clear(File dir) { return TextureDiskStore.get(dir).clear(); }
    public static long budget(File dir) { return TextureDiskStore.get(dir).budget(); }
    ModelConverter.TextureDecoder underlying(){return decoder;}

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
            + (misses.get()-ddsCount.get()) + " 张 " + (decodeNs.get()-ddsNs.get())/1000000 + " ms"
            + "\n直接缓冲区：命中 " + directHits.get() + "，解码 " + directDecoded.get() + "，回退 " + directFallback.get();
    }

    // SHA-256 creation is expensive per texture and every call resets the digest after use.
    private static final ThreadLocal<MessageDigest> SHA = ThreadLocal.withInitial(() -> {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    });
    private static MessageDigest sha() {
        MessageDigest digest = SHA.get();
        digest.reset();
        return digest;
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
        byte[] key = key(gpuPrefix(dds,linear,color,role,flip,circle,normalizedAspect,fit),image);
        boolean model = !dds && !flip && !circle && normalizedAspect == 0.0f && fit == -1 && isModelChain(ByteBuffer.wrap(image));
        return cachedGpu(key, false, model, () -> decoder.encodeGpu(image, dds, linear, color, role, flip, circle, aspect, fit));
    }
    private ByteBuffer gpuPrefix(boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit) {
        return ByteBuffer.allocate(48)
            .putInt(VERSION).putInt(4).putInt(dds ? 1 : 0).putInt(linear ? 1 : 0)
            .putInt(color).putInt(role).putInt(flip ? 1 : 0).putInt(circle ? 1 : 0)
            .putInt(Float.floatToIntBits(aspect)).putInt(fit).putInt(ENCODER_VERSION).putInt(astcQuality());
    }
    byte[] directEncode(ByteBuffer pixels,boolean linear,int color,int role,Callable<byte[]> encode) throws Exception {
        byte[] key=null;
        if(disk.enabled()) {
            long start=System.nanoTime();
            key=checksum(gpuPrefix(false,linear,color,role,false,false,0f,-1).array(),pixels);
            keyNs.addAndGet(System.nanoTime()-start);
        }
        return cachedGpu(key,false,isModelChain(pixels),encode::call);
    }
    private static boolean isModelChain(ByteBuffer image) {
        if (image.remaining() < 16) return false;
        ByteBuffer head = image.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int w = head.getInt(), h = head.getInt(), levels = head.getInt();
        return w > 0 && w <= 4096 && h > 0 && h <= 4096 && levels > 0 &&
            levels <= 32-Integer.numberOfLeadingZeros(Math.max(w,h)) && image.remaining() == 16+GpuTextures.bytes(w,h,levels,0);
    }
    private byte[] key(ByteBuffer prefix,byte[] image) {
        if (!disk.enabled()) return null;
        long start = System.nanoTime();
        MessageDigest digest = sha();
        digest.update(prefix.array());
        byte[] result = digest.digest(image);
        keyNs.addAndGet(System.nanoTime()-start);
        return result;
    }
    @FunctionalInterface private interface Producer { byte[] get() throws Exception; }
    private byte[] cachedGpu(byte[] key, boolean pack, boolean model, Producer producer) throws Exception {
        if (key == null) return produceGpu(null,null,pack,model,producer);
        File entry = new File(disk.dir, fileName(key, ".gpu"));
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force && disk.enabled()) {
                byte[] cached = load(entry, key, true, model);
                if (cached != null) {
                    (pack ? packHits : gpuHits).incrementAndGet();
                    if (model && cached.length == 20) { fallbackHits.incrementAndGet(); return null; }
                    return cached;
                }
            }
            return produceGpu(entry,key,pack,model,producer);
        }
    }
    private byte[] produceGpu(File entry,byte[] key,boolean pack,boolean model,Producer producer) throws Exception {
            long ticket = disk.ticket();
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
                store(entry,key,raw,ticket);
                return null;
            }
            if (!GpuTextures.validPayload(raw)) return raw;
            int format = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(16);
            if (pack) bc.incrementAndGet();
            else if (format == 9 || format == 10) astc.incrementAndGet();
            else if (format == 0) {
                rgba.incrementAndGet();
                if (model) { // older decoders return the complete RGBA payload
                    store(entry,key,Arrays.copyOf(raw,20),ticket);
                    return null;
                }
            }
            if (raw.length <= MAX_ENTRY) store(entry, key, raw,ticket);
            return raw;
    }
    private byte[] pixelKey(byte[] image,int kind,int maxSide,boolean linear,int color) {
        return key(ByteBuffer.allocate(20).putInt(VERSION).putInt(kind).putInt(maxSide).putInt(linear?1:0).putInt(color),image);
    }
    private byte[] cached(byte[] image,int kind,int maxSide,boolean linear,int color) throws Exception {
        byte[] key = pixelKey(image,kind,maxSide,linear,color);
        if (key == null) return producePixels(null,null,image,kind,linear,color);
        File entry = new File(disk.dir, fileName(key, ".rgba"));
        // Coalesce duplicate inputs across filenames without serializing unrelated images.
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force && disk.enabled()) {
                byte[] cached = load(entry, key, false, false);
                if (cached != null) { hits.incrementAndGet(); return cached; }
            }
            return producePixels(entry,key,image,kind,linear,color);
        }
    }
    private byte[] producePixels(File entry,byte[] key,byte[] image,int kind,boolean linear,int color) throws Exception {
            long ticket = disk.ticket();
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
            if (valid(raw)) store(entry, key, raw,ticket);
            return raw;
    }

    // A nonzero returned handle belongs to the caller. The cache only borrows its view
    // until the synchronous read/write completes, before any in-place row flips.
    long directDecode(byte[] dds,boolean linear,int color,int limit,IntToLongFunction allocate,
                      LongFunction<ByteBuffer> buffer,LongConsumer release,LongSupplier decode) throws Exception {
        byte[] key=pixelKey(dds,limit==1024?2:3,limit,linear,color);
        long result;
        if(key==null)result=produceDirect(null,null,limit,buffer,release,decode);
        else {
            File entry=new File(disk.dir,fileName(key,".rgba"));
            synchronized(LOCKS[key[0] & (LOCKS.length-1)]) {
                if(!force && disk.enabled()) {
                    long handle=loadDirect(entry,key,limit,allocate,buffer,release);
                    if(handle!=0){hits.incrementAndGet();directHits.incrementAndGet();return handle;}
                }
                result=produceDirect(entry,key,limit,buffer,release,decode);
            }
        }
        if(result==0)directFallback.incrementAndGet();
        return result;
    }
    private static boolean validDirect(ByteBuffer pixels,int limit) {
        if(pixels==null||!pixels.isDirect()||pixels.remaining()<20||pixels.remaining()>MAX_ENTRY)return false;
        ByteBuffer b=pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int w=b.getInt(), h=b.getInt(), levels=b.getInt(), color=b.getInt();
        return w>0&&h>0&&w<=limit&&h<=limit&&w<=4096&&h<=4096&&color>=0&&color<=2&&
            levels==32-Integer.numberOfLeadingZeros(Math.max(w,h))&&pixels.remaining()==16+GpuTextures.bytes(w,h,levels,0);
    }
    private long loadDirect(File file,byte[] key,int limit,IntToLongFunction allocate,
                            LongFunction<ByteBuffer> buffer,LongConsumer release) {
        long start=System.nanoTime(),handle=0;
        try {
            if(Files.isSymbolicLink(disk.dir.toPath())||!Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))return 0;
            long length=file.length()-32;
            if(length<20||length>MAX_ENTRY||length>16+GpuTextures.bytes(limit,limit,32-Integer.numberOfLeadingZeros(limit),0))return 0;
            try(FileInputStream input=new FileInputStream(file)) {
                byte[] expected=new byte[32];
                new DataInputStream(input).readFully(expected);
                handle=allocate.applyAsLong((int)length);
                if(handle==0)return 0;
                ByteBuffer pixels=buffer.apply(handle);
                if(pixels==null||!pixels.isDirect()||pixels.isReadOnly()||pixels.remaining()!=length)return 0;
                FileChannel channel=input.getChannel();
                ByteBuffer dst=pixels.duplicate();
                while(dst.hasRemaining())if(channel.read(dst)<=0)return 0;
                if(input.read()!=-1||!validDirect(pixels,limit)||!MessageDigest.isEqual(expected,checksum(key,pixels)))return 0;
            }
            disk.touched(file,length+32);
            long result=handle;handle=0;return result;
        }catch(IOException | SecurityException | UnsupportedOperationException ignored){return 0;}
        finally {
            readNs.addAndGet(System.nanoTime()-start);
            if(handle!=0)release.accept(handle);
        }
    }
    private long produceDirect(File entry,byte[] key,int limit,LongFunction<ByteBuffer> buffer,
                               LongConsumer release,LongSupplier decode) {
        long ticket=disk.ticket(),start=System.nanoTime();
        long handle=decode.getAsLong();
        if(handle==0)return 0;
        try {
            long elapsed=System.nanoTime()-start;
            ByteBuffer pixels=buffer.apply(handle);
            if(!validDirect(pixels,limit))return 0;
            misses.incrementAndGet();directDecoded.incrementAndGet();ddsCount.incrementAndGet();
            ddsNs.addAndGet(elapsed);decodeNs.addAndGet(elapsed);
            if(key!=null&&disk.enabled()) {
                start=System.nanoTime();
                try {disk.store(entry,checksum(key,pixels),pixels,ticket);}
                catch(SecurityException | UnsupportedOperationException ignored) { /* Optional cache. */ }
                finally {writeNs.addAndGet(System.nanoTime()-start);}
            }
            long result=handle;handle=0;return result;
        }finally {if(handle!=0)release.accept(handle);}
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

    private static byte[] checksum(byte[] key,ByteBuffer pixels) {
        MessageDigest digest=sha();
        digest.update(key);
        digest.update(pixels.duplicate());
        return digest.digest();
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
            if (Files.isSymbolicLink(disk.dir.toPath()) || !Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS)) return null;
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
                disk.touched(file,length+32);
                return raw;
            }
        } catch (IOException | SecurityException ignored) { return null; }
        finally { readNs.addAndGet(System.nanoTime()-start); }
    }

    private void store(File entry, byte[] key, byte[] raw,long ticket) {
        if (key == null || !disk.enabled()) return;
        long start = System.nanoTime();
        try {
            disk.store(entry,checksum(key,raw),raw,ticket);
        } catch (SecurityException | UnsupportedOperationException ignored) {
            // Cache I/O must not prevent conversion, even when Android reclaims the directory.
        } finally {
            writeNs.addAndGet(System.nanoTime()-start);
        }
    }
}
