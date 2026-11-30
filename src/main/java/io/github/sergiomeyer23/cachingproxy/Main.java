package io.github.sergiomeyer23.cachingproxy;

import io.github.sergiomeyer23.cachingproxy.cache.CacheMetrics;
import io.github.sergiomeyer23.cachingproxy.cache.DiskCache;
import io.github.sergiomeyer23.cachingproxy.cli.CliCommand;
import io.github.sergiomeyer23.cachingproxy.cli.CliParser;
import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import io.github.sergiomeyer23.cachingproxy.http.ProxyServer;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Locale;

public final class Main {

    private Main() {}

    public static void main(String[] args) {
        // Sem isto o Java usa a codificação do console, que no Windows costuma não ser UTF-8.
        System.setOut(utf8(FileDescriptor.out));
        System.setErr(utf8(FileDescriptor.err));

        CliCommand command;
        try {
            command = CliParser.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println("Rode com --help para ver as opções.");
            System.exit(2);
            return;
        }

        switch (command) {
            case CliCommand.Help help -> System.out.print(CliParser.HELP);
            case CliCommand.ClearCache clear -> clearCache(clear.cacheDir());
            case CliCommand.Serve serve -> serve(serve.config());
        }
    }

    private static PrintStream utf8(FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), true, StandardCharsets.UTF_8);
    }

    private static void clearCache(Path cacheDir) {
        try {
            int removed = new DiskCache(cacheDir, Clock.systemUTC()).clear();
            System.out.println("Cache limpo. Respostas apagadas: " + removed);
        } catch (IOException e) {
            System.err.println("Não foi possível limpar o cache em " + cacheDir + ": " + e);
            System.exit(1);
        }
    }

    private static void serve(ProxyConfig config) {
        DiskCache cache = new DiskCache(
                config.cacheDir(), Clock.systemUTC(), config.maxCacheBytes(), config.maxEntries());
        CacheMetrics metrics = new CacheMetrics();
        ProxyServer server = new ProxyServer(config, cache, metrics, System.out);
        try {
            cache.purgeExpired();
            cache.evict();
            server.start();
        } catch (IOException e) {
            System.err.println("Não foi possível ligar o proxy na porta " + config.port() + ": " + e.getMessage());
            server.close();
            System.exit(1);
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            CacheMetrics.Snapshot totals = metrics.snapshot();
            System.out.printf(Locale.ROOT,
                    "%nHIT %d, MISS %d, REVALIDATED %d, BYPASS %d, taxa de acerto %.1f%%, latência média %.1f ms%n",
                    totals.hits(), totals.misses(), totals.revalidated(), totals.bypasses(), totals.hitRate() * 100,
                    totals.averageLatencyMillis());
            server.close();
        }));

        System.out.println("Proxy em http://localhost:" + server.port() + " com origem " + config.origin());
        System.out.println("Cache em " + config.cacheDir().toAbsolutePath() + ", TTL de "
                + config.ttl().toSeconds() + " s. Ctrl+C encerra e mostra o resumo.");
        System.out.println("Métricas em http://localhost:" + server.port() + "/__proxy/metrics");
    }
}
