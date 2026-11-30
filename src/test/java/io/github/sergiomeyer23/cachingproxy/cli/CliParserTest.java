package io.github.sergiomeyer23.cachingproxy.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CliParserTest {

    @Test
    void usesDefaultsForTtlAndCacheDir() {
        CliCommand command = CliParser.parse("--port", "3000", "--origin", "https://dummyjson.com");

        ProxyConfig config = assertInstanceOf(CliCommand.Serve.class, command).config();
        assertEquals(3000, config.port());
        assertEquals(URI.create("https://dummyjson.com"), config.origin());
        assertEquals(ProxyConfig.DEFAULT_TTL, config.ttl());
        assertEquals(ProxyConfig.defaultCacheDir(), config.cacheDir());
    }

    @Test
    void readsTtlAndCacheDir() {
        CliCommand command = CliParser.parse(
                "--origin", "http://localhost:8080/api", "--port", "65535", "--ttl", "10", "--cache-dir", "dados");

        ProxyConfig config = assertInstanceOf(CliCommand.Serve.class, command).config();
        assertEquals(Duration.ofSeconds(10), config.ttl());
        assertEquals(Path.of("dados"), config.cacheDir());
    }

    @Test
    void usesDefaultsForTheNewOptions() {
        ProxyConfig config = serve("--port", "3000", "--origin", "http://a.com");

        assertEquals(100 * ProxyConfig.MEGABYTE, config.maxCacheBytes());
        assertEquals(ProxyConfig.NO_ENTRY_LIMIT, config.maxEntries());
        assertEquals(10 * ProxyConfig.MEGABYTE, config.maxBodyBytes());
        assertEquals(false, config.respectCacheControl());
        assertEquals(Set.of(), config.sensitiveHeaders());
    }

    @Test
    void readsTheNewOptions() {
        ProxyConfig config = serve("--port", "3000", "--origin", "http://a.com",
                "--max-cache-size", "5", "--max-entries", "7", "--respect-cache-control",
                "--max-body-size", "2", "--sensitive-headers", "X-Tenant,x-session-id");

        assertEquals(5 * ProxyConfig.MEGABYTE, config.maxCacheBytes());
        assertEquals(7, config.maxEntries());
        assertEquals(true, config.respectCacheControl());
        assertEquals(2 * ProxyConfig.MEGABYTE, config.maxBodyBytes());
        assertEquals(Set.of("x-tenant", "x-session-id"), config.sensitiveHeaders());
    }

    private static ProxyConfig serve(String... args) {
        return assertInstanceOf(CliCommand.Serve.class, CliParser.parse(args)).config();
    }

    @Test
    void clearCacheNeedsNoPortOrOrigin() {
        CliCommand command = CliParser.parse("--clear-cache", "--cache-dir", "dados");

        assertEquals(new CliCommand.ClearCache(Path.of("dados")), command);
    }

    @Test
    void helpWinsOverOtherArguments() {
        assertInstanceOf(CliCommand.Help.class, CliParser.parse("--port", "3000", "--help"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "--port 3000",
        "--origin http://a.com",
        "--port 0 --origin http://a.com",
        "--port 65536 --origin http://a.com",
        "--port 4294967297 --origin http://a.com",
        "--port abc --origin http://a.com",
        "--port 3000 --origin ftp://a.com",
        "--port 3000 --origin a.com",
        "--port 3000 --origin http://user:senha@a.com",
        "--port 3000 --origin http://a.com?x=1",
        "--port 3000 --origin http://a.com#parte",
        "--port 3000 --origin http://a.com --ttl 0",
        "--port 3000 --origin http://a.com --ttl -5",
        "--port 3000 --origin http://a.com --ttl 9223372036854775807",
        "--port 3000 --port 3001 --origin http://a.com",
        "--port --origin http://a.com",
        "--port 3000 --origin",
        "--clear-cache --port 3000",
        "--clear-cache --respect-cache-control",
        "--clear-cache --max-entries 3",
        "--port 3000 --origin http://a.com --max-cache-size 0",
        "--port 3000 --origin http://a.com --max-cache-size 9223372036854775807",
        "--port 3000 --origin http://a.com --max-entries 0",
        "--port 3000 --origin http://a.com --max-entries 2147483648",
        "--port 3000 --origin http://a.com --max-body-size 0",
        "--port 3000 --origin http://a.com --max-body-size 1025",
        "--port 3000 --origin http://a.com --sensitive-headers a,,b",
        "--port 3000 --origin http://a.com --sensitive-headers a,",
        "--port 3000 --origin http://a.com --sensitive-headers X:Y",
        "--port 3000 --origin http://a.com --respect-cache-control true",
        "--desconhecida"
    })
    void rejectsInvalidInput(String line) {
        String[] args = line.isEmpty() ? new String[0] : line.split(" ");

        assertThrows(IllegalArgumentException.class, () -> CliParser.parse(args));
    }
}
