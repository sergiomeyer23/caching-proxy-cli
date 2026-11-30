package io.github.sergiomeyer23.cachingproxy.config;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/** Configuração do proxy. Não muda depois de criada. */
public record ProxyConfig(int port, URI origin, Duration ttl, Path cacheDir) {

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(5);

    /** Teto de um ano. Evita estouro ao somar o TTL com a hora atual. */
    public static final Duration MAX_TTL = Duration.ofDays(365);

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
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home"), ".caching-proxy-cache");
    }
}
