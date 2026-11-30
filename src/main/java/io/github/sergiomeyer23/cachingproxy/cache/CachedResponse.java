package io.github.sergiomeyer23.cachingproxy.cache;

import java.util.List;
import java.util.Map;

/** Resposta da origem do jeito que vai para o disco. */
public record CachedResponse(int status, Map<String, List<String>> headers, byte[] body) {}
