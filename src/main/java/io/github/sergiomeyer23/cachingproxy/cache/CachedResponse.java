package io.github.sergiomeyer23.cachingproxy.cache;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resposta da origem do jeito que vai para o disco. */
public record CachedResponse(int status, Map<String, List<String>> headers, byte[] body) {

    /** Primeiro valor do cabeçalho, sem diferenciar maiúsculas no nome. */
    public Optional<String> header(String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .flatMap(entry -> entry.getValue().stream())
                .findFirst();
    }

    /** Com ETag ou Last-Modified dá para perguntar à origem se a resposta mudou. */
    public boolean hasValidator() {
        return header("etag").isPresent() || header("last-modified").isPresent();
    }
}
