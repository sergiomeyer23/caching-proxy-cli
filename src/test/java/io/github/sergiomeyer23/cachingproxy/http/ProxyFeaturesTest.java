package io.github.sergiomeyer23.cachingproxy.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.sergiomeyer23.cachingproxy.cache.CacheMetrics;
import io.github.sergiomeyer23.cachingproxy.cache.DiskCache;
import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Revalidação, Cache-Control, respostas grandes, cabeçalhos privados e métricas. */
class ProxyFeaturesTest {

    private static final Duration TTL = Duration.ofMinutes(1);
    private static final int LIMIT = (int) ProxyConfig.MEGABYTE;
    private static final String DATE = "Wed, 21 Oct 2026 07:28:00 GMT";

    @TempDir
    Path directory;

    private final MutableClock clock = new MutableClock();
    private final CacheMetrics metrics = new CacheMetrics();
    private final HttpClient client = HttpClient.newHttpClient();
    /** Cabeçalhos de cada requisição que chegou à origem falsa. */
    private final List<Headers> originCalls = new CopyOnWriteArrayList<>();
    private volatile Behavior behavior = exchange -> reply(exchange, 200, "corpo".getBytes(StandardCharsets.UTF_8));
    private HttpServer origin;
    private ProxyServer proxy;
    private DiskCache cache;

    private interface Behavior {
        void answer(HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void startServers() throws IOException {
        origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        origin.createContext("/", exchange -> {
            Headers copy = new Headers();
            copy.putAll(exchange.getRequestHeaders());
            originCalls.add(copy);
            behavior.answer(exchange);
        });
        origin.start();
        startProxy(false, Set.of());
    }

    private void startProxy(boolean respectCacheControl, Set<String> sensitiveHeaders) throws IOException {
        if (proxy != null) {
            proxy.close();
        }
        URI base = URI.create("http://127.0.0.1:" + origin.getAddress().getPort());
        cache = new DiskCache(directory, clock);
        proxy = new ProxyServer(
                new ProxyConfig(0, base, TTL, directory, ProxyConfig.DEFAULT_MAX_CACHE_BYTES,
                        ProxyConfig.NO_ENTRY_LIMIT, respectCacheControl, LIMIT, sensitiveHeaders),
                cache, metrics, new PrintStream(PrintStream.nullOutputStream()));
        proxy.start();
    }

    @AfterEach
    void stopServers() {
        proxy.close();
        origin.stop(0);
        client.shutdownNow();
    }

    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(status, status == 304 ? -1 : body.length);
            if (status != 304) {
                exchange.getResponseBody().write(body);
            }
        }
    }

    /** Responde 304 quando o pedido traz a condição esperada e 200 nos outros casos. */
    private static Behavior conditional(String responseHeader, String value, String condition) {
        return exchange -> {
            exchange.getResponseHeaders().set(responseHeader, value);
            boolean same = value.equals(exchange.getRequestHeaders().getFirst(condition));
            reply(exchange, same ? 304 : 200, "original".getBytes(StandardCharsets.UTF_8));
        };
    }

    private static Behavior withCacheControl(String value) {
        return exchange -> {
            exchange.getResponseHeaders().set("Cache-Control", value);
            reply(exchange, 200, "corpo".getBytes(StandardCharsets.UTF_8));
        };
    }

