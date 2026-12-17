package com.gibox.tool;

import android.os.Handler;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executor;

/** UI-thread state. Both hosts share a per-game preference file, separate from MOD selection. */
final class KeyboardDock {
    private static final int VERSION = 1, SCALE = 100000;
    int percent = 32, columns;
    boolean right, snap = true, dots = true, numbers = true;
    private int horizontal, vertical = -1;
    private File file;
    private Executor writer;
    private int revision;

    private static int fraction(int coordinate, int extent) {
        return Math.max(0, Math.min(SCALE, Math.round((float) coordinate / Math.max(1, extent) * SCALE)));
    }
    int width(int screen) {
        return Math.max(1, Math.min(screen / 3, Math.round(screen * (percent / 100f))));
    }
    int x(int screen, int width, int margin) {
        int range = Math.max(0, screen - width);
        if (!snap) return Math.round(range * (horizontal / (float) SCALE));
        // Keep the *inner* panel edge outside the middle third, including on narrow displays.
        int inset = Math.max(0, Math.min(margin, screen / 3 - width));
        return right ? range - inset : inset;
    }
    int y(int height, int initial) {
        return vertical < 0 ? initial : Math.round(height * (vertical / (float) SCALE));
    }
    void side(boolean value) {
        right = value;
        horizontal = right ? SCALE : 0;
    }
    void moved(int x, int y, int width, int screen, int height) {
        horizontal = fraction(x, screen - width);
        right = horizontal >= SCALE / 2;
        vertical = fraction(y, height);
        save();
    }

    void bind(String pkg, Executor worker, Handler main, Runnable refresh) {
        File next = new File(Control.shared(pkg), "keyboard-dock.bin");
        if (!next.equals(file)) copy(new KeyboardDock());
        file = next;
        writer = worker;
        int ticket = ++revision;
        worker.execute(() -> {
            KeyboardDock loaded = read(next);
            if (loaded != null) main.post(() -> {
                if (ticket != revision) return;
                copy(loaded);
                refresh.run();
            });
        });
    }
    private void copy(KeyboardDock other) {
        percent = other.percent; columns = other.columns;
        right = other.right; snap = other.snap; dots = other.dots; numbers = other.numbers;
        horizontal = other.horizontal; vertical = other.vertical;
    }
    void save() {
        revision++;
        if (writer == null) return;
        File target = file;
        KeyboardDock snapshot = new KeyboardDock();
        snapshot.copy(this);
        writer.execute(() -> snapshot.write(target));
    }
    static KeyboardDock read(File target) {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(target.toPath()))) {
            if (in.readInt() != VERSION) return null;
            KeyboardDock d = new KeyboardDock();
            d.percent = in.readInt(); d.columns = in.readInt();
            d.right = in.readBoolean(); d.snap = in.readBoolean();
            d.dots = in.readBoolean(); d.numbers = in.readBoolean();
            d.horizontal = in.readInt(); d.vertical = in.readInt();
            if (d.percent != 25 && d.percent != 28 && d.percent != 32 && d.percent != 33) return null;
            if (d.columns != 0 && (d.columns < 2 || d.columns > 4)) return null;
            if (d.horizontal < 0 || d.horizontal > SCALE || d.vertical < -1 || d.vertical > SCALE) return null;
            return d;
        } catch (Exception ignored) { return null; }
    }
    void write(File target) {
        try {
            Path dir = target.getParentFile().toPath();
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, ".dock-", ".tmp");
            try {
                try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(tmp))) {
                    out.writeInt(VERSION); out.writeInt(percent); out.writeInt(columns);
                    out.writeBoolean(right); out.writeBoolean(snap); out.writeBoolean(dots); out.writeBoolean(numbers);
                    out.writeInt(horizontal); out.writeInt(vertical);
                }
                Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        } catch (Exception ignored) { /* Keep the current session usable on read-only storage. */ }
    }
}
