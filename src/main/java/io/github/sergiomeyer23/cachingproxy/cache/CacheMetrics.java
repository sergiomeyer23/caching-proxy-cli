package io.github.sergiomeyer23.cachingproxy.cache;

import java.time.Duration;

/** Contadores do proxy. Os métodos são sincronizados para cada leitura sair consistente. */
public final class CacheMetrics {

    private long hits;
    private long misses;
    private long totalNanos;

    public synchronized void recordHit(Duration latency) {
        hits++;
        totalNanos += latency.toNanos();
    }

    public synchronized void recordMiss(Duration latency) {
        misses++;
        totalNanos += latency.toNanos();
    }

    public synchronized Snapshot snapshot() {
        long total = hits + misses;
        double hitRate = total == 0 ? 0 : (double) hits / total;
        double averageMillis = total == 0 ? 0 : totalNanos / 1_000_000.0 / total;
        return new Snapshot(hits, misses, hitRate, averageMillis);
    }

    /** hitRate vai de 0 a 1. */
    public record Snapshot(long hits, long misses, double hitRate, double averageLatencyMillis) {}
}
