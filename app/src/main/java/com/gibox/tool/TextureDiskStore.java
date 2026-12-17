package com.gibox.tool;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Per-directory, process-local index. Flat cache files remain the only persistent state. */
final class TextureDiskStore {
    private static final Map<File,TextureDiskStore> stores = new HashMap<>();
    private static final long RESERVE = 256L << 20;
    private static final long GPU_BONUS_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_FILES = 16384;
    private static final Pattern ENTRY = Pattern.compile("[a-f0-9]{64}\\.(?:rgba|gpu)");

    static synchronized TextureDiskStore get(File dir) {
        File key = dir.getAbsoluteFile().toPath().normalize().toFile();
        return stores.computeIfAbsent(key, TextureDiskStore::new);
    }

    private static final class Entry implements Comparable<Entry> {
        final File path;
        final long bytes, time, priority;
        Entry(File path, long bytes, long time) {
            this.path = path;
            this.bytes = bytes;
            this.time = time;
            priority = time + (path.getName().endsWith(".gpu") ? GPU_BONUS_MS : 0);
        }
        @Override public int compareTo(Entry other) {
            int order = Long.compare(priority,other.priority);
            return order != 0 ? order : path.compareTo(other.path);
        }
    }

    final File dir;
    private final Map<File,Entry> entries = new HashMap<>();
    private final TreeSet<Entry> oldest = new TreeSet<>();
    private long bytes, pending, generation;
    private boolean indexed;
    private volatile int mib;

    private TextureDiskStore(File dir) { this.dir = dir; }
    boolean enabled() { return mib != -1; }
    synchronized long ticket() { return generation; }

    static long limit(int mib,long free,long cached) {
        if (mib == -1) return 0;
        long room = Math.max(0, free + cached - RESERVE);
        return mib == 0 ? Math.min(8192L << 20, room / 8) : Math.min((long)mib << 20, room);
    }

    private void forget(File path) {
        Entry old = entries.remove(path);
        if (old != null) { oldest.remove(old); bytes -= old.bytes; }
    }

    private void remember(Entry entry) {
        forget(entry.path);
        entries.put(entry.path,entry);
        oldest.add(entry);
        bytes += entry.bytes;
    }

    private boolean index() {
        if (Files.isSymbolicLink(dir.toPath())) return false;
        if (indexed) return true;
        entries.clear(); oldest.clear(); bytes = 0;
        if (dir.exists()) {
            File[] files = dir.listFiles((parent,name) -> ENTRY.matcher(name).matches());
            if (files == null) return false;
            long now = System.currentTimeMillis();
            for (File path : files) {
                if (Files.isRegularFile(path.toPath(),LinkOption.NOFOLLOW_LINKS))
                    remember(new Entry(path,path.length(),Math.min(now,path.lastModified())));
            }
        }
        indexed = true;
        return true;
    }

    synchronized long usage() {
        indexed = false; // explicit UI request: reconcile Android cache reclamation
        return index() ? bytes : 0;
    }

    synchronized long budget() {
        if (!enabled() || !index()) return 0;
        File parent = dir;
        while (parent != null && !parent.exists()) parent = parent.getParentFile();
        return parent == null ? 0 : limit(mib,parent.getUsableSpace(),bytes);
    }

    synchronized void configure(int value) {
        switch (value) {
            case -1: case 0: case 512: case 1024: case 2048: case 4096: case 8192: break;
            default: throw new IllegalArgumentException("无效的贴图缓存容量");
        }
        if (mib != value) generation++;
        mib = value;
        if (enabled() && index()) trim(budget(),null);
    }

    synchronized long clear() {
        generation++;
        indexed = false;
        if (!index()) return 0;
        long released = 0;
        for (Entry entry : entries.values()) if (entry.path.delete()) released += entry.bytes;
        indexed = false; entries.clear(); oldest.clear(); bytes = 0;
        return released;
    }

    synchronized void touched(File path,long size) {
        if (!enabled() || !index() || path.length()!=size) return;
        long now = System.currentTimeMillis();
        Entry entry = entries.get(path);
        if (entry == null || now - entry.time >= 60000 || entry.bytes != size) {
            path.setLastModified(now);
            remember(new Entry(path,size,now));
        }
    }

    private boolean trim(long cap,Entry next) {
        Entry replaced = next == null ? null : entries.get(next.path);
        long extra = (next == null ? 0 : next.bytes) - (replaced == null ? 0 : replaced.bytes);
        int reserve = next != null && replaced == null ? 1 : 0;
        while (bytes + extra > cap || entries.size() + reserve > MAX_FILES) {
            Entry victim = oldest.isEmpty() ? null : oldest.first();
            if (victim != null && victim == replaced) victim = oldest.higher(victim);
            if (victim == null || (next != null && victim.priority > next.priority)) return false;
            if (!victim.path.delete() && victim.path.exists()) return false;
            forget(victim.path);
        }
        return true;
    }

    // Reserve temporary space before writing. No checksum or payload I/O under the directory lock.
    void store(File entry, byte[] checksum, byte[] payload,long ticket) {
        store(entry,checksum,ByteBuffer.wrap(payload),ticket);
    }
    void store(File entry, byte[] checksum, ByteBuffer payload,long ticket) {
        long incoming = (long)checksum.length + payload.remaining();
        synchronized (this) {
            if (ticket != generation || !enabled() || !index() || (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())) return;
            long free = dir.getUsableSpace();
            if (free < RESERVE + pending + incoming || incoming > limit(mib,free,bytes)) return;
            pending += incoming;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile("decode-", ".tmp", dir);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(checksum);
                if (payload.hasArray()) {
                    out.write(payload.array(),payload.arrayOffset()+payload.position(),payload.remaining());
                } else {
                    FileChannel channel = out.getChannel();
                    ByteBuffer src = payload.duplicate();
                    while (src.hasRemaining()) if (channel.write(src)<=0) return;
                }
            }
            synchronized (this) {
                if (ticket != generation || !enabled() || !index()) return;
                long free = dir.getUsableSpace();
                long cap = limit(mib,free+incoming,bytes);
                Entry next = new Entry(entry,incoming,System.currentTimeMillis());
                if (free < RESERVE || incoming > cap || !trim(cap,next)) return;
                Files.move(tmp.toPath(),entry.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                tmp = null;
                remember(next);
            }
        } catch (IOException | SecurityException | UnsupportedOperationException ignored) {
            // A cache failure must never fail the conversion.
        } finally {
            synchronized (this) { pending -= incoming; }
            if (tmp != null) tmp.delete();
        }
    }
}
