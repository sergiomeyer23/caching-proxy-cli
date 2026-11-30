package io.github.sergiomeyer23.cachingproxy.config;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Configuração do proxy. Não muda depois de criada. */
public record ProxyConfig(int port, URI origin, Duration ttl, Path cacheDir, long maxCacheBytes, int maxEntries,
        boolean respectCacheControl, long maxBodyBytes, Set<String> sensitiveHeaders) {

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(5);

    /** Teto de um ano. Evita estouro ao somar o TTL com a hora atual. */
    public static final Duration MAX_TTL = Duration.ofDays(365);

    public static final long MEGABYTE = 1024 * 1024;

    public static final long DEFAULT_MAX_CACHE_BYTES = 100 * MEGABYTE;

    public static final long DEFAULT_MAX_BODY_BYTES = 10 * MEGABYTE;

    /** O corpo guardável é lido para um único array, que tem tamanho limitado no Java. */
    public static final long MAX_BODY_LIMIT_BYTES = 1024 * MEGABYTE;

    /** Valor de maxEntries que desliga o limite por quantidade. */
    public static final int NO_ENTRY_LIMIT = 0;

    public ProxyConfig(int port, URI origin, Duration ttl, Path cacheDir) {
        this(port, origin, ttl, cacheDir, DEFAULT_MAX_CACHE_BYTES, NO_ENTRY_LIMIT, false,
                DEFAULT_MAX_BODY_BYTES, Set.of());
    }

    public ProxyConfig {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(cacheDir, "cacheDir");
        // A porta 0 pede uma porta livre ao sistema. A CLI não aceita 0, mas os testes usam.
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("A porta deve ficar entre 0 e 65535.");
        }
        String scheme = origin.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || origin.getHost() == null) {
            throw new IllegalArgumentException(
                    "A origem deve ser uma URL http ou https com host, como https://dummyjson.com.");
        }
        if (origin.getRawQuery() != null || origin.getRawFragment() != null || origin.getRawUserInfo() != null) {
            throw new IllegalArgumentException("A origem não pode ter usuário, query ou fragmento.");
        }
        if (ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException(
                    "O TTL deve ficar entre 1 e " + MAX_TTL.toSeconds() + " segundos.");
        }
        if (maxCacheBytes < 1) {
            throw new IllegalArgumentException("O limite do cache precisa ser maior que zero.");
        }
        if (maxBodyBytes < 1 || maxBodyBytes > MAX_BODY_LIMIT_BYTES) {
            throw new IllegalArgumentException("O limite do corpo deve ficar entre 1 byte e 1024 MB.");
        }
        // Nomes de cabeçalho não diferenciam maiúsculas.
        sensitiveHeaders = sensitiveHeaders.stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        if (maxEntries < 0) {
            throw new IllegalArgumentException("O limite de entradas não pode ser negativo.");
        }
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home"), ".caching-proxy-cache");
    }
}
