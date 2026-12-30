package group.esploro.regulus.grc.importer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import group.esploro.regulus.observability.audit.AuditEvent;
import group.esploro.regulus.observability.audit.integrity.HashChainAuditChain;
import group.esploro.regulus.observability.audit.integrity.SealedAuditEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The regulus audit chain an evidence import can link against.
 *
 * <p>Read from the same sealed-event JSONL export that {@code regulus audit verify} reads, and
 * its seal is checked with the same {@link HashChainAuditChain} verifier: every chain intact,
 * contiguous and hash-consistent. Only a chain that verifies is indexed, and only its
 * {@code TOOL_EXECUTION} events, by the {@code record_sha256} their details carry — the value
 * mpl puts there for the interaction record it wrote.
 */
final class AuditChainLink {

    /** Detail field mpl sets on the {@code tool_execution} audit event it posts for a record. */
    static final String RECORD_SHA256 = "record_sha256";

    private final boolean verified;
    private final String failure;
    private final Map<String, List<String>> toolExecutionsByRecordSha256;

    private AuditChainLink(boolean verified, String failure,
                           Map<String, List<String>> toolExecutionsByRecordSha256) {
        this.verified = verified;
        this.failure = failure;
        this.toolExecutionsByRecordSha256 = toolExecutionsByRecordSha256;
    }

    /**
     * Reads a sealed audit chain export. A malformed line is an {@link IOException} naming
     * its line number; a readable chain whose seal does not verify (or that holds no events)
     * is a result with {@link #verified()} false and {@link #failure()} saying why, so the
     * import can report it instead of failing.
     */
    static AuditChainLink read(Path chainFile) throws IOException {
        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .addModule(new Jdk8Module())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        Map<String, List<SealedAuditEvent>> chains = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(chainFile, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            SealedAuditEvent sealed;
            try {
                sealed = mapper.readValue(trimmed, SealedAuditEvent.class);
            } catch (Exception e) {
                throw new IOException("line " + (i + 1) + ": " + e.getMessage(), e);
            }
            chains.computeIfAbsent(sealed.chainId(), id -> new ArrayList<>()).add(sealed);
        }
        if (chains.isEmpty()) {
            return new AuditChainLink(false, "no events", Map.of());
        }
        HashChainAuditChain verifier = new HashChainAuditChain();
        for (Map.Entry<String, List<SealedAuditEvent>> chain : chains.entrySet()) {
            Optional<HashChainAuditChain.ChainFailure> failure = verifier.firstFailure(chain.getValue());
            if (failure.isPresent()) {
                return new AuditChainLink(false,
                        "chain " + chain.getKey() + " fails at chainIndex "
                                + failure.get().chainIndex() + ": " + failure.get().reason().label(),
                        Map.of());
            }
        }
        Map<String, List<String>> byRecordSha256 = new LinkedHashMap<>();
        for (List<SealedAuditEvent> chain : chains.values()) {
            for (SealedAuditEvent sealed : chain) {
                AuditEvent event = sealed.event();
                if (event.type() != AuditEvent.EventType.TOOL_EXECUTION) {
                    continue;
                }
                Object recordSha256 = event.details() == null
                        ? null : event.details().get(RECORD_SHA256);
                if (recordSha256 instanceof String hash && !hash.isBlank()) {
                    byRecordSha256.computeIfAbsent(hash, key -> new ArrayList<>()).add(event.eventId());
                }
            }
        }
        return new AuditChainLink(true, null, byRecordSha256);
    }

    /** Whether the chain's own seal checked out. A chain that does not verify is never linked into. */
    boolean verified() {
        return verified;
    }

    /** Why the seal did not verify; null when it did. */
    String failure() {
        return failure;
    }

    /**
     * Event ids of the {@code TOOL_EXECUTION} events whose details carry this hash, in chain
     * order. Empty when the chain does not verify, none matches, or the ids are withheld.
     */
    List<String> toolExecutions(String recordSha256) {
        if (!verified || recordSha256 == null) {
            return List.of();
        }
        return List.copyOf(toolExecutionsByRecordSha256.getOrDefault(recordSha256, List.of()));
    }
}
