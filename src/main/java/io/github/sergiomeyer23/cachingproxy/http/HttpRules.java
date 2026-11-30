package io.github.sergiomeyer23.cachingproxy.http;

import io.github.sergiomeyer23.cachingproxy.cache.CachedResponse;
import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Quais cabeçalhos passam pelo proxy e o que pode ir para o cache. */
final class HttpRules {

    // Valem só para uma conexão, ou são calculados de novo pelo cliente e pelo servidor Java.
    private static final Set<String> CONNECTION_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "expect");

    // Identificam quem pede (ou, no caso do Range, mudam o que volta).
    private static final Set<String> NEVER_CACHED = Set.of("authorization", "cookie", "range", "x-api-key");

    private HttpRules() {}

    /** Copia os cabeçalhos que podem seguir adiante. */
    static Map<String, List<String>> endToEnd(Map<String, List<String>> headers) {
        Set<String> blocked = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        blocked.addAll(CONNECTION_HEADERS);
        // O cabeçalho Connection pode citar outros que também são só desta conexão.
        blocked.addAll(tokens(headers, "connection"));

        Map<String, List<String>> kept = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (!name.startsWith(":") && !blocked.contains(name)) {
                kept.put(name, new ArrayList<>(values));
            }
        });
        return kept;
    }

    /**
     * Só GET usa o cache. Pedidos com credenciais ficam de fora para a resposta de uma
     * pessoa não chegar a outra. Pedidos de um trecho (Range) vão direto à origem.
     * Os nomes em extraSensitive precisam estar em minúsculas.
     */
    static boolean mayUseCache(
            String method, Map<String, List<String>> requestHeaders, Set<String> extraSensitive) {
        return method.equals("GET")
                && requestHeaders.keySet().stream()
                        .map(name -> name.toLowerCase(Locale.ROOT))
                        .noneMatch(name -> NEVER_CACHED.contains(name) || extraSensitive.contains(name));
    }

    /** Guarda respostas 200 que não pareçam pessoais. A validade vem de lifetime. */
    static boolean mayStore(int status, Map<String, List<String>> responseHeaders) {
        if (status != 200 || responseHeaders.keySet().stream().anyMatch("set-cookie"::equalsIgnoreCase)) {
            return false;
        }
        boolean markedPrivate = tokens(responseHeaders, "cache-control").stream()
                .anyMatch(directive -> directive.equals("private") || directive.startsWith("private="));
        if (markedPrivate) {
            return false;
        }
        // A chave do cache é só a URL. Origin e Accept-Encoding podem aparecer no Vary
        // porque o proxy não repassa nenhum dos dois à origem.
        return tokens(responseHeaders, "vary").stream()
                .allMatch(field -> field.equals("accept-encoding") || field.equals("origin"));
    }

    /**
     * Prazo de uma resposta que passou por mayStore. Vazio quer dizer que ela não deve
     * ser guardada, e zero que só pode ser usada depois de revalidada.
     *
     * <p>Sem respectCacheControl quem decide é o --ttl: muitas APIs públicas, como a
     * dummyjson, mandam no-store em tudo e o proxy nunca responderia do cache.
     */
    static Optional<Duration> lifetime(
            CachedResponse response, Duration ttl, boolean respectCacheControl) {
        if (!respectCacheControl) {
            return Optional.of(ttl);
        }
        List<String> directives = tokens(response.headers(), "cache-control");
        if (directives.contains("no-store")) {
            return Optional.empty();
        }
        Duration result = ttl;
        if (directives.stream().anyMatch(d -> d.equals("no-cache") || d.startsWith("no-cache="))) {
            result = Duration.ZERO;
        } else {
            Optional<String> maxAge = directives.stream().filter(d -> d.startsWith("max-age=")).findFirst();
            if (maxAge.isPresent()) {
                // Age é o tempo que a resposta já passou em outro cache. Valor ilegível vence na hora.
                long left = seconds(maxAge.get().substring("max-age=".length()), 0)
                        - seconds(response.header("age").orElse("0"), 0);
                result = Duration.ofSeconds(Math.max(0, Math.min(left, ProxyConfig.MAX_TTL.toSeconds())));
            }
        }
        return result.isZero() && !response.hasValidator() ? Optional.empty() : Optional.of(result);
    }

    private static long seconds(String value, long fallback) {
        String digits = value.trim().replace("\"", "");
        return digits.matches("\\d{1,18}") ? Long.parseLong(digits) : fallback;
    }

    private static List<String> tokens(Map<String, List<String>> headers, String wanted) {
        List<String> result = new ArrayList<>();
        headers.forEach((name, values) -> {
            if (name.equalsIgnoreCase(wanted)) {
                for (String value : values) {
                    for (String item : value.split(",")) {
                        result.add(item.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        });
        return result;
    }
}
