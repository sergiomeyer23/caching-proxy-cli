package io.github.sergiomeyer23.cachingproxy.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.sergiomeyer23.cachingproxy.cache.CacheMetrics;
import io.github.sergiomeyer23.cachingproxy.cache.CachedResponse;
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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Servidor HTTP local que responde do cache ou busca na origem. */
public final class ProxyServer implements AutoCloseable {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final ProxyConfig config;
    private final DiskCache cache;
    private final CacheMetrics metrics;
    private final PrintStream log;
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;

    public ProxyServer(ProxyConfig config, DiskCache cache, CacheMetrics metrics, PrintStream log) {
        this.config = config;
        this.cache = cache;
        this.metrics = metrics;
        this.log = log;
    }

    /** Escuta apenas no próprio computador. */
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), config.port()), 0);
        server.createContext("/", this::handle);
        server.setExecutor(workers);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
        }
        workers.shutdownNow();
        client.shutdownNow();
    }

    private void handle(HttpExchange exchange) {
        long start = System.nanoTime();
        try (exchange) {
            String method = exchange.getRequestMethod();
            URI target;
            try {
                target = targetFor(exchange.getRequestURI());
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, "Caminho inválido.");
                return;
            }

            Map<String, List<String>> requestHeaders = HttpRules.endToEnd(exchange.getRequestHeaders());
            boolean useCache = HttpRules.mayUseCache(method, requestHeaders);
            String key = method + " " + target;

            Optional<DiskCache.Lookup> saved = useCache ? readCache(key) : Optional.empty();
            if (saved.isPresent() && saved.get().fresh()) {
                CachedResponse hit = saved.get().response();
                Duration latency = Duration.ofNanos(System.nanoTime() - start);
                metrics.recordHit(latency);
                logRequest("HIT", exchange, hit.status(), latency);
                send(exchange, hit, "HIT");
                return;
            }
            CachedResponse stale = saved.map(DiskCache.Lookup::response).orElse(null);
            if (stale != null) {
                askIfChanged(requestHeaders, stale);
            }

            CachedResponse fetched;
            try {
                fetched = fetch(method, target, requestHeaders, exchange.getRequestBody().readAllBytes());
            } catch (HttpTimeoutException e) {
                sendError(exchange, 504, "A origem demorou demais para responder.");
                return;
            } catch (IOException e) {
                log.println("Falha ao falar com a origem: " + e.getClass().getSimpleName());
                sendError(exchange, 502, "Não foi possível obter a resposta da origem.");
                return;
            } catch (IllegalArgumentException e) {
                sendError(exchange, 400, "O proxy não aceita este método ou cabeçalho.");
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            boolean notModified = stale != null && fetched.status() == 304;
            CachedResponse answer = notModified ? refreshed(stale, fetched) : fetched;
            if (useCache) {
                updateCache(key, answer, stale != null);
            }
            String outcome = notModified ? "REVALIDATED" : "MISS";
            Duration latency = Duration.ofNanos(System.nanoTime() - start);
            if (notModified) {
                metrics.recordRevalidated(latency);
            } else {
                metrics.recordMiss(latency);
            }
            logRequest(outcome, exchange, answer.status(), latency);
            send(exchange, answer, outcome);
        } catch (IOException clientGone) {
            log.println("O cliente fechou a conexão antes do fim da resposta.");
        } catch (RuntimeException e) {
            log.println("Erro interno: " + e);
        }
    }

    /** Junta a origem com o caminho pedido. O host sempre é o da origem. */
    private URI targetFor(URI requested) {
        String path = requested.toString();
        if (!path.startsWith("/")) {
            // Forma absoluta (GET http://host/caminho): aproveita só caminho e query.
            String rawPath = requested.getRawPath();
            if (rawPath == null || !rawPath.startsWith("/")) {
                throw new IllegalArgumentException(path);
            }
            path = requested.getRawQuery() == null ? rawPath : rawPath + "?" + requested.getRawQuery();
        }
        String base = config.origin().toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + path);
    }

    // shortcut: o corpo inteiro fica na memória; para arquivos grandes, trocar por streaming.
    private CachedResponse fetch(String method, URI target, Map<String, List<String>> headers, byte[] body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(target)
                .timeout(REQUEST_TIMEOUT)
                .method(method, body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach((name, values) -> {
            // Sem Accept-Encoding a origem manda o corpo sem compressão, que serve a qualquer cliente.
            // Origin fica de fora para a resposta guardada não depender de quem pediu.
            boolean dropped = name.equalsIgnoreCase("accept-encoding")
                    || (method.equals("GET") && name.equalsIgnoreCase("origin"));
            if (!dropped) {
                values.forEach(value -> request.header(name, value));
            }
        });
        HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        Map<String, List<String>> responseHeaders = HttpRules.endToEnd(response.headers().map());
        responseHeaders.keySet().removeIf("x-cache"::equalsIgnoreCase);
        if (method.equals("HEAD")) {
            // No HEAD não há corpo, então o tamanho informado pela origem precisa ser mantido.
            response.headers().firstValue("content-length")
                    .ifPresent(length -> responseHeaders.put("content-length", List.of(length)));
        }
        return new CachedResponse(response.statusCode(), responseHeaders, response.body());
    }

    /** Troca as condições do cliente pelas da resposta guardada: o 304 precisa se referir a ela. */
    private static void askIfChanged(Map<String, List<String>> headers, CachedResponse stale) {
        headers.keySet().removeIf(name ->
                name.equalsIgnoreCase("if-none-match") || name.equalsIgnoreCase("if-modified-since"));
        stale.header("etag").ifPresent(tag -> headers.put("If-None-Match", List.of(tag)));
        stale.header("last-modified").ifPresent(date -> headers.put("If-Modified-Since", List.of(date)));
    }

    /** O corpo guardado, com os cabeçalhos atualizados pelos que vieram no 304. */
    private static CachedResponse refreshed(CachedResponse stale, CachedResponse notModified) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(stale.headers());
        headers.remove("age");
        headers.putAll(notModified.headers());
        return new CachedResponse(stale.status(), headers, stale.body());
    }

    private void updateCache(String key, CachedResponse response, boolean hadEntry) {
        Optional<Duration> lifetime = HttpRules.mayStore(response.status(), response.headers())
                ? HttpRules.lifetime(response, config.ttl(), config.respectCacheControl())
                : Optional.empty();
        if (lifetime.isPresent()) {
            writeCache(key, response, lifetime.get());
        } else if (hadEntry && response.status() < 500) {
            // Um erro 5xx pode ser passageiro, então a entrada fica para a próxima tentativa.
            removeFromCache(key);
        }
    }

    // Uma falha no disco não derruba a requisição: o proxy segue como se não tivesse cache.
    private Optional<DiskCache.Lookup> readCache(String key) {
        try {
            return cache.lookup(key);
        } catch (IOException e) {
            log.println("Não foi possível ler o cache: " + e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void removeFromCache(String key) {
        try {
            cache.remove(key);
        } catch (IOException e) {
            log.println("Não foi possível apagar do cache: " + e.getClass().getSimpleName());
        }
    }

    private void writeCache(String key, CachedResponse response, Duration ttl) {
        try {
            cache.put(key, response, ttl);
        } catch (IOException e) {
            log.println("Não foi possível gravar no cache: " + e.getClass().getSimpleName());
        }
    }

    private void logRequest(String outcome, HttpExchange exchange, int status, Duration latency) {
        CacheMetrics.Snapshot totals = metrics.snapshot();
        // A query fica fora do log porque pode carregar chaves de API.
        log.printf(Locale.ROOT, "%-4s %d %s %s (%d ms) | HIT %d, MISS %d, REVALIDATED %d%n",
                outcome, status, exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                latency.toMillis(), totals.hits(), totals.misses(), totals.revalidated());
    }

    private static void send(HttpExchange exchange, CachedResponse response, String outcome)
            throws IOException {
        response.headers().forEach((name, values) ->
                values.forEach(value -> exchange.getResponseHeaders().add(name, value)));
        exchange.getResponseHeaders().set("X-Cache", outcome);

        int status = response.status();
        boolean withoutBody = exchange.getRequestMethod().equals("HEAD")
                || status == 204 || status == 304 || response.body().length == 0;
        // Para o HttpServer, -1 é "sem corpo" e 0 seria "tamanho desconhecido".
        exchange.sendResponseHeaders(status, withoutBody ? -1 : response.body().length);
        if (!withoutBody) {
            exchange.getResponseBody().write(response.body());
        }
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        boolean head = exchange.getRequestMethod().equals("HEAD");
        exchange.sendResponseHeaders(status, head ? -1 : body.length);
        if (!head) {
            exchange.getResponseBody().write(body);
        }
    }
}
