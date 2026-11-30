package io.github.sergiomeyer23.cachingproxy.cache;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Cache em disco, um arquivo por resposta. Não guarda cópia em memória: assim um
 * --clear-cache rodado em outro processo vale já na requisição seguinte.
 */
public final class DiskCache {

    private static final int FORMAT = 0x43505831; // "CPX1"
    private static final Pattern ENTRY_NAME = Pattern.compile("[0-9a-f]{64}\\.cache");
    private static final Pattern TEMP_NAME = Pattern.compile("cpx-.*\\.tmp");

    private final Path directory;
    private final Clock clock;

    public DiskCache(Path directory, Clock clock) {
        this.directory = directory;
        this.clock = clock;
    }

    /** Devolve a resposta se ela existir e ainda estiver no prazo. */
    public Optional<CachedResponse> get(String key) throws IOException {
        Path file = fileFor(key);
        byte[] data;
        try {
            data = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            long expiresAt = readExpiry(in);
            if (clock.millis() >= expiresAt) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }
            if (!readString(in).equals(key)) {
                return Optional.empty();
            }
            int status = in.readInt();
            Map<String, List<String>> headers = new LinkedHashMap<>();
            int names = readSize(in);
            for (int i = 0; i < names; i++) {
                String name = readString(in);
                int count = readSize(in);
                List<String> values = new ArrayList<>();
                for (int j = 0; j < count; j++) {
                    values.add(readString(in));
                }
                headers.put(name, values);
            }
            return Optional.of(new CachedResponse(status, headers, readBytes(in)));
        } catch (IOException damaged) {
            // Arquivo truncado ou de outro formato: descarta e busca de novo na origem.
            Files.deleteIfExists(file);
            return Optional.empty();
        }
    }

    public void put(String key, CachedResponse response, Duration ttl) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(FORMAT);
        out.writeLong(clock.millis() + ttl.toMillis());
        writeString(out, key);
        out.writeInt(response.status());
        out.writeInt(response.headers().size());
        for (Map.Entry<String, List<String>> header : response.headers().entrySet()) {
            writeString(out, header.getKey());
            out.writeInt(header.getValue().size());
            for (String value : header.getValue()) {
                writeString(out, value);
            }
        }
        writeBytes(out, response.body());

        // Grava em um temporário e troca de nome, para ninguém ler um arquivo pela metade.
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "cpx-", ".tmp");
        try {
            Files.write(temp, bytes.toByteArray());
            Files.move(temp, fileFor(key),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Apaga as entradas do cache e devolve quantas respostas saíram. Só mexe em
     * arquivos com os nomes que o próprio proxy cria.
     */
    public int clear() throws IOException {
        int removed = 0;
        for (Path file : ownFiles()) {
            boolean entry = isEntry(file);
            if (Files.deleteIfExists(file) && entry) {
                removed++;
            }
        }
        return removed;
    }

    /** Remove o que já venceu, inclusive respostas que ninguém voltou a pedir. */
    public int purgeExpired() throws IOException {
        int removed = 0;
        for (Path file : ownFiles()) {
            if (!isEntry(file)) {
                continue;
            }
            boolean expired;
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
                expired = clock.millis() >= readExpiry(in);
            } catch (NoSuchFileException e) {
                continue;
            } catch (IOException damaged) {
                expired = true;
            }
            if (expired && Files.deleteIfExists(file)) {
                removed++;
            }
        }
        return removed;
    }

    private List<Path> ownFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.exists(directory)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                if ((ENTRY_NAME.matcher(name).matches() || TEMP_NAME.matcher(name).matches())
                        && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(file);
                }
            }
        }
        return files;
    }

    private static boolean isEntry(Path file) {
        return ENTRY_NAME.matcher(file.getFileName().toString()).matches();
    }

    private Path fileFor(String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(hash) + ".cache");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("A JVM não oferece SHA-256.", e);
        }
    }

    private static long readExpiry(DataInputStream in) throws IOException {
        if (in.readInt() != FORMAT) {
            throw new IOException("Formato de cache desconhecido.");
        }
        return in.readLong();
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        writeBytes(out, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytes(DataOutputStream out, byte[] value) throws IOException {
        out.writeInt(value.length);
        out.write(value);
    }

    private static String readString(DataInputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        byte[] value = new byte[readSize(in)];
        in.readFully(value);
        return value;
    }

    /** Um tamanho maior que o resto do arquivo indica dano. Só vale para leitura a partir da memória. */
    private static int readSize(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > in.available()) {
            throw new IOException("Entrada de cache danificada.");
        }
        return size;
    }
}
