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
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Cache em disco, um arquivo por resposta. Não guarda cópia em memória: assim um
 * --clear-cache rodado em outro processo vale já na requisição seguinte.
 *
 * <p>A data de modificação de cada arquivo marca o último uso. Quando o cache passa do
 * limite, saem primeiro as respostas usadas há mais tempo. Os métodos que mexem nas
 * entradas são sincronizados.
 */
public final class DiskCache {

    private static final int FORMAT = 0x43505831; // "CPX1"
    private static final Pattern ENTRY_NAME = Pattern.compile("[0-9a-f]{64}\\.cache");
    private static final Pattern TEMP_NAME = Pattern.compile("cpx-.*\\.tmp");

    private final Path directory;
    private final Clock clock;
    private final long maxBytes;
    private final int maxEntries;

    /** Cache sem limite de tamanho. */
    public DiskCache(Path directory, Clock clock) {
        this(directory, clock, Long.MAX_VALUE, 0);
    }

    /** maxEntries igual a 0 desliga o limite por quantidade. */
    public DiskCache(Path directory, Clock clock, long maxBytes, int maxEntries) {
        this.directory = directory;
        this.clock = clock;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    /** Devolve a resposta se ela existir e ainda estiver no prazo. */
    public synchronized Optional<CachedResponse> get(String key) throws IOException {
        return lookup(key).filter(Lookup::fresh).map(Lookup::response);
    }

    /**
     * Como o get, mas também devolve a resposta vencida que tem ETag ou Last-Modified,
     * para ela ser revalidada. A vencida sem esses cabeçalhos é apagada.
     */
    public synchronized Optional<Lookup> lookup(String key) throws IOException {
        Path file = fileFor(key);
        byte[] data;
        try {
            data = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            boolean fresh = clock.millis() < readExpiry(in);
            if (!readString(in).equals(key)) {
                return Optional.empty();
            }
            CachedResponse response = readResponse(in);
            if (fresh) {
                markUsed(file);
            } else if (!response.hasValidator()) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }
            return Optional.of(new Lookup(response, fresh));
        } catch (IOException damaged) {
            // Arquivo truncado ou de outro formato: descarta e busca de novo na origem.
            Files.deleteIfExists(file);
            return Optional.empty();
        }
    }

    public synchronized void remove(String key) throws IOException {
        Files.deleteIfExists(fileFor(key));
    }

    /** Um ttl zero grava a resposta já vencida, que só serve depois de revalidada. */
    public synchronized void put(String key, CachedResponse response, Duration ttl) throws IOException {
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

        if (bytes.size() > maxBytes) {
            // Não cabe nem sozinha. Guardar só esvaziaria o resto do cache.
            Files.deleteIfExists(fileFor(key));
            return;
        }

        // Grava em um temporário e troca de nome, para ninguém ler um arquivo pela metade.
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "cpx-", ".tmp");
        try {
            Files.write(temp, bytes.toByteArray());
            Files.setLastModifiedTime(temp, FileTime.from(clock.instant()));
            Files.move(temp, fileFor(key),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (NoSuchFileException clearedMeanwhile) {
            // Um --clear-cache em outro processo apagou o temporário. A limpeza vale.
            return;
        } finally {
            Files.deleteIfExists(temp);
        }
        evict();
    }

    /** Quantas respostas há no disco agora e quanto elas ocupam, vencidas inclusive. */
    public synchronized Usage usage() throws IOException {
        List<StoredFile> entries = storedEntries();
        return new Usage(entries.size(), entries.stream().mapToLong(StoredFile::size).sum());
    }

    // shortcut: lê a pasta inteira a cada gravação; com dezenas de milhares de entradas, manter um índice.
    /** Apaga as respostas menos usadas até o cache caber nos limites. Devolve quantas saíram. */
    public synchronized int evict() throws IOException {
        List<StoredFile> entries = storedEntries();
        long totalBytes = entries.stream().mapToLong(StoredFile::size).sum();
        int count = entries.size();
        entries.sort(Comparator.comparing(StoredFile::lastUsed));

        int removed = 0;
        for (StoredFile entry : entries) {
            if (totalBytes <= maxBytes && (maxEntries == 0 || count <= maxEntries)) {
                break;
            }
            if (Files.deleteIfExists(entry.path())) {
                removed++;
            }
            totalBytes -= entry.size();
            count--;
        }
        return removed;
    }

    /** Lê a pasta na hora, então enxerga o que outro processo apagou. */
    private List<StoredFile> storedEntries() throws IOException {
        List<StoredFile> entries = new ArrayList<>();
        for (Path file : ownFiles()) {
            if (!isEntry(file)) {
                continue;
            }
            try {
                BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                entries.add(new StoredFile(file, attributes.size(), attributes.lastModifiedTime()));
            } catch (NoSuchFileException removedMeanwhile) {
                // Um --clear-cache em outro processo chegou antes.
            }
        }
        return entries;
    }

    private void markUsed(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.from(clock.instant()));
        } catch (IOException ignored) {
            // A resposta já foi lida. Sem a marca, ela só fica mais perto de sair do cache.
        }
    }

    /** fresh indica se a resposta ainda está no prazo. */
    public record Lookup(CachedResponse response, boolean fresh) {}

    public record Usage(int entries, long bytes) {}

    private record StoredFile(Path path, long size, FileTime lastUsed) {}

    /**
     * Apaga as entradas do cache e devolve quantas respostas saíram. Só mexe em
     * arquivos com os nomes que o próprio proxy cria.
     */
    public synchronized int clear() throws IOException {
        int removed = 0;
        for (Path file : ownFiles()) {
            boolean entry = isEntry(file);
            if (Files.deleteIfExists(file) && entry) {
                removed++;
            }
        }
        return removed;
    }

    /** Remove o que venceu e não pode ser revalidado, mesmo que ninguém volte a pedir. */
    public synchronized int purgeExpired() throws IOException {
        int removed = 0;
        for (Path file : ownFiles()) {
            if (!isEntry(file)) {
                continue;
            }
            boolean expired;
            try {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(file)));
                expired = clock.millis() >= readExpiry(in);
                if (expired) {
                    readString(in);
                    expired = !readResponse(in).hasValidator();
                }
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

    private static CachedResponse readResponse(DataInputStream in) throws IOException {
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
        return new CachedResponse(status, headers, readBytes(in));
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
