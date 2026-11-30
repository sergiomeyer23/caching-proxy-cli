package io.github.sergiomeyer23.cachingproxy.cli;

import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Lê os argumentos. Erros de uso viram IllegalArgumentException com uma mensagem para o usuário. */
public final class CliParser {

    public static final String HELP = """
            Uso:
              caching-proxy --port <porta> --origin <url> [opções]
              caching-proxy --clear-cache [--cache-dir <pasta>]
              caching-proxy --help

            Opções:
              --port <porta>        Porta local do proxy, de 1 a 65535.
              --origin <url>        API que receberá as requisições. Exemplo: https://dummyjson.com
              --ttl <segundos>      Por quanto tempo uma resposta vale no cache. Padrão: 300.
              --cache-dir <pasta>   Onde o cache é gravado. Padrão: .caching-proxy-cache na sua pasta de usuário.
              --max-cache-size <MB> Espaço máximo do cache em disco. Padrão: 100.
              --max-entries <n>     Quantidade máxima de respostas guardadas. Padrão: sem limite.
              --respect-cache-control
                                    Obedece no-store, no-cache e max-age da origem. Desligado por padrão.
              --max-body-size <MB>  Maior resposta que vai para o cache, até 1024. Padrão: 10.
              --sensitive-headers <lista>
                                    Cabeçalhos privados extras, separados por vírgula e sem espaços.
                                    Authorization, Cookie, Range e X-API-Key já ficam fora do cache.
              --clear-cache         Apaga as respostas guardadas e encerra. Funciona com o proxy ligado.
              --help                Mostra esta ajuda.
            """;

    private static final long MAX_CACHE_MEGABYTES = 1_000_000;

    private static final List<String> VALUE_FLAGS = List.of(
            "--port", "--origin", "--ttl", "--cache-dir", "--max-cache-size", "--max-entries",
            "--max-body-size", "--sensitive-headers");

    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    private CliParser() {}

    public static CliCommand parse(String... args) {
        Map<String, String> values = new HashMap<>();
        boolean clearCache = false;
        boolean respectCacheControl = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--help")) {
                return new CliCommand.Help();
            }
            if (arg.equals("--clear-cache")) {
                clearCache = true;
            } else if (arg.equals("--respect-cache-control")) {
                respectCacheControl = true;
            } else if (VALUE_FLAGS.contains(arg)) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--") || args[i + 1].isBlank()) {
                    throw new IllegalArgumentException("Falta o valor de " + arg + ".");
                }
                if (values.put(arg, args[++i]) != null) {
                    throw new IllegalArgumentException("A opção " + arg + " apareceu mais de uma vez.");
                }
            } else {
                throw new IllegalArgumentException("Opção desconhecida: " + arg);
            }
        }

        Path cacheDir = values.containsKey("--cache-dir")
                ? parsePath(values.get("--cache-dir"))
                : ProxyConfig.defaultCacheDir();

        if (clearCache) {
            if (respectCacheControl || values.keySet().stream().anyMatch(flag -> !flag.equals("--cache-dir"))) {
                throw new IllegalArgumentException("--clear-cache só aceita --cache-dir junto.");
            }
            return new CliCommand.ClearCache(cacheDir);
        }

        if (!values.containsKey("--port") || !values.containsKey("--origin")) {
            throw new IllegalArgumentException("Para ligar o proxy, informe --port e --origin.");
        }

        long port = parseNumber("--port", values.get("--port"));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("A porta deve ficar entre 1 e 65535.");
        }
        Duration ttl = values.containsKey("--ttl")
                ? Duration.ofSeconds(parseNumber("--ttl", values.get("--ttl")))
                : ProxyConfig.DEFAULT_TTL;

        long maxCacheBytes = values.containsKey("--max-cache-size")
                ? parseInRange("--max-cache-size", values.get("--max-cache-size"), MAX_CACHE_MEGABYTES)
                        * ProxyConfig.MEGABYTE
                : ProxyConfig.DEFAULT_MAX_CACHE_BYTES;
        int maxEntries = values.containsKey("--max-entries")
                ? (int) parseInRange("--max-entries", values.get("--max-entries"), Integer.MAX_VALUE)
                : ProxyConfig.NO_ENTRY_LIMIT;

        long maxBodyBytes = values.containsKey("--max-body-size")
                ? parseInRange("--max-body-size", values.get("--max-body-size"),
                        ProxyConfig.MAX_BODY_LIMIT_BYTES / ProxyConfig.MEGABYTE) * ProxyConfig.MEGABYTE
                : ProxyConfig.DEFAULT_MAX_BODY_BYTES;
        Set<String> sensitiveHeaders = values.containsKey("--sensitive-headers")
                ? parseHeaderNames(values.get("--sensitive-headers"))
                : Set.of();

        return new CliCommand.Serve(new ProxyConfig(
                (int) port, parseOrigin(values.get("--origin")), ttl, cacheDir, maxCacheBytes, maxEntries,
                respectCacheControl, maxBodyBytes, sensitiveHeaders));
    }

    private static Set<String> parseHeaderNames(String list) {
        Set<String> names = new HashSet<>();
        // O -1 mantém os itens vazios, para "a,,b" e "a," serem recusados.
        for (String item : list.split(",", -1)) {
            String name = item.trim();
            if (!HEADER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Nome de cabeçalho inválido em --sensitive-headers: " + list);
            }
            names.add(name);
        }
        return names;
    }

    private static long parseInRange(String flag, String value, long max) {
        long number = parseNumber(flag, value);
        if (number < 1 || number > max) {
            throw new IllegalArgumentException(flag + " deve ficar entre 1 e " + max + ".");
        }
        return number;
    }

    private static long parseNumber(String flag, String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " precisa de um número inteiro. Recebido: " + value);
        }
    }

    private static URI parseOrigin(String value) {
        try {
            return new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URL de origem inválida: " + value);
        }
    }

    private static Path parsePath(String value) {
        try {
            return Path.of(value);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Pasta de cache inválida: " + value);
        }
    }
}
