package com.aserith.metrics;

import java.util.concurrent.TimeUnit;

public final class TickTracker {
    private final long[] intervals = new long[1200];
    private long previousTick;
    private long ticks;
    private long nextSnapshotAt;

    public void reset(int intervalSeconds) {
        previousTick = 0;
        ticks = 0;
        nextSnapshotAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(intervalSeconds);
    }

    public boolean tick(int intervalSeconds) {
        long now = System.nanoTime();
        recordTick(now);
        if (now - nextSnapshotAt < 0) return false;
        nextSnapshotAt = now + TimeUnit.SECONDS.toNanos(intervalSeconds);
        return true;
    }

    public void recordTick() {
        recordTick(System.nanoTime());
    }

    private void recordTick(long now) {
        if (previousTick != 0) intervals[(int) (ticks++ % intervals.length)] = now - previousTick;
        previousTick = now;
    }

    public Number observedTps() {
        int count = (int) Math.min(ticks, intervals.length);
        if (count == 0) return null;
        double total = 0;
        for (int i = 0; i < count; i++) total += intervals[i];
        return total > 0 ? count * 1e9 / total : null;
    }
}
