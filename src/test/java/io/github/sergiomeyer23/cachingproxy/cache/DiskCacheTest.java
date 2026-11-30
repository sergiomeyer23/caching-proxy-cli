package io.github.sergiomeyer23.cachingproxy.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.sergiomeyer23.cachingproxy.Main;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiskCacheTest {

    private static final Duration TTL = Duration.ofSeconds(60);

    @TempDir
    Path directory;

    private final MutableClock clock = new MutableClock();

    private static CachedResponse response(String body) {
        return new CachedResponse(200, Map.of("content-type", List.of("text/plain; charset=utf-8")),
                body.getBytes(StandardCharsets.UTF_8));
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> stream = Files.list(directory)) {
            return stream.toList();
        }
    }

    @Test
    void expiresWhenTtlEnds() throws IOException {
        DiskCache cache = new DiskCache(directory, clock);
        cache.put("a", response("um"), TTL);

        clock.advance(TTL.minusMillis(1));
        assertTrue(cache.get("a").isPresent());

        clock.advance(Duration.ofMillis(1));
        assertTrue(cache.get("a").isEmpty());
        assertTrue(files().isEmpty());
    }

    @Test
    void survivesRestart() throws IOException {
        new DiskCache(directory, clock).put("a", response("olá"), TTL);

        CachedResponse saved = new DiskCache(directory, clock).get("a").orElseThrow();

        assertEquals(200, saved.status());
        assertEquals(List.of("text/plain; charset=utf-8"), saved.headers().get("content-type"));
        assertArrayEquals("olá".getBytes(StandardCharsets.UTF_8), saved.body());
    }

    @Test
    void keepsKeysApartAndReplacesOldValue() throws IOException {
        DiskCache cache = new DiskCache(directory, clock);
        cache.put("a", response("um"), TTL);
        cache.put("b", response("dois"), TTL);
        cache.put("a", response("três"), TTL);

        assertEquals("três", new String(cache.get("a").orElseThrow().body(), StandardCharsets.UTF_8));
        assertEquals("dois", new String(cache.get("b").orElseThrow().body(), StandardCharsets.UTF_8));
        assertEquals(2, files().size());
    }

    @Test
    void discardsDamagedFile() throws IOException {
        DiskCache cache = new DiskCache(directory, clock);
        cache.put("a", response("um"), TTL);
        Path file = files().get(0);
        byte[] whole = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(whole, whole.length - 3));

        assertTrue(cache.get("a").isEmpty());
        assertFalse(Files.exists(file));
    }

    @Test
    void clearLeavesForeignFilesAlone() throws IOException {
        DiskCache cache = new DiskCache(directory, clock);
        cache.put("a", response("um"), TTL);
        Path foreign = Files.writeString(directory.resolve("notas.txt"), "não apague");
        Path lookalike = Files.writeString(directory.resolve("outro.cache"), "não apague");
        Files.writeString(directory.resolve("cpx-123.tmp"), "sobra de gravação");

        assertEquals(1, cache.clear());

        assertEquals(2, files().size());
        assertTrue(Files.exists(foreign));
        assertTrue(Files.exists(lookalike));
    }

    @Test
    void clearOnMissingDirectoryRemovesNothing() throws IOException {
        assertEquals(0, new DiskCache(directory.resolve("nunca-criada"), clock).clear());
    }

    @Test
    void purgeRemovesOnlyExpiredEntries() throws IOException {
        DiskCache cache = new DiskCache(directory, clock);
        cache.put("curta", response("um"), Duration.ofSeconds(1));
        cache.put("longa", response("dois"), TTL);
        clock.advance(Duration.ofSeconds(2));

        assertEquals(1, cache.purgeExpired());
        assertTrue(cache.get("longa").isPresent());
    }

    @Test
    void evictsLeastRecentlyUsedWhenEntryLimitIsExceeded() throws IOException {
        DiskCache cache = new DiskCache(directory, clock, Long.MAX_VALUE, 2);
        putLater(cache, "a");
        putLater(cache, "b");
        clock.advance(Duration.ofSeconds(1));
        assertTrue(cache.get("a").isPresent()); // o HIT deixa "b" como a menos usada

        putLater(cache, "c");

        assertTrue(cache.get("b").isEmpty());
        assertTrue(cache.get("a").isPresent());
        assertTrue(cache.get("c").isPresent());
    }

    @Test
    void evictsLeastRecentlyUsedWhenSizeLimitIsExceeded() throws IOException {
        DiskCache probe = new DiskCache(directory, clock);
        probe.put("a", response("um"), TTL);
        long size = probe.usage().bytes();
        probe.clear();
        DiskCache cache = new DiskCache(directory, clock, 2 * size, 0);
        putLater(cache, "a");
        putLater(cache, "b");
        clock.advance(Duration.ofSeconds(1));
        cache.get("a");

        putLater(cache, "c");

        assertEquals(new DiskCache.Usage(2, 2 * size), cache.usage());
        assertTrue(cache.get("b").isEmpty());
    }

    @Test
    void entryLargerThanTheCacheDoesNotEmptyIt() throws IOException {
        DiskCache cache = new DiskCache(directory, clock, 500, 0);
        cache.put("a", response("um"), TTL);

        cache.put("grande", response("x".repeat(1000)), TTL);

        assertTrue(cache.get("a").isPresent());
        assertTrue(cache.get("grande").isEmpty());
    }

    @Test
    void lowerLimitAppliesToExistingEntries() throws IOException {
        DiskCache unlimited = new DiskCache(directory, clock);
        putLater(unlimited, "a");
        putLater(unlimited, "b");
        putLater(unlimited, "c");

        DiskCache limited = new DiskCache(directory, clock, Long.MAX_VALUE, 1);

        assertEquals(2, limited.evict());
        assertTrue(limited.get("c").isPresent());
    }

    @Test
    void limitHoldsWithManyThreadsAndClears() throws Exception {
        DiskCache cache = new DiskCache(directory, Clock.systemUTC(), Long.MAX_VALUE, 5);
        DiskCache otherProcess = new DiskCache(directory, Clock.systemUTC());
        List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 200; i++) {
                String key = "k" + (i % 20);
                boolean clear = i % 50 == 49;
                tasks.add(pool.submit(() -> {
                    cache.put(key, response(key), TTL);
                    cache.get(key);
                    if (clear) {
                        otherProcess.clear();
                    }
                    return null;
                }));
            }
        }
        for (var task : tasks) {
            task.get(); // repassa qualquer exceção da tarefa
        }
        cache.evict();

        assertTrue(cache.usage().entries() <= 5);
    }

    private void putLater(DiskCache cache, String key) throws IOException {
        clock.advance(Duration.ofSeconds(1));
        cache.put(key, response("um"), TTL);
    }

    @Test
    void clearCacheFlagWorksFromAnotherProcess() throws Exception {
        DiskCache cache = new DiskCache(directory, Clock.systemUTC());
        cache.put("a", response("um"), TTL);

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path classes = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process process = new ProcessBuilder(java, "-cp", classes.toString(), Main.class.getName(),
                "--clear-cache", "--cache-dir", directory.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();

        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        assertTrue(cache.get("a").isEmpty());
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration amount) {
            now = now.plus(amount);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
