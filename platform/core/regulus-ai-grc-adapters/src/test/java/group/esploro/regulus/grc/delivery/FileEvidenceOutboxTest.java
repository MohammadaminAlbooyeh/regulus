package group.esploro.regulus.grc.delivery;

import group.esploro.regulus.grc.EvidenceKind;
import group.esploro.regulus.grc.GrcEvidenceEnvelope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileEvidenceOutboxTest {

    @TempDir
    Path root;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));

    @Test
    void storedEntriesArePendingOldestFirstWithZeroAttempts() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        GrcEvidenceEnvelope first = envelope("EV-1");
        GrcEvidenceEnvelope second = envelope("EV-2");

        outbox.store(first);
        clock.advance(Duration.ofMillis(5));
        outbox.store(second);

        List<OutboxEntry> pending = outbox.pending();
        assertThat(pending).hasSize(2);
        assertThat(pending.get(0).envelope().eventId()).isEqualTo("EV-1");
        assertThat(pending.get(1).envelope().eventId()).isEqualTo("EV-2");
        assertThat(pending).allSatisfy(entry -> {
            assertThat(entry.attempts()).isZero();
            assertThat(entry.nextAttemptAt()).isNull();
        });
    }

    @Test
    void pendingEntriesSurviveANewOutboxInstance() {
        GrcEvidenceEnvelope envelope = envelope("EV-1");
        String id = new FileEvidenceOutbox(root, clock).store(envelope);

        // a new instance over the same directory, as after a process restart
        FileEvidenceOutbox restarted = new FileEvidenceOutbox(root, clock);

        assertThat(restarted.pending())
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.id()).isEqualTo(id);
                    assertThat(entry.envelope()).isEqualTo(envelope);
                });
        // the envelope round-trips through JSON without losing its fields
        GrcEvidenceEnvelope read = restarted.pending().get(0).envelope();
        assertThat(read.occurredAt()).isEqualTo(envelope.occurredAt());
        assertThat(read.attributes()).isEqualTo(envelope.attributes());
        assertThat(read.auditEventLink()).isEqualTo(envelope.auditEventLink());
        assertThat(read.kind()).isEqualTo(envelope.kind());
    }

    @Test
    void rescheduleUpdatesAttemptsAndNextAttemptWithoutLosingTheEnvelope() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        GrcEvidenceEnvelope envelope = envelope("EV-1");
        String id = outbox.store(envelope);
        Instant due = clock.instant().plusSeconds(30);

        outbox.reschedule(id, 2, due);

        OutboxEntry entry = outbox.pending().get(0);
        assertThat(entry.attempts()).isEqualTo(2);
        assertThat(entry.nextAttemptAt()).isEqualTo(due);
        assertThat(entry.envelope()).isEqualTo(envelope);
    }

    @Test
    void markDeliveredRemovesTheEntry() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        String id = outbox.store(envelope("EV-1"));

        outbox.markDelivered(id);

        assertThat(outbox.pending()).isEmpty();
    }

    @Test
    void isPendingReflectsThePendingFile() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        String id = outbox.store(envelope("EV-1"));

        assertThat(outbox.isPending(id)).isTrue();

        outbox.markDelivered(id);

        assertThat(outbox.isPending(id)).isFalse();
        assertThat(outbox.isPending("missing-id")).isFalse();
    }

    @Test
    void rescheduleMarkDeliveredAndDeadLetterAreNoOpsWhenThePendingFileIsGone() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);

        outbox.reschedule("missing-id", 3, clock.instant().plusSeconds(30));
        outbox.markDelivered("missing-id");
        outbox.markDeadLettered("missing-id", 3, "gone");

        assertThat(outbox.pending()).isEmpty();
        assertThat(outbox.deadLetters()).isEmpty();
    }

    @Test
    void markDeadLetteredMovesTheEntryAndKeepsTheReason() {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        GrcEvidenceEnvelope envelope = envelope("EV-1");
        String id = outbox.store(envelope);

        outbox.markDeadLettered(id, 4, "ServiceNow IRM returned 401");

        assertThat(outbox.pending()).isEmpty();
        assertThat(outbox.deadLetters())
                .singleElement()
                .satisfies(letter -> {
                    assertThat(letter.entry().id()).isEqualTo(id);
                    assertThat(letter.entry().envelope()).isEqualTo(envelope);
                    assertThat(letter.reason()).isEqualTo("ServiceNow IRM returned 401");
                });
        // dead letters survive a restart too
        assertThat(new FileEvidenceOutbox(root, clock).deadLetters()).hasSize(1);
    }

    @Test
    void pendingSkipsEntriesDeliveredWhileItIsListing() throws InterruptedException {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        GrcEvidenceEnvelope envelope = envelope("EV-1");
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        Thread writer = new Thread(() -> {
            try {
                while (System.nanoTime() < deadline) {
                    outbox.markDelivered(outbox.store(envelope));
                }
            } catch (Throwable t) {
                writerFailure.set(t);
            }
        });

        writer.start();
        try {
            while (System.nanoTime() < deadline) {
                outbox.pending();
            }
        } finally {
            writer.join();
        }

        assertThat(writerFailure.get()).isNull();
    }

    @Test
    void anUnparseableEntryStillThrows() throws IOException {
        FileEvidenceOutbox outbox = new FileEvidenceOutbox(root, clock);
        Files.writeString(root.resolve("pending").resolve("bad.json"), "{not json");
        Files.writeString(root.resolve("dead-letter").resolve("bad.json"), "{not json");

        assertThatThrownBy(outbox::pending)
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("Corrupt or unreadable outbox entry");
        assertThatThrownBy(outbox::deadLetters)
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("Corrupt or unreadable outbox entry");
    }

    static GrcEvidenceEnvelope envelope(String eventId) {
        return new GrcEvidenceEnvelope(
                eventId, Instant.parse("2026-12-18T09:59:00Z"),
                "iso-42001", "A.7.3", "uk-gdpr", "Art. 25",
                EvidenceKind.CONTROL_TEST, "user:1", "pass",
                Map.of("mechanism", "pii-redaction"),
                URI.create("regulus-audit://" + eventId));
    }
}
