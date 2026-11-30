package io.github.sergiomeyer23.cachingproxy.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class CacheMetricsTest {

    @Test
    void startsAtZero() {
        assertEquals(new CacheMetrics.Snapshot(0, 0, 0, 0, 0, 0), new CacheMetrics().snapshot());
    }

    @Test
    void computesHitRateAndAverageLatency() {
        CacheMetrics metrics = new CacheMetrics();
        metrics.recordMiss(Duration.ofMillis(30));
        metrics.recordHit(Duration.ofMillis(2));
        metrics.recordHit(Duration.ofMillis(4));
        metrics.recordHit(Duration.ofMillis(4));

        assertEquals(new CacheMetrics.Snapshot(3, 1, 0, 0, 0.75, 10), metrics.snapshot());
    }

    @Test
    void revalidationCountsAsHitAndBypassDoesNot() {
        CacheMetrics metrics = new CacheMetrics();
        metrics.recordMiss(Duration.ofMillis(4));
        metrics.recordHit(Duration.ofMillis(4));
        metrics.recordRevalidated(Duration.ofMillis(4));
        metrics.recordBypass(Duration.ofMillis(4));

        assertEquals(new CacheMetrics.Snapshot(1, 1, 1, 1, 0.5, 4), metrics.snapshot());
    }

    @Test
    void countsEveryCallFromManyThreads() {
        CacheMetrics metrics = new CacheMetrics();

        // O close() do executor espera todas as tarefas terminarem.
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 20_000; i++) {
                boolean hit = i % 4 != 0;
                pool.execute(() -> {
                    if (hit) {
                        metrics.recordHit(Duration.ofMillis(1));
                    } else {
                        metrics.recordMiss(Duration.ofMillis(1));
                    }
                });
            }
        }

        assertEquals(new CacheMetrics.Snapshot(15_000, 5_000, 0, 0, 0.75, 1), metrics.snapshot());
    }
}