    private HttpRequest.Builder to(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + proxy.port() + path))
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String xCache(HttpResponse<?> response) {
        return String.join(",", response.headers().allValues("x-cache"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ETag          | \"v1\"                        | If-None-Match",
        "Last-Modified | Wed, 21 Oct 2026 07:28:00 GMT | If-Modified-Since"
    })
    void revalidatesExpiredEntry(String header, String value, String condition) throws Exception {
        behavior = conditional(header, value, condition);
        send(to("/item"));
        clock.advance(TTL);

        HttpResponse<String> revalidated = send(to("/item"));
        HttpResponse<String> afterwards = send(to("/item"));

        assertEquals("REVALIDATED", xCache(revalidated));
        assertEquals(200, revalidated.statusCode());
        assertEquals("original", revalidated.body());
        assertEquals(value, originCalls.get(1).getFirst(condition));
        // O prazo foi renovado, então a terceira chamada não vai à origem.
        assertEquals("HIT", xCache(afterwards));
        assertEquals(2, originCalls.size());
        assertEquals(1, metrics.snapshot().revalidated());
    }

    @Test
    void proxyValidatorsReplaceTheOnesFromTheClient() throws Exception {
        behavior = exchange -> {
            exchange.getResponseHeaders().set("ETag", "\"v1\"");
            exchange.getResponseHeaders().set("Last-Modified", DATE);
            boolean same = "\"v1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
            reply(exchange, same ? 304 : 200, "original".getBytes(StandardCharsets.UTF_8));
        };
        send(to("/item"));
        clock.advance(TTL);

        HttpResponse<String> response = send(to("/item").header("If-None-Match", "\"do-cliente\""));

        assertEquals("REVALIDATED", xCache(response));
        assertEquals(List.of("\"v1\""), originCalls.get(1).get("If-None-Match"));
        assertEquals(DATE, originCalls.get(1).getFirst("If-Modified-Since"));
    }

    @Test
    void changedResourceReplacesTheStaleEntry() throws Exception {
        behavior = conditional("ETag", "\"v1\"", "If-None-Match");
        send(to("/item"));
        clock.advance(TTL);
        behavior = exchange -> reply(exchange, 200, "novo".getBytes(StandardCharsets.UTF_8));

        HttpResponse<String> changed = send(to("/item"));
        HttpResponse<String> cached = send(to("/item"));

        assertEquals("MISS", xCache(changed));
        assertEquals("novo", changed.body());
        assertEquals("HIT", xCache(cached));
        assertEquals("novo", cached.body());
    }

    @Test
    void serverErrorKeepsTheStaleEntryForTheNextTry() throws Exception {
        Behavior healthy = conditional("ETag", "\"v1\"", "If-None-Match");
        behavior = healthy;
        send(to("/item"));
        clock.advance(TTL);
        behavior = exchange -> reply(exchange, 503, "fora do ar".getBytes(StandardCharsets.UTF_8));

        assertEquals(503, send(to("/item")).statusCode());
        behavior = healthy;

        assertEquals("REVALIDATED", xCache(send(to("/item"))));
    }

    @Test
    void startupPurgeKeepsEntriesThatCanBeRevalidated() throws Exception {
        behavior = conditional("ETag", "\"v1\"", "If-None-Match");
        send(to("/item"));
        clock.advance(TTL);

        assertEquals(0, cache.purgeExpired());
        assertEquals("REVALIDATED", xCache(send(to("/item"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-store", "no-cache", "max-age=0"})
    void respectedDirectivesWithoutValidatorAreNeverHits(String directive) throws Exception {
        startProxy(true, Set.of());
        behavior = withCacheControl(directive);

        send(to("/item"));

        assertEquals("MISS", xCache(send(to("/item"))));
        assertEquals(0, cache.usage().entries());
    }

    @Test
    void respectedMaxAgeWinsOverTtl() throws Exception {
        startProxy(true, Set.of());
        behavior = withCacheControl("max-age=10");
        send(to("/item"));

        clock.advance(Duration.ofSeconds(9));
        assertEquals("HIT", xCache(send(to("/item"))));
        clock.advance(Duration.ofSeconds(1));
        assertEquals("MISS", xCache(send(to("/item"))));
    }

    @Test
    void ageIsSubtractedFromMaxAge() throws Exception {
        startProxy(true, Set.of());
        behavior = exchange -> {
            exchange.getResponseHeaders().set("Age", "50");
            withCacheControl("max-age=60").answer(exchange);
        };
        send(to("/item"));

        clock.advance(Duration.ofSeconds(10));

        assertEquals("MISS", xCache(send(to("/item"))));
    }

    @Test
    void respectedNoCacheRevalidatesEveryTime() throws Exception {
        startProxy(true, Set.of());
        behavior = exchange -> {
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            conditional("ETag", "\"v1\"", "If-None-Match").answer(exchange);
        };
        send(to("/item"));

        assertEquals("REVALIDATED", xCache(send(to("/item"))));
        assertEquals("REVALIDATED", xCache(send(to("/item"))));
        assertEquals(3, originCalls.size());
    }

    @Test
    void cacheControlIsIgnoredByDefault() throws Exception {
        behavior = withCacheControl("no-store, no-cache, max-age=0");
        send(to("/item"));

        assertEquals("HIT", xCache(send(to("/item"))));
    }

    /** declared igual a 0 faz a origem responder sem Content-Length. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void largeResponseIsStreamedAndNotStored(boolean declared) throws Exception {
        byte[] large = new byte[3 * LIMIT + 7];
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) (i % 251);
        }
        behavior = exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, declared ? large.length : 0);
                exchange.getResponseBody().write(large);
            }
        };

        for (int call = 0; call < 2; call++) {
            HttpResponse<byte[]> response =
                    client.send(to("/big").build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals("BYPASS", xCache(response));
            assertArrayEquals(large, response.body());
            assertEquals(declared, response.headers().firstValue("content-length").isPresent());
        }

        assertEquals(2, originCalls.size());
        assertEquals(0, cache.usage().entries());
        assertEquals(2, metrics.snapshot().bypasses());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bodyExactlyAtTheLimitIsStored(boolean declared) throws Exception {
        byte[] body = new byte[LIMIT];
        Arrays.fill(body, (byte) 'a');
        behavior = exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, declared ? body.length : 0);
                exchange.getResponseBody().write(body);
            }
        };

        assertEquals("MISS", xCache(send(to("/limit"))));
        assertEquals("HIT", xCache(send(to("/limit"))));
    }

    /** O cliente recebe o começo antes de a origem terminar de responder. */
    @Test
    void largeResponseReachesTheClientBeforeTheOriginFinishes() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        behavior = exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write(new byte[2 * LIMIT]);
                out.flush();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(1);
            }
        };

        HttpResponse<java.io.InputStream> response =
                client.send(to("/slow").build(), HttpResponse.BodyHandlers.ofInputStream());
        try (java.io.InputStream body = response.body()) {
            assertEquals(LIMIT, body.readNBytes(LIMIT).length);
            assertEquals(1, release.getCount());
            release.countDown();
            assertEquals(LIMIT + 1, body.readAllBytes().length);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void brokenLargeTransferNeverLooksComplete(boolean declared) {
        behavior = exchange -> {
            exchange.sendResponseHeaders(200, declared ? 4L * LIMIT : 0);
            exchange.getResponseBody().write(new byte[2 * LIMIT]);
            exchange.getResponseBody().flush();
            // Sair com exceção derruba a conexão sem terminar o corpo.
            throw new IOException("origem caiu");
        };

        assertThrows(IOException.class,
                () -> client.send(to("/broken").build(), HttpResponse.BodyHandlers.ofByteArray()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-API-Key", "x-api-key", "X-Tenant", "x-session-id"})
    void sensitiveHeadersSkipTheCache(String header) throws Exception {
        startProxy(false, Set.of("x-tenant", "X-Session-Id"));
        send(to("/me"));

        HttpResponse<String> first = send(to("/me").header(header, "valor"));
        HttpResponse<String> second = send(to("/me").header(header, "valor"));

        assertEquals("MISS", xCache(first));
        assertEquals("MISS", xCache(second));
        assertEquals(3, originCalls.size());
        assertEquals("valor", originCalls.get(2).getFirst(header));
    }

    @Test
    void metricsEndpointReturnsJsonWithoutCallingTheOrigin() throws Exception {
        behavior = conditional("ETag", "\"v1\"", "If-None-Match");
        send(to("/item"));
        send(to("/item"));
        clock.advance(TTL);
        send(to("/item"));
        behavior = exchange -> reply(exchange, 200, new byte[LIMIT + 1]);
        send(to("/big"));

        HttpResponse<String> response = send(to("/__proxy/metrics"));
        // Ler as métricas não conta como requisição.
        String again = send(to("/__proxy/metrics?x=1")).body();

        assertEquals(200, response.statusCode());
        assertEquals("application/json; charset=utf-8",
                response.headers().firstValue("content-type").orElseThrow());
        assertTrue(Pattern.matches(
                "\\{\"hits\":1,\"misses\":1,\"revalidated\":1,\"bypasses\":1,\"hitRate\":0\\.5000,"
                        + "\"avgLatencyMs\":\\d+\\.\\d{3},\"cachedEntries\":1,\"cacheSizeBytes\":"
                        + cache.usage().bytes() + "}\n",
                response.body()), response.body());
        assertEquals(response.body(), again);
        assertEquals(3, originCalls.size());
    }

    @Test
    void metricsEndpointRefusesOtherMethods() throws Exception {
        HttpResponse<String> response =
                send(to("/__proxy/metrics").POST(HttpRequest.BodyPublishers.ofString("x")));

        assertEquals(405, response.statusCode());
        assertEquals("GET", response.headers().firstValue("allow").orElseThrow());
        assertEquals(0, originCalls.size());
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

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
