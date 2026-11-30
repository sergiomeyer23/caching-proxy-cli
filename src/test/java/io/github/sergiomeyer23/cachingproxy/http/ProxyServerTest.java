package io.github.sergiomeyer23.cachingproxy.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import io.github.sergiomeyer23.cachingproxy.cache.CacheMetrics;
import io.github.sergiomeyer23.cachingproxy.cache.DiskCache;
import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.io.IOException;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProxyServerTest {

    @TempDir
    Path directory;

    /** Cada linha é uma requisição que chegou à origem falsa. */
    private final List<String> originCalls = new CopyOnWriteArrayList<>();
    private final CacheMetrics metrics = new CacheMetrics();
    private final HttpClient client = HttpClient.newHttpClient();
    private HttpServer origin;
    private ProxyServer proxy;
    private DiskCache cache;

    @BeforeEach
    void startServers() throws IOException {
        origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        origin.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().toString();
                String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                originCalls.add(exchange.getRequestMethod() + " " + path);

                int status = path.startsWith("/api/missing") ? 404 : 200;
                if (path.startsWith("/api/session")) {
                    exchange.getResponseHeaders().add("Set-Cookie", "id=1");
                }
                if (path.startsWith("/api/private")) {
                    exchange.getResponseHeaders().add("Cache-Control", "max-age=60, private");
                }
                if (path.startsWith("/api/no-store")) {
                    exchange.getResponseHeaders().add("Cache-Control", "no-store");
                }
                if (path.startsWith("/api/varies")) {
                    exchange.getResponseHeaders().add("Vary", "Accept");
                }
                exchange.getResponseHeaders().add("X-Cache", "valor-da-origem");
                exchange.getResponseHeaders().add("X-Origin", "falsa");
                byte[] body = ("resposta " + originCalls.size() + " " + sent).getBytes(StandardCharsets.UTF_8);
                boolean head = exchange.getRequestMethod().equals("HEAD");
                exchange.sendResponseHeaders(status, head ? -1 : body.length);
                if (!head) {
                    exchange.getResponseBody().write(body);
                }
            }
        });
        origin.start();

        URI base = URI.create("http://127.0.0.1:" + origin.getAddress().getPort() + "/api/");
        cache = new DiskCache(directory, Clock.systemUTC());
        proxy = new ProxyServer(new ProxyConfig(0, base, Duration.ofMinutes(1), directory), cache, metrics,
                new PrintStream(PrintStream.nullOutputStream()));
        proxy.start();
    }

    @AfterEach
    void stopServers() {
        proxy.close();
        origin.stop(0);
        client.close();
    }

    private HttpRequest.Builder to(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + proxy.port() + path))
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String cacheHeader(HttpResponse<?> response) {
        return String.join(",", response.headers().allValues("x-cache"));
    }

    @Test
    void firstCallIsMissAndSecondIsHit() throws Exception {
        HttpResponse<String> first = send(to("/products?page=1"));
        HttpResponse<String> second = send(to("/products?page=1"));

        assertEquals("MISS", cacheHeader(first));
        assertEquals("HIT", cacheHeader(second));
        assertEquals(first.body(), second.body());
        assertEquals("falsa", second.headers().firstValue("x-origin").orElseThrow());
        assertEquals(List.of("GET /api/products?page=1"), originCalls);
        assertEquals(1, metrics.snapshot().hits());
        assertEquals(1, metrics.snapshot().misses());
    }

    @Test
    void queryStringChangesTheKey() throws Exception {
        send(to("/products?page=1"));

        assertEquals("MISS", cacheHeader(send(to("/products?page=2"))));
        assertEquals(2, originCalls.size());
    }

    @Test
    void doubleSlashPathIsRefusedBeforeReachingTheOrigin() throws Exception {
        // O HttpServer do Java lê "//outro-host" como outro host e responde 400 sozinho.
        assertEquals(400, send(to("//outro-host/x")).statusCode());
        assertEquals(List.of(), originCalls);
    }

    @Test
    void clearingTheCacheCausesNewMiss() throws Exception {
        send(to("/products"));
        new DiskCache(directory, Clock.systemUTC()).clear();

        assertEquals("MISS", cacheHeader(send(to("/products"))));
        assertEquals(2, originCalls.size());
    }

    @Test
    void ignoresNoStoreSoTtlDecides() throws Exception {
        send(to("/no-store"));

        assertEquals("HIT", cacheHeader(send(to("/no-store"))));
    }

    @Test
    void doesNotStoreErrorsOrPersonalResponses() throws Exception {
        for (String path : List.of("/missing", "/session", "/private", "/varies")) {
            send(to(path));
            assertEquals("MISS", cacheHeader(send(to(path))), path);
        }
        assertEquals(8, originCalls.size());
    }

    @Test
    void requestsWithCredentialsSkipTheCache() throws Exception {
        send(to("/me"));

        for (String header : List.of("Authorization", "Cookie", "Range")) {
            assertEquals("MISS", cacheHeader(send(to("/me").header(header, "bytes=0-1"))), header);
        }
        assertEquals(4, originCalls.size());
    }

    @Test
    void postGoesToTheOriginEveryTime() throws Exception {
        HttpRequest.Builder post = to("/orders").POST(HttpRequest.BodyPublishers.ofString("item=1"));

        send(post);
        HttpResponse<String> second = send(post);

        assertEquals("MISS", cacheHeader(second));
        assertEquals("resposta 2 item=1", second.body());
    }

    @Test
    void headIsForwardedWithoutBody() throws Exception {
        HttpResponse<String> response = send(to("/products").method("HEAD", HttpRequest.BodyPublishers.noBody()));

        assertEquals(200, response.statusCode());
        assertEquals("", response.body());
        assertEquals(List.of("HEAD /api/products"), originCalls);
    }

    @Test
    void unreachableOriginReturns502() throws Exception {
        origin.stop(0);

        HttpResponse<String> response = send(to("/products"));

        assertEquals(502, response.statusCode());
        assertEquals("", cacheHeader(response));
    }
}
