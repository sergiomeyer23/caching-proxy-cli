package io.github.sergiomeyer23.cachingproxy.cli;

import io.github.sergiomeyer23.cachingproxy.config.ProxyConfig;
import java.nio.file.Path;

/** O que o usuário pediu na linha de comando. */
public sealed interface CliCommand {

    record Serve(ProxyConfig config) implements CliCommand {}

    record ClearCache(Path cacheDir) implements CliCommand {}

    record Help() implements CliCommand {}
}
