package group.esploro.regulus.observability.audit.integrity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import group.esploro.regulus.observability.audit.AuditEvent;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the published test vectors ({@code audit-chain/vectors.json}) against the code, so the
 * written canonical form and the bytes the chain really hashes cannot drift apart. A verifier in
 * another language checks the same file.
 */
class AuditChainVectorsTest {

    private static final String RESOURCE = "/audit-chain/vectors.json";

    private static JsonNode vectors() throws Exception {
        try (InputStream in = AuditChainVectorsTest.class.getResourceAsStream(RESOURCE)) {
            assertThat(in).as("%s is on the test classpath", RESOURCE).isNotNull();
            return new ObjectMapper().readTree(in);
        }
    }

    private static AuditEvent eventOf(JsonNode node) {
        return CanonicalAuditJson.read(node.toString(), AuditEvent.class);
    }

    @Test
    void canonicalBytesMatchTheVectors() throws Exception {
        JsonNode cases = vectors().get("canonical");
        assertThat(cases).isNotEmpty();
        for (JsonNode c : cases) {
            assertThat(CanonicalAuditJson.string(eventOf(c.get("event"))))
                    .as("canonical form of '%s'", c.get("name").asText())
                    .isEqualTo(c.get("canonical").asText());
        }
    }

    @Test
    void theGenesisHashIsSixtyFourZeros() throws Exception {
        assertThat(vectors().get("genesisHash").asText()).isEqualTo(HashChainAuditChain.GENESIS_HASH);
    }

    @Test
    void theChainHashesMatchTheVectors() throws Exception {
        JsonNode chain = vectors().get("chain");
        assertThat(chain).isNotEmpty();
        HashChainAuditChain sealer = new HashChainAuditChain();
        List<SealedAuditEvent> sealed = new ArrayList<>();
        for (JsonNode link : chain) {
            AuditEvent event = eventOf(link.get("event"));
            assertThat(CanonicalAuditJson.string(event)).isEqualTo(link.get("canonical").asText());
            SealedAuditEvent s = sealer.append(event);
            assertThat(s.chainIndex()).isEqualTo(link.get("chainIndex").asLong());
            assertThat(s.previousEventHash()).isEqualTo(link.get("previousEventHash").asText());
            assertThat(s.eventHash()).isEqualTo(link.get("eventHash").asText());
            sealed.add(s);
        }
        assertThat(new HashChainAuditChain().verify(sealed)).isTrue();
    }
}
