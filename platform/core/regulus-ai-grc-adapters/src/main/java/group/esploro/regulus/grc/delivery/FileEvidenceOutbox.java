package group.esploro.regulus.grc.delivery;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import group.esploro.regulus.grc.GrcEvidenceEnvelope;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * File-backed {@link EvidenceOutbox} for deployments without a database.
 *
 * <p>Layout under the root directory:
 * <pre>
 *   pending/&lt;id&gt;.json      evidence not yet acknowledged
 *   dead-letter/&lt;id&gt;.json   evidence the retry layer gave up on, with the reason
 * </pre>
 * Each file is written to a temporary sibling, fsynced, and atomically moved into place, so a
 * crash or power loss never leaves a half-written entry; the pending directory is fsynced after
 * the move where the platform allows it. The id starts with the store time in epoch milliseconds,
 * so listing the directory in name order yields oldest-first.
 */
@Slf4j
public final class FileEvidenceOutbox implements EvidenceOutbox {

    private static final String JSON = ".json";

    private final Path pendingDir;
    private final Path deadLetterDir;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    public FileEvidenceOutbox(Path root) {
        this(root, Clock.systemUTC());
    }

    public FileEvidenceOutbox(Path root, Clock clock) {
        this.pendingDir = root.resolve("pending");
        this.deadLetterDir = root.resolve("dead-letter");
        this.clock = clock;
        io(() -> Files.createDirectories(pendingDir), "Cannot create outbox at " + root);
        io(() -> Files.createDirectories(deadLetterDir), "Cannot create outbox at " + root);
    }

    @Override
    public String store(GrcEvidenceEnvelope envelope) {
        String id = String.format("%013d-%s", clock.millis(), UUID.randomUUID());
        write(pendingDir.resolve(id + JSON), new PendingRecord(envelope, 0, null));
        return id;
    }

    @Override
    public List<OutboxEntry> pending() {
        return jsonFiles(pendingDir).stream()
                .flatMap(file -> read(file, PendingRecord.class).stream()
                        .map(record -> new OutboxEntry(
                                idOf(file), record.envelope(), record.attempts(), record.nextAttemptAt())))
                .toList();
    }

    @Override
    public boolean isPending(String id) {
        return Files.exists(pendingDir.resolve(id + JSON));
    }

    @Override
    public void reschedule(String id, int attempts, Instant nextAttemptAt) {
        Path file = pendingDir.resolve(id + JSON);
        read(file, PendingRecord.class).ifPresent(current ->
                write(file, new PendingRecord(current.envelope(), attempts, nextAttemptAt)));
    }

    @Override
    public void markDelivered(String id) {
        io(() -> Files.deleteIfExists(pendingDir.resolve(id + JSON)),
                "Cannot remove delivered outbox entry " + id);
    }

    @Override
    public void markDeadLettered(String id, int attempts, String reason) {
        Path pendingFile = pendingDir.resolve(id + JSON);
        read(pendingFile, PendingRecord.class).ifPresent(current -> {
            write(deadLetterDir.resolve(id + JSON), new DeadRecord(current.envelope(), attempts, reason));
            io(() -> Files.delete(pendingFile), "Cannot remove dead-lettered outbox entry " + id);
            log.warn("Moved outbox entry {} to dead-letter: {}", id, reason);
        });
    }

    @Override
    public List<DeadLetter> deadLetters() {
        return jsonFiles(deadLetterDir).stream()
                .flatMap(file -> read(file, DeadRecord.class).stream()
                        .map(record -> {
                            OutboxEntry entry = new OutboxEntry(
                                    idOf(file), record.envelope(), record.attempts(), null);
                            return new DeadLetter(entry, record.reason());
                        }))
                .toList();
    }

    /** The outbox ids are millisecond-prefixed, so listing in name order is time order. */
    private static List<Path> jsonFiles(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(path -> path.getFileName().toString().endsWith(JSON))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list outbox directory " + dir, e);
        }
    }

    private static String idOf(Path file) {
        String name = file.getFileName().toString();
        return name.substring(0, name.length() - JSON.length());
    }

    /** Empty when the file has gone: the entry was delivered or dead-lettered after it was listed. */
    private <T> Optional<T> read(Path file, Class<T> type) {
        try {
            return Optional.of(mapper.readValue(Files.readAllBytes(file), type));
        } catch (NoSuchFileException gone) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("Corrupt or unreadable outbox entry " + file, e);
        }
    }

    private void write(Path file, Object record) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        io(() -> {
            byte[] json = mapper.writeValueAsBytes(record);
            Files.write(tmp, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            // fsync the content before the rename, so a power loss cannot leave a partial entry.
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            moveIntoPlace(tmp, file);
            syncDirectory(file.getParent());
        }, "Cannot write outbox entry " + file);
    }

    /** Best-effort fsync of the parent directory so the rename itself survives a power loss. */
    private static void syncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException unsupported) {
            // Windows cannot open a directory as a channel; the entry content is already fsynced.
            log.debug("Cannot fsync outbox directory {}", dir);
        }
    }

    private static void moveIntoPlace(Path tmp, Path file) throws IOException {
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException notAtomic) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Runs an IO side effect, wrapping {@link IOException} as {@link UncheckedIOException}. */
    private static void io(IoRun action, String failureMessage) {
        try {
            action.run();
        } catch (IOException e) {
            throw new UncheckedIOException(failureMessage, e);
        }
    }

    @FunctionalInterface
    private interface IoRun {
        void run() throws IOException;
    }

    private record PendingRecord(GrcEvidenceEnvelope envelope, int attempts, Instant nextAttemptAt) {
    }

    private record DeadRecord(GrcEvidenceEnvelope envelope, int attempts, String reason) {
    }
}
