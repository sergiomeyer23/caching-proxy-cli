package io.github.sergiomeyer23.cachingproxy.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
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
        "--desconhecida"
    })
    void rejectsInvalidInput(String line) {
        String[] args = line.isEmpty() ? new String[0] : line.split(" ");

        assertThrows(IllegalArgumentException.class, () -> CliParser.parse(args));
    }
}
