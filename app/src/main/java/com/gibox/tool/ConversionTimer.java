package com.gibox.tool;

/** Monotonic, per-job stage timings; no shared state across imports. */
final class ConversionTimer {
    private final StringBuilder log;
    private long previous = System.nanoTime();
    ConversionTimer(StringBuilder log) { this.log = log; }
    void mark(String stage) {
        long now = System.nanoTime();
        log.append("转换耗时 · ").append(stage).append("：").append((now - previous) / 1_000_000).append(" ms\n");
        previous = now;
    }
}
