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
public final class TextureCache implements ModelConverter.SizedTextureDecoder {
    private static final int VERSION = 1; // bump on changes to the native/PNG decoder
    private static final long MAX_BYTES = 512L << 20, RESERVE = 256L << 20;
    private static final int MAX_ENTRY = (64 << 20) + 8;
    private static final Object[] LOCKS = new Object[32];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object(); }
    private final File dir;
    private final ModelConverter.SizedTextureDecoder decoder;
    private final boolean force;
    private final AtomicLong hits = new AtomicLong(), misses = new AtomicLong(), nanos = new AtomicLong();

    public TextureCache(File cacheDir, ModelConverter.SizedTextureDecoder decoder, boolean force) {
        this.dir = cacheDir;
        this.decoder = decoder;
        this.force = force;
    }

    public String stats() {
        return "贴图缓存命中 " + hits.get() + "，实际解码 " + misses.get() + "，解码线程累计 " + nanos.get()/1000000 + " ms";
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String fileName(byte[] key) {
        String hex = "0123456789abcdef";
        StringBuilder name = new StringBuilder(69);
        for (byte b : key) name.append(hex.charAt((b & 255) >>> 4)).append(hex.charAt(b & 15));
        return name.append(".rgba").toString();
    }

    @Override public byte[] decode(byte[] image, int maxSide) throws Exception {
        MessageDigest digest = sha();
        digest.update(ByteBuffer.allocate(8).putInt(VERSION).putInt(maxSide).array());
        byte[] key = digest.digest(image);
        File entry = new File(dir, fileName(key));
        // Coalesce duplicate inputs across filenames without serializing unrelated images.
        synchronized (LOCKS[key[0] & (LOCKS.length - 1)]) {
            if (!force) {
                byte[] cached = load(entry, key);
                if (cached != null) { hits.incrementAndGet(); return cached; }
            }
            long start = System.nanoTime();
            byte[] raw = decoder.decode(image, maxSide);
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
        return w > 0 && h > 0 && w <= 8192 && h <= 8192 && raw.length == 8 + 4L*w*h;
    }

    private static byte[] checksum(byte[] key, byte[] raw) {
        MessageDigest digest = sha();
        digest.update(key);
        return digest.digest(raw);
    }

    private static byte[] load(File file, byte[] key) {
        try {
            long length = file.length() - 32;
            if (length < 12 || length > MAX_ENTRY) return null;
            try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                byte[] expected = new byte[32];
                in.readFully(expected);
                byte[] raw = new byte[(int)length];
                in.readFully(raw);
                if (in.read() != -1 || !valid(raw) || !MessageDigest.isEqual(expected, checksum(key, raw))) return null;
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
        File[] files = dir.listFiles((parent, name) -> name.endsWith(".rgba"));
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
